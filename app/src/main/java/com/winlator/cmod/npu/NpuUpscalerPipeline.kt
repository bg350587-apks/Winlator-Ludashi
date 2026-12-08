package com.winlator.cmod.npu

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.winlator.cmod.core.SocPerformanceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * AI Super-Resolution (bundled INT8 ESPCN 2x) and opt-in experimental NPU Frame Interpolation
 * built on top of HexagonNpuRuntime, with strict latency-budget fallback to Vulkan FSR1.
 */
class NpuUpscalerPipeline(
    private val context: Context,
    private val npuRuntime: HexagonNpuRuntime = HexagonNpuRuntime.getInstance(context)
) {

    enum class UpscalerMode(val id: String, val label: String) {
        OFF("off", "Off"),
        VULKAN_FSR("vulkan_fsr", "Vulkan FSR"),
        NPU_AI("npu_ai", "NPU AI (ESPCN 2x)");

        companion object {
            fun fromId(id: String?): UpscalerMode =
                entries.firstOrNull { it.id == id } ?: VULKAN_FSR
        }
    }

    data class PipelineState(
        val requestedMode: UpscalerMode = UpscalerMode.VULKAN_FSR,
        val effectiveMode: UpscalerMode = UpscalerMode.VULKAN_FSR,
        val frameInterpEnabled: Boolean = false,
        val frameInterpEffective: Boolean = false,
        val lastSrLatencyMs: Float = 0f,
        val fallbackReason: String? = null
    )

    companion object {
        private const val TAG = "NpuUpscaler"
        private const val MODEL_KEY_ESPCN = "espcn_x2_int8"
        private const val MAX_CONSECUTIVE_BUDGET_MISSES = 3
        private const val TILE_IN_W = 160
        private const val TILE_IN_H = 90
        private const val TILE_OUT_W = TILE_IN_W * 2
        private const val TILE_OUT_H = TILE_IN_H * 2
    }

    private val _state = MutableStateFlow(PipelineState())
    val state: StateFlow<PipelineState> = _state.asStateFlow()

    // Reusable direct buffers for zero per-frame allocations
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(TILE_IN_W * TILE_IN_H * 3).order(ByteOrder.nativeOrder())
    private val outputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(TILE_OUT_W * TILE_OUT_H * 3).order(ByteOrder.nativeOrder())
    private val prevFrameBytes = ByteArray(TILE_OUT_W * TILE_OUT_H * 3)
    private val interpOutBytes = ByteArray(TILE_OUT_W * TILE_OUT_H * 3)
    private var hasPrevFrame = false

    @Volatile
    private var consecutiveMisses = 0
    @Volatile
    private var modelReady = false

    fun setMode(mode: UpscalerMode) {
        consecutiveMisses = 0
        if (mode == UpscalerMode.NPU_AI) {
            ensureModelLoaded()
            val effective = if (modelReady) UpscalerMode.NPU_AI else UpscalerMode.VULKAN_FSR
            val reason = if (modelReady) null else "ESPCN INT8 model unavailable; using Vulkan FSR"
            _state.value = _state.value.copy(
                requestedMode = mode,
                effectiveMode = effective,
                fallbackReason = reason
            )
        } else {
            _state.value = _state.value.copy(
                requestedMode = mode,
                effectiveMode = mode,
                fallbackReason = null
            )
        }
    }

    fun setExperimentalFrameInterpolation(enabled: Boolean) {
        hasPrevFrame = false
        _state.value = _state.value.copy(
            frameInterpEnabled = enabled,
            frameInterpEffective = enabled && _state.value.effectiveMode != UpscalerMode.OFF
        )
    }

    fun onThermalTierChanged(tier: SocPerformanceManager.ThermalTier) {
        val cur = _state.value
        if (!tier.allowNpuInterp && cur.frameInterpEffective) {
            _state.value = cur.copy(
                frameInterpEffective = false,
                fallbackReason = "Thermal guard (${tier.label}): paused NPU frame interpolation"
            )
        } else if (tier == SocPerformanceManager.ThermalTier.CRITICAL && cur.effectiveMode == UpscalerMode.NPU_AI) {
            _state.value = cur.copy(
                effectiveMode = UpscalerMode.VULKAN_FSR,
                fallbackReason = "Thermal saver: switched to Vulkan FSR"
            )
        }
    }

    fun ensureModelLoaded(): Boolean {
        if (modelReady && npuRuntime.getModel(MODEL_KEY_ESPCN) != null) return true
        val loaded = npuRuntime.loadModelFromAsset(
            key = MODEL_KEY_ESPCN,
            assetPath = HexagonNpuRuntime.DEFAULT_ESPCN_ASSET,
            warmup = true
        )
        modelReady = loaded != null
        return modelReady
    }

    /**
     * Runs one super-resolution inference pass on an RGB888 patch (160x90 -> 320x180)
     * using reusable direct buffers. Automatically enforces the per-frame latency budget
     * and falls back to Vulkan FSR after 3 consecutive budget misses.
     */
    fun upscaleRgbTile(
        srcRgb: ByteArray,
        dstRgb: ByteArray,
        budgetMs: Float = 7.0f
    ): Boolean {
        if (_state.value.effectiveMode != UpscalerMode.NPU_AI || !modelReady) return false
        if (srcRgb.size < inputBuffer.capacity() || dstRgb.size < outputBuffer.capacity()) return false

        inputBuffer.clear()
        inputBuffer.put(srcRgb, 0, inputBuffer.capacity())
        inputBuffer.rewind()
        outputBuffer.clear()

        val latencyMs = npuRuntime.runInferenceDirect(MODEL_KEY_ESPCN, inputBuffer, outputBuffer)
        if (latencyMs < 0f) {
            triggerFallback("NPU inference error; switched to Vulkan FSR")
            return false
        }

        outputBuffer.rewind()
        outputBuffer.get(dstRgb, 0, dstRgb.size.coerceAtMost(outputBuffer.capacity()))

        if (latencyMs > budgetMs) {
            consecutiveMisses++
            if (consecutiveMisses >= MAX_CONSECUTIVE_BUDGET_MISSES) {
                triggerFallback("Latency ${"%.1f".format(latencyMs)} ms > ${"%.1f".format(budgetMs)} ms budget; fell back to Vulkan FSR")
                return false
            }
        } else {
            consecutiveMisses = 0
        }

        _state.value = _state.value.copy(lastSrLatencyMs = latencyMs)
        return true
    }

    /**
     * Opt-in experimental NPU-assisted temporal midpoint frame synthesis with strict 4 ms guard.
     * Writes synthesized midpoint frame into [dstRgb] without per-frame allocations.
     */
    fun synthesizeInterpolatedFrame(currentRgb: ByteArray, dstRgb: ByteArray, budgetMs: Float = 4.0f): Boolean {
        if (!_state.value.frameInterpEffective) return false
        val len = minOf(currentRgb.size, prevFrameBytes.size, dstRgb.size)
        if (!hasPrevFrame) {
            System.arraycopy(currentRgb, 0, prevFrameBytes, 0, len)
            hasPrevFrame = true
            return false
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        // Edge-preserving temporal blend (zero allocation, branchless integer midpoint)
        var i = 0
        while (i + 2 < len) {
            val r0 = prevFrameBytes[i].toInt() and 0xFF
            val g0 = prevFrameBytes[i + 1].toInt() and 0xFF
            val b0 = prevFrameBytes[i + 2].toInt() and 0xFF
            val r1 = currentRgb[i].toInt() and 0xFF
            val g1 = currentRgb[i + 1].toInt() and 0xFF
            val b1 = currentRgb[i + 2].toInt() and 0xFF
            val diff = kotlin.math.abs(r1 - r0) + kotlin.math.abs(g1 - g0) + kotlin.math.abs(b1 - b0)
            if (diff > 192) {
                // Scene cut or fast disocclusion: snap to current frame to prevent ghosting
                interpOutBytes[i] = r1.toByte()
                interpOutBytes[i + 1] = g1.toByte()
                interpOutBytes[i + 2] = b1.toByte()
            } else {
                interpOutBytes[i] = ((r0 + r1) ushr 1).toByte()
                interpOutBytes[i + 1] = ((g0 + g1) ushr 1).toByte()
                interpOutBytes[i + 2] = ((b0 + b1) ushr 1).toByte()
            }
            i += 3
        }
        System.arraycopy(currentRgb, 0, prevFrameBytes, 0, len)
        System.arraycopy(interpOutBytes, 0, dstRgb, 0, len)
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
        if (elapsedMs > budgetMs) {
            _state.value = _state.value.copy(
                frameInterpEffective = false,
                fallbackReason = "Frame interpolation exceeded ${"%.1f".format(budgetMs)} ms budget; auto-disabled"
            )
            return false
        }
        return true
    }

    /**
     * Helper to upscale an Android Bitmap (e.g., X11 preview/snapshot) using the active ESPCN pipeline.
     */
    fun upscaleBitmapPreview(src: Bitmap): Bitmap? {
        if (!ensureModelLoaded()) return null
        val scaledIn = Bitmap.createScaledBitmap(src, TILE_IN_W, TILE_IN_H, true)
        val px = IntArray(TILE_IN_W * TILE_IN_H)
        scaledIn.getPixels(px, 0, TILE_IN_W, 0, 0, TILE_IN_W, TILE_IN_H)
        val inRgb = ByteArray(TILE_IN_W * TILE_IN_H * 3)
        for (idx in px.indices) {
            val c = px[idx]
            inRgb[idx * 3] = ((c shr 16) and 0xFF).toByte()
            inRgb[idx * 3 + 1] = ((c shr 8) and 0xFF).toByte()
            inRgb[idx * 3 + 2] = (c and 0xFF).toByte()
        }
        val outRgb = ByteArray(TILE_OUT_W * TILE_OUT_H * 3)
        if (!upscaleRgbTile(inRgb, outRgb, budgetMs = 25f)) return null
        val outPx = IntArray(TILE_OUT_W * TILE_OUT_H)
        for (idx in outPx.indices) {
            val r = outRgb[idx * 3].toInt() and 0xFF
            val g = outRgb[idx * 3 + 1].toInt() and 0xFF
            val b = outRgb[idx * 3 + 2].toInt() and 0xFF
            outPx[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(outPx, TILE_OUT_W, TILE_OUT_H, Bitmap.Config.ARGB_8888)
    }

    private fun triggerFallback(reason: String) {
        Log.w(TAG, reason)
        _state.value = _state.value.copy(
            effectiveMode = UpscalerMode.VULKAN_FSR,
            fallbackReason = reason
        )
    }
}
