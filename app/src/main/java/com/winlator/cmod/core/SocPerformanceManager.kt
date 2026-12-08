package com.winlator.cmod.core

import android.app.GameManager
import android.app.GameState
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-chip performance, thermal, ADPF, GameManager, and adaptive 1-120 Hz controller
 * tailored specifically for the Samsung Galaxy S25+ (Snapdragon 8 Elite / Oryon 2+6).
 */
class SocPerformanceManager(private val context: Context) {

    enum class ThermalTier(val label: String, val maxRefreshHz: Float, val allowNpuInterp: Boolean) {
        NORMAL("Optimal", 120f, true),
        WARM("Warm", 90f, true),
        HOT("Throttling Guard", 60f, false),
        CRITICAL("Thermal Saver", 48f, false)
    }

    data class ThermalTelemetry(
        val headroom: Float = 0f,
        val tier: ThermalTier = ThermalTier.NORMAL,
        val targetRefreshHz: Float = 120f,
        val performanceMode: Boolean = false,
        val gameMode: Int = 0,
        val adpfActive: Boolean = false,
        val foregroundCores: String = "0-7 (2P+6E)"
    )

    companion object {
        private const val TAG = "SocPerfS25"
        private const val THERMAL_POLL_MS = 2000L
        private const val IDLE_DROP_MS = 1500L
        private const val NS_120HZ = 8_333_333L
        private const val NS_90HZ = 11_111_111L
        private const val NS_60HZ = 16_666_666L
        private const val NS_48HZ = 20_833_333L
    }

    private val _telemetry = MutableStateFlow(ThermalTelemetry())
    val telemetry: StateFlow<ThermalTelemetry> = _telemetry.asStateFlow()

    private val running = AtomicBoolean(false)
    private val foregrounded = AtomicBoolean(true)
    private val performanceMode = AtomicBoolean(false)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val currentRefreshHz = AtomicInteger(120)

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var renderHintSession: PerformanceHintManager.Session? = null
    private var emuHintSession: PerformanceHintManager.Session? = null
    private var boundSurface: Surface? = null
    private var lastAppliedTargetNs: Long = NS_120HZ

