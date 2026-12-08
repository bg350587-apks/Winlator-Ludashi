package com.winlator.cmod.npu

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared Hexagon NPU accelerator runtime for Samsung Galaxy S25+ (Snapdragon 8 Elite / HTP v79).
 * Uses LiteRT + Qualcomm QNN Delegate (HTP backend; NNAPI is never used) with automatic
 * fallback cascade: Hexagon HTP NPU -> Adreno 830 GPU Delegate -> Oryon CPU (XNNPACK).
 */
class HexagonNpuRuntime private constructor(private val appContext: Context) {

    enum class AcceleratorBackend(val displayName: String) {
        HEXAGON_HTP("Hexagon NPU (QNN HTP)"),
        ADRENO_GPU("Adreno 830 GPU (LiteRT)"),
        ORYON_CPU("Oryon CPU (XNNPACK)"),
        UNAVAILABLE("Unavailable")
    }

    data class NpuStatus(
        val initialized: Boolean = false,
        val activeBackend: AcceleratorBackend = AcceleratorBackend.UNAVAILABLE,
        val qnnRuntimePresent: Boolean = false,
        val qnnHtpSkelPresent: Boolean = false,
        val loadedModels: List<String> = emptyList(),
        val lastInferenceMs: Float = 0f,
        val avgInferenceMs: Float = 0f,
        val detailMessage: String = "Not initialized"
    )

    data class LoadedModel(
        val key: String,
        val interpreter: Interpreter,
        val backend: AcceleratorBackend,
        val delegate: Delegate?,
        val inputShape: IntArray,
        val outputShape: IntArray,
        val inputByteSize: Int,
        val outputByteSize: Int
    )

    companion object {
        private const val TAG = "HexagonNpuRuntime"
        const val DEFAULT_ESPCN_ASSET = "npu/espcn_x2_int8.tflite"

        @Volatile
        private var instance: HexagonNpuRuntime? = null

        @JvmStatic
        fun getInstance(context: Context): HexagonNpuRuntime {
            return instance ?: synchronized(this) {
                instance ?: HexagonNpuRuntime(context.applicationContext).also { instance = it }
            }
        }
    }

    private val _status = MutableStateFlow(NpuStatus())
    val status: StateFlow<NpuStatus> = _status.asStateFlow()

    private val models = ConcurrentHashMap<String, LoadedModel>()
    private val runtimeLock = Any()

    @Volatile
    private var rollingLatencyMs = 0f

    fun probeAndInitialize(): NpuStatus {
        synchronized(runtimeLock) {
            val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
            val qnnRuntimeFile = File(nativeDir, "libQnnHtp.so")
            val qnnSystemFile = File(nativeDir, "libQnnSystem.so")
            val skelCandidates = listOf(
                File(nativeDir, "libQnnHtpV79Skel.so"),
                File(nativeDir, "libQnnHtpV75Skel.so"),
                File(appContext.filesDir, "qnn/libQnnHtpV79Skel.so")
            )
            val qnnRuntimePresent = qnnRuntimeFile.isFile && qnnSystemFile.isFile
            val qnnSkelPresent = skelCandidates.any { it.isFile }

            val detectedBackend = when {
                qnnRuntimePresent && qnnSkelPresent -> AcceleratorBackend.HEXAGON_HTP
                isGpuDelegateClassAvailable() -> AcceleratorBackend.ADRENO_GPU
                else -> AcceleratorBackend.ORYON_CPU
            }

            val detail = when {
                detectedBackend == AcceleratorBackend.HEXAGON_HTP ->
                    "Hexagon HTP v79 ready via QNN delegate"
                qnnRuntimePresent && !qnnSkelPresent ->
                    "QNN runtime present; drop libQnnHtpV79Skel.so into jniLibs/arm64-v8a for HTP NPU (using ${detectedBackend.displayName})"
                else ->
                    "Using ${detectedBackend.displayName} (drop Qualcomm QNN HTP .so files into jniLibs/arm64-v8a to enable Hexagon NPU)"
            }

            val updated = _status.value.copy(
                initialized = true,
                activeBackend = detectedBackend,
                qnnRuntimePresent = qnnRuntimePresent,
                qnnHtpSkelPresent = qnnSkelPresent,
                loadedModels = models.keys.sorted(),
                detailMessage = detail
            )
            _status.value = updated
            Log.i(TAG, "Probe complete: backend=$detectedBackend, qnnRuntime=$qnnRuntimePresent, skel=$qnnSkelPresent")
            return updated
        }
    }

