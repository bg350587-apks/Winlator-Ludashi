package com.winlator.cmod.npu

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.newsclub.net.unix.AFUNIXServerSocket
import org.newsclub.net.unix.AFUNIXSocketAddress
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local IPC bridge exposing the Galaxy S25+ Hexagon NPU (via HexagonNpuRuntime) to Windows
 * programs running inside Wine.
 *
 * Transports:
 *  - Loopback TCP: 127.0.0.1:20011 (directly reachable from WinSock in Wine)
 *  - Unix domain socket: <imagefs>/usr/tmp/.win11_npu.sock
 *
 * Wire format (little-endian framing, big-endian DataInputStream lengths):
 *   Request:  [4B magic "W11N"][2B version=1][2B opcode][4B payloadLen][payload]
 *   Response: [4B magic "W11N"][2B status (0=OK)][2B opcode][4B payloadLen][payload]
 */
class NpuBridgeServer(
    private val context: Context,
    private val unixSocketPath: String? = null,
    private val tcpPort: Int = DEFAULT_TCP_PORT
) {
    companion object {
        private const val TAG = "NpuBridgeServer"
        const val DEFAULT_TCP_PORT = 20011
        private const val MAGIC = 0x5731314E // "W11N"
        private const val PROTOCOL_VERSION = 1

        const val OP_STATUS = 0x0001
        const val OP_LOAD_MODEL = 0x0002
        const val OP_RUN_INFER = 0x0003
        const val OP_UNLOAD_MODEL = 0x0004

        private const val STATUS_OK = 0
        private const val STATUS_BAD_REQUEST = 1
        private const val STATUS_MODEL_ERROR = 2
        private const val STATUS_INFER_ERROR = 3
        private const val MAX_PAYLOAD_BYTES = 64 * 1024 * 1024 // 64 MB safety cap
    }

    private val runtime = HexagonNpuRuntime.getInstance(context)
    private val running = AtomicBoolean(false)
    private val clientPool: ExecutorService = Executors.newCachedThreadPool()

    private var tcpServer: ServerSocket? = null
    private var unixServer: AFUNIXServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        runtime.probeAndInitialize()

        clientPool.execute { acceptTcpLoop() }
        if (!unixSocketPath.isNullOrBlank()) {
            clientPool.execute { acceptUnixLoop(unixSocketPath) }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { tcpServer?.close() }
        runCatching { unixServer?.close() }
        tcpServer = null
        unixServer = null
        clientPool.shutdownNow()
    }

    private fun acceptTcpLoop() {
        try {
            val server = ServerSocket(tcpPort, 8, InetAddress.getByName("127.0.0.1"))
            tcpServer = server
            Log.i(TAG, "Listening on 127.0.0.1:$tcpPort")
            while (running.get()) {
                val client = server.accept()
                client.tcpNoDelay = true
                clientPool.execute { handleClient(client) }
            }
        } catch (e: IOException) {
            if (running.get()) Log.w(TAG, "TCP loop stopped: ${e.message}")
        }
    }

    private fun acceptUnixLoop(socketPath: String) {
        try {
            val sockFile = File(socketPath)
            sockFile.parentFile?.mkdirs()
            if (sockFile.exists()) sockFile.delete()
            val server = AFUNIXServerSocket.bindOn(AFUNIXSocketAddress.of(sockFile))
            unixServer = server
            Log.i(TAG, "Listening on Unix socket $socketPath")
            while (running.get()) {
                val client = server.accept()
                clientPool.execute { handleClient(client) }
            }
        } catch (e: Throwable) {
            if (running.get()) Log.w(TAG, "Unix socket loop stopped: ${e.message}")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
            while (running.get() && !s.isClosed) {
                val magic = try {
                    input.readInt()
                } catch (_: IOException) {
                    break
                }
                if (magic != MAGIC) {
                    writeResponse(output, STATUS_BAD_REQUEST, 0, "Invalid magic".toByteArray())
                    break
                }
                val version = input.readUnsignedShort()
                val opcode = input.readUnsignedShort()
                val payloadLen = input.readInt()
                if (version != PROTOCOL_VERSION || payloadLen < 0 || payloadLen > MAX_PAYLOAD_BYTES) {
                    writeResponse(output, STATUS_BAD_REQUEST, opcode, "Invalid frame header".toByteArray())
                    break
                }
                val payload = ByteArray(payloadLen)
                if (payloadLen > 0) input.readFully(payload)

                when (opcode) {
                    OP_STATUS -> handleStatus(output)
                    OP_LOAD_MODEL -> handleLoadModel(payload, output)
                    OP_RUN_INFER -> handleRunInfer(payload, output)
                    OP_UNLOAD_MODEL -> handleUnloadModel(payload, output)
                    else -> writeResponse(output, STATUS_BAD_REQUEST, opcode, "Unknown opcode".toByteArray())
                }
            }
        }
    }

    private fun handleStatus(output: DataOutputStream) {
        val st = runtime.status.value
        val json = JSONObject().apply {
            put("protocolVersion", PROTOCOL_VERSION)
            put("backend", st.activeBackend.name)
            put("backendLabel", st.activeBackend.displayName)
            put("qnnRuntimePresent", st.qnnRuntimePresent)
            put("qnnHtpSkelPresent", st.qnnHtpSkelPresent)
            put("avgInferenceMs", st.avgInferenceMs.toDouble())
            put("detail", st.detailMessage)
            put("models", JSONArray(st.loadedModels))
        }
        writeResponse(output, STATUS_OK, OP_STATUS, json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * Payload layout:
     *   [2B keyLen][key UTF-8][1B sourceType (0=raw .tflite bytes, 1=assetPath, 2=hostFilePath)][4B dataLen][data]
     */
    private fun handleLoadModel(payload: ByteArray, output: DataOutputStream) {
        try {
            val dis = DataInputStream(payload.inputStream())
            val keyLen = dis.readUnsignedShort()
            val keyBytes = ByteArray(keyLen)
            dis.readFully(keyBytes)
            val key = String(keyBytes, StandardCharsets.UTF_8)
            val sourceType = dis.readUnsignedByte()
            val dataLen = dis.readInt()
            if (dataLen <= 0 || dataLen > payload.size) {
                writeResponse(output, STATUS_BAD_REQUEST, OP_LOAD_MODEL, "Bad dataLen".toByteArray())
                return
            }
            val data = ByteArray(dataLen)
            dis.readFully(data)

            val loaded = when (sourceType) {
                0 -> runtime.loadModelFromBytes(key, data, warmup = true)
                1 -> runtime.loadModelFromAsset(key, String(data, StandardCharsets.UTF_8), warmup = true)
                2 -> runtime.loadModelFromFile(key, File(String(data, StandardCharsets.UTF_8)), warmup = true)
                else -> null
            }

            if (loaded == null) {
                writeResponse(output, STATUS_MODEL_ERROR, OP_LOAD_MODEL, "Failed to load model".toByteArray())
                return
            }

            val meta = JSONObject().apply {
                put("key", loaded.key)
                put("backend", loaded.backend.name)
                put("inputBytes", loaded.inputByteSize)
                put("outputBytes", loaded.outputByteSize)
                put("inputShape", JSONArray(loaded.inputShape.toList()))
                put("outputShape", JSONArray(loaded.outputShape.toList()))
            }
            writeResponse(output, STATUS_OK, OP_LOAD_MODEL, meta.toString().toByteArray(StandardCharsets.UTF_8))
        } catch (t: Throwable) {
            writeResponse(output, STATUS_MODEL_ERROR, OP_LOAD_MODEL, (t.message ?: "error").toByteArray())
        }
    }

    /**
     * Payload layout:
     *   [2B keyLen][key UTF-8][4B inputBytesLen][rawTensorBytes]
     * Response payload:
     *   [4B latencyMicros][4B outputBytesLen][rawOutputTensorBytes]
     */
    private fun handleRunInfer(payload: ByteArray, output: DataOutputStream) {
        try {
            val dis = DataInputStream(payload.inputStream())
            val keyLen = dis.readUnsignedShort()
            val keyBytes = ByteArray(keyLen)
            dis.readFully(keyBytes)
            val key = String(keyBytes, StandardCharsets.UTF_8)
            val inLen = dis.readInt()
            if (inLen < 0 || inLen > payload.size) {
                writeResponse(output, STATUS_BAD_REQUEST, OP_RUN_INFER, "Bad input length".toByteArray())
                return
            }
            val inputBytes = ByteArray(inLen)
            dis.readFully(inputBytes)

            val result = runtime.runInferenceBytes(key, inputBytes)
            if (result == null) {
                writeResponse(output, STATUS_INFER_ERROR, OP_RUN_INFER, "Inference failed".toByteArray())
                return
            }
            val (outBytes, latencyUs) = result
            val respBuf = java.io.ByteArrayOutputStream(8 + outBytes.size)
            val dos = DataOutputStream(respBuf)
            dos.writeInt(latencyUs.toInt())
            dos.writeInt(outBytes.size)
            dos.write(outBytes)
            dos.flush()
            writeResponse(output, STATUS_OK, OP_RUN_INFER, respBuf.toByteArray())
        } catch (t: Throwable) {
            writeResponse(output, STATUS_INFER_ERROR, OP_RUN_INFER, (t.message ?: "error").toByteArray())
        }
    }

    private fun handleUnloadModel(payload: ByteArray, output: DataOutputStream) {
        val key = String(payload, StandardCharsets.UTF_8).trim()
        runtime.unloadModel(key)
        writeResponse(output, STATUS_OK, OP_UNLOAD_MODEL, "OK".toByteArray())
    }

    private fun writeResponse(output: DataOutputStream, status: Int, opcode: Int, payload: ByteArray) {
        output.writeInt(MAGIC)
        output.writeShort(status)
        output.writeShort(opcode)
        output.writeInt(payload.size)
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    }
}