    private val thermalPollRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            sampleThermalAndRefresh()
            workerHandler?.postDelayed(this, THERMAL_POLL_MS)
        }
    }

    fun start(performanceModeEnabled: Boolean) {
        if (!running.compareAndSet(false, true)) return
        performanceMode.set(performanceModeEnabled)

        val thread = HandlerThread("Win11SocPerf", Process.THREAD_PRIORITY_BACKGROUND)
        thread.start()
        workerThread = thread
        workerHandler = Handler(thread.looper)

        applyGameMode(isGameplay = performanceModeEnabled)
        registerRenderThread(Process.myTid())
        sampleThermalAndRefresh()
        workerHandler?.postDelayed(thermalPollRunnable, THERMAL_POLL_MS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        closeHintSessions()
        boundSurface = null
    }

    fun setForeground(isForeground: Boolean) {
        foregrounded.set(isForeground)
        val coreLabel = if (isForeground) {
            if (performanceMode.get()) "Prime 6-7 + Perf 0-5 (8C)" else "All 0-7 (2P+6E)"
        } else {
            "BG Subset 0,1,4,5 (4C)"
        }
        _telemetry.value = _telemetry.value.copy(foregroundCores = coreLabel)
        if (!isForeground) {
            applySurfaceFrameRate(60f)
        } else {
            notifyUserActivity()
        }
    }

    fun setPerformanceMode(enabled: Boolean) {
        performanceMode.set(enabled)
        applyGameMode(isGameplay = enabled)
        val targetNs = computeTargetDurationNs(_telemetry.value.tier, active = true)
        updateHintTargets(targetNs)
        _telemetry.value = _telemetry.value.copy(
            performanceMode = enabled,
            foregroundCores = if (foregrounded.get()) {
                if (enabled) "Prime 6-7 + Perf 0-5 (8C)" else "All 0-7 (2P+6E)"
            } else {
                "BG Subset 0,1,4,5 (4C)"
            }
        )
        notifyUserActivity()
    }

    fun bindDisplaySurface(surface: Surface?) {
        boundSurface = surface
        if (surface != null) {
            applySurfaceFrameRate(computeDesiredHz(_telemetry.value.tier, active = true))
        }
    }

    /**
     * Call on touch, mouse, keyboard, or X11 frame activity to boost display back to 120 Hz (capped by thermal tier).
     */
    fun notifyUserActivity() {
        lastActivityMs.set(System.currentTimeMillis())
        val desired = computeDesiredHz(_telemetry.value.tier, active = true)
        if (currentRefreshHz.get() != desired.toInt()) {
            applySurfaceFrameRate(desired)
        }
    }

    /**
     * Register the Vulkan/X11 render thread TID with ADPF PerformanceHintManager.
     */
    fun registerRenderThread(tid: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || tid <= 0) return
        try {
            val phm = context.getSystemService(PerformanceHintManager::class.java) ?: return
            renderHintSession?.close()
            val targetNs = computeTargetDurationNs(_telemetry.value.tier, active = true)
            renderHintSession = phm.createHintSession(intArrayOf(tid), targetNs)
            lastAppliedTargetNs = targetNs
            _telemetry.value = _telemetry.value.copy(adpfActive = renderHintSession != null)
        } catch (t: Throwable) {
            Log.w(TAG, "ADPF render session unavailable: ${t.message}")
        }
    }

    /**
     * Register Box64/FEX emulation thread TIDs with a dedicated ADPF session.
     */
    fun registerEmulationThreads(tids: IntArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || tids.isEmpty()) return
        try {
            val phm = context.getSystemService(PerformanceHintManager::class.java) ?: return
            emuHintSession?.close()
            val targetNs = computeTargetDurationNs(_telemetry.value.tier, active = true)
            emuHintSession = phm.createHintSession(tids, targetNs)
            if (emuHintSession != null) {
                _telemetry.value = _telemetry.value.copy(adpfActive = true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ADPF emulation session unavailable: ${t.message}")
        }
    }

    /**
     * Report completed render frame duration in nanoseconds to ADPF without allocations.
     */
    fun reportRenderWorkDuration(actualDurationNanos: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || actualDurationNanos <= 0L) return
        try {
            renderHintSession?.reportActualWorkDuration(actualDurationNanos)
        } catch (_: Throwable) {
        }
    }

    /**
     * Report emulation frame/slice work duration in nanoseconds to ADPF.
     */
    fun reportEmulationWorkDuration(actualDurationNanos: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || actualDurationNanos <= 0L) return
        try {
            emuHintSession?.reportActualWorkDuration(actualDurationNanos)
        } catch (_: Throwable) {
        }
    }

    /**
     * Returns recommended CPU affinity mask for guest Wine/Box64/FEX threads on Oryon 2+6.
     */
    fun recommendedCpuAffinityCsv(): String {
        if (!foregrounded.get()) return "0,1,4,5"
        return if (performanceMode.get()) "2,3,4,5,6,7" else "0,1,2,3,4,5,6,7"
    }

    private fun applyGameMode(isGameplay: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val gm = context.getSystemService(GameManager::class.java) ?: return
            val mode = gm.gameMode
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val stateMode = if (isGameplay) {
                    GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE
                } else {
                    GameState.MODE_CONTENT
                }
                gm.setGameState(GameState(false, stateMode))
            }
            _telemetry.value = _telemetry.value.copy(gameMode = mode)
        } catch (t: Throwable) {
            Log.w(TAG, "GameManager call skipped: ${t.message}")
        }
    }

    private fun sampleThermalAndRefresh() {
        var headroom = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val pm = context.getSystemService(PowerManager::class.java)
                if (pm != null) {
                    val raw = pm.getThermalHeadroom(10)
                    if (!raw.isNaN() && raw >= 0f) {
                        headroom = raw
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val tier = when {
            headroom >= 0.95f -> ThermalTier.CRITICAL
            headroom >= 0.85f -> ThermalTier.HOT
            headroom >= 0.72f -> ThermalTier.WARM
            else -> ThermalTier.NORMAL
        }

        val now = System.currentTimeMillis()
        val active = foregrounded.get() && (now - lastActivityMs.get() < IDLE_DROP_MS)
        val desiredHz = computeDesiredHz(tier, active)
        applySurfaceFrameRate(desiredHz)

        val targetNs = computeTargetDurationNs(tier, active)
        if (targetNs != lastAppliedTargetNs) {
            updateHintTargets(targetNs)
        }

        _telemetry.value = _telemetry.value.copy(
            headroom = headroom,
            tier = tier,
            targetRefreshHz = desiredHz
        )
    }

    private fun computeDesiredHz(tier: ThermalTier, active: Boolean): Float {
        if (!foregrounded.get()) return 60f
        if (!active && !performanceMode.get()) return minOf(60f, tier.maxRefreshHz)
        return tier.maxRefreshHz
    }

    private fun computeTargetDurationNs(tier: ThermalTier, active: Boolean): Long {
        val hz = computeDesiredHz(tier, active)
        return when {
            hz >= 115f -> NS_120HZ
            hz >= 85f -> NS_90HZ
            hz >= 55f -> NS_60HZ
            else -> NS_48HZ
        }
    }

    private fun updateHintTargets(targetNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        lastAppliedTargetNs = targetNs
        try {
            renderHintSession?.updateTargetWorkDuration(targetNs)
            emuHintSession?.updateTargetWorkDuration(targetNs)
        } catch (_: Throwable) {
        }
    }

    private fun applySurfaceFrameRate(hz: Float) {
        val intHz = hz.toInt()
        if (currentRefreshHz.getAndSet(intHz) == intHz) return
        val surface = boundSurface ?: return
        if (!surface.isValid) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    hz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Surface.setFrameRate($hz) failed: ${t.message}")
        }
    }

    private fun closeHintSessions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { renderHintSession?.close() } catch (_: Throwable) {}
            try { emuHintSession?.close() } catch (_: Throwable) {}
        }
        renderHintSession = null
        emuHintSession = null
    }
}