    fun loadModelFromAsset(key: String, assetPath: String, warmup: Boolean = true): LoadedModel? {
        return try {
            val afd = appContext.assets.openFd(assetPath)
            val mapped: MappedByteBuffer = FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
            afd.close()
            loadModelFromBuffer(key, mapped, warmup)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load asset model $assetPath: ${t.message}")
            null
        }
    }

    fun loadModelFromFile(key: String, modelFile: File, warmup: Boolean = true): LoadedModel? {
        if (!modelFile.isFile) return null
        return try {
            val mapped = FileInputStream(modelFile).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, modelFile.length())
            }
            loadModelFromBuffer(key, mapped, warmup)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load file model ${modelFile.path}: ${t.message}")
            null
        }
    }

    fun loadModelFromBytes(key: String, modelBytes: ByteArray, warmup: Boolean = true): LoadedModel? {
        val direct = ByteBuffer.allocateDirect(modelBytes.size).order(ByteOrder.nativeOrder())
        direct.put(modelBytes)
        direct.rewind()
        return loadModelFromBuffer(key, direct, warmup)
    }

    private fun loadModelFromBuffer(key: String, buffer: ByteBuffer, warmup: Boolean): LoadedModel? {
        synchronized(runtimeLock) {
            unloadModelLocked(key)
            if (!_status.value.initialized) probeAndInitialize()

            val cascade = listOf(
                AcceleratorBackend.HEXAGON_HTP,
                AcceleratorBackend.ADRENO_GPU,
                AcceleratorBackend.ORYON_CPU
            )

            for (backend in cascade) {
                var delegate: Delegate? = null
                try {
                    val options = Interpreter.Options().apply {
                        setNumThreads(4)
                        setUseNNAPI(false) // NNAPI is deprecated on Android 15-17; always use QNN HTP
                    }

                    when (backend) {
                        AcceleratorBackend.HEXAGON_HTP -> {
                            delegate = tryCreateQnnHtpDelegate()
                            if (delegate == null) continue
                            options.addDelegate(delegate)
                        }
                        AcceleratorBackend.ADRENO_GPU -> {
                            delegate = tryCreateGpuDelegate()
                            if (delegate == null) continue
                            options.addDelegate(delegate)
                        }
                        AcceleratorBackend.ORYON_CPU -> {
                            options.setUseXNNPACK(true)
                        }
                        AcceleratorBackend.UNAVAILABLE -> continue
                    }

                    buffer.rewind()
                    val interpreter = Interpreter(buffer, options)
                    interpreter.allocateTensors()

                    val inTensor = interpreter.getInputTensor(0)
                    val outTensor = interpreter.getOutputTensor(0)
                    val loaded = LoadedModel(
                        key = key,
                        interpreter = interpreter,
                        backend = backend,
                        delegate = delegate,
                        inputShape = inTensor.shape(),
                        outputShape = outTensor.shape(),
                        inputByteSize = inTensor.numBytes(),
                        outputByteSize = outTensor.numBytes()
                    )

                    if (warmup) {
                        val dummyIn = ByteBuffer.allocateDirect(loaded.inputByteSize).order(ByteOrder.nativeOrder())
                        val dummyOut = ByteBuffer.allocateDirect(loaded.outputByteSize).order(ByteOrder.nativeOrder())
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        interpreter.run(dummyIn, dummyOut)
                        val dtMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                        Log.i(TAG, "Warmed up model '$key' on ${backend.displayName} in ${"%.2f".format(dtMs)} ms")
                    }

                    models[key] = loaded
                    _status.value = _status.value.copy(
                        activeBackend = backend,
                        loadedModels = models.keys.sorted(),
                        detailMessage = "Model '$key' active on ${backend.displayName}"
                    )
                    return loaded
                } catch (t: Throwable) {
                    Log.w(TAG, "Backend ${backend.displayName} failed for '$key': ${t.message}")
                    try { delegate?.close() } catch (_: Throwable) {}
                }
            }
            return null
        }
    }

    fun getModel(key: String): LoadedModel? = models[key]

    /**
     * Runs inference using caller-owned reusable direct ByteBuffers (zero per-frame allocations).
     * Returns inference duration in milliseconds, or -1f on failure.
     */
    fun runInferenceDirect(key: String, inputBuffer: ByteBuffer, outputBuffer: ByteBuffer): Float {
        val model = models[key] ?: return -1f
        synchronized(model.interpreter) {
            return try {
                inputBuffer.rewind()
                outputBuffer.rewind()
                val t0 = SystemClock.elapsedRealtimeNanos()
                model.interpreter.run(inputBuffer, outputBuffer)
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                outputBuffer.rewind()
                updateLatencyStats(ms)
                ms
            } catch (t: Throwable) {
                Log.e(TAG, "Inference failed for '$key': ${t.message}")
                -1f
            }
        }
    }

    /**
     * Convenience entry point for IPC callers (NpuBridgeServer) supplying raw byte arrays.
     */
    fun runInferenceBytes(key: String, inputBytes: ByteArray): Pair<ByteArray, Long>? {
        val model = models[key] ?: return null
        if (inputBytes.size != model.inputByteSize) {
            Log.w(TAG, "Input size mismatch for '$key': got ${inputBytes.size}, expected ${model.inputByteSize}")
            return null
        }
        val inBuf = ByteBuffer.allocateDirect(model.inputByteSize).order(ByteOrder.nativeOrder())
        inBuf.put(inputBytes)
        inBuf.rewind()
        val outBuf = ByteBuffer.allocateDirect(model.outputByteSize).order(ByteOrder.nativeOrder())
        val ms = runInferenceDirect(key, inBuf, outBuf)
        if (ms < 0f) return null
        val outArr = ByteArray(model.outputByteSize)
        outBuf.get(outArr)
        return Pair(outArr, (ms * 1000f).toLong())
    }

    fun unloadModel(key: String) {
        synchronized(runtimeLock) {
            unloadModelLocked(key)
            _status.value = _status.value.copy(loadedModels = models.keys.sorted())
        }
    }

    fun shutdown() {
        synchronized(runtimeLock) {
            val keys = models.keys.toList()
            for (k in keys) unloadModelLocked(k)
            _status.value = _status.value.copy(loadedModels = emptyList())
        }
    }

    private fun unloadModelLocked(key: String) {
        val removed = models.remove(key) ?: return
        try { removed.interpreter.close() } catch (_: Throwable) {}
        try { removed.delegate?.close() } catch (_: Throwable) {}
    }

    private fun updateLatencyStats(lastMs: Float) {
        val avg = if (rollingLatencyMs == 0f) lastMs else (rollingLatencyMs * 0.85f + lastMs * 0.15f)
        rollingLatencyMs = avg
        val cur = _status.value
        _status.value = cur.copy(lastInferenceMs = lastMs, avgInferenceMs = avg)
    }

    /**
     * Dynamically constructs com.qualcomm.qti.QnnDelegate configured for Hexagon HTP backend
     * with burst performance and FP16/INT8 precision. Safe if QNN runtime .so files are absent.
     */
    private fun tryCreateQnnHtpDelegate(): Delegate? {
        return try {
            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            val skelDir = if (File(nativeDir, "libQnnHtpV79Skel.so").isFile) {
                nativeDir
            } else {
                File(appContext.filesDir, "qnn").absolutePath
            }
            val optionsClass = Class.forName("com.qualcomm.qti.QnnDelegate\$Options")
            val delegateClass = Class.forName("com.qualcomm.qti.QnnDelegate")
            val backendEnum = Class.forName("com.qualcomm.qti.QnnDelegate\$Options\$BackendType")
            val perfEnum = Class.forName("com.qualcomm.qti.QnnDelegate\$Options\$HtpPerformanceMode")

            val options = optionsClass.getDeclaredConstructor().newInstance()
            val htpBackend = backendEnum.enumConstants?.firstOrNull { (it as Enum<*>).name == "HTP_BACKEND" }
                ?: return null
            optionsClass.getMethod("setBackendType", backendEnum).invoke(options, htpBackend)
            optionsClass.getMethod("setSkelLibraryDir", String::class.java).invoke(options, skelDir)

            val burstMode = perfEnum.enumConstants?.firstOrNull { (it as Enum<*>).name == "HTP_BURST" }
            if (burstMode != null) {
                runCatching {
                    optionsClass.getMethod("setHtpPerformanceMode", perfEnum).invoke(options, burstMode)
                }
            }
            val ctor = delegateClass.getConstructor(optionsClass)
            ctor.newInstance(options) as? Delegate
        } catch (t: Throwable) {
            Log.d(TAG, "QNN HTP delegate unavailable: ${t.message}")
            null
        }
    }

    private fun isGpuDelegateClassAvailable(): Boolean {
        return try {
            Class.forName("org.tensorflow.lite.gpu.GpuDelegate")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryCreateGpuDelegate(): Delegate? {
        return try {
            val gpuClass = Class.forName("org.tensorflow.lite.gpu.GpuDelegate")
            gpuClass.getDeclaredConstructor().newInstance() as? Delegate
        } catch (t: Throwable) {
            Log.d(TAG, "LiteRT GPU delegate unavailable: ${t.message}")
            null
        }
    }
}
