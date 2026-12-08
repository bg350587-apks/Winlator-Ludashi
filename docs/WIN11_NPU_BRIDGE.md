# Winlator 11 — Hexagon NPU Bridge Protocol & QNN Setup

## 1. Qualcomm QNN `.so` Drop-In Folder (Samsung Galaxy S25+ / SM8750 / HTP v79)
Winlator 11 uses **LiteRT (`1.4.0`) + Qualcomm QNN Delegate (`2.34.0`)** targeting the Hexagon HTP v79 backend (NNAPI is intentionally unused).

If you want full Hexagon HTP hardware acceleration beyond the Maven runtime AAR, drop the official Qualcomm AI Engine Direct SDK (QNN SDK 2.34+) arm64 libraries into:
```text
app/src/main/jniLibs/arm64-v8a/
├── libQnnHtp.so
├── libQnnHtpPrepare.so
├── libQnnHtpV79Stub.so
├── libQnnHtpV79Skel.so
└── libQnnSystem.so
```
All files placed in `app/src/main/jniLibs/arm64-v8a/` are packaged uncompressed (`useLegacyPackaging = false`) and 16 KB aligned. If the HTP skel `.so` is absent, `HexagonNpuRuntime` automatically falls back to **Adreno 830 GPU (LiteRT GPU Delegate)**, and then **Oryon CPU (XNNPACK)**.

## 2. Wine-to-Android NPU Bridge (`NpuBridgeServer`)
While a Wine session is active, Winlator 11 exposes the shared `HexagonNpuRuntime` on:
- **Loopback TCP**: `127.0.0.1:20011` (`WIN11_NPU_HOST=127.0.0.1`, `WIN11_NPU_PORT=20011`)
- **Unix Domain Socket**: `$WIN11_NPU_SOCKET` (`/usr/tmp/.win11_npu.sock`)

### Binary Framing (Network Byte Order / Big-Endian)
- **Request**: `[uint32 magic=0x5731314E ("W11N")] [uint16 version=1] [uint16 opcode] [uint32 payloadLen] [payload]`
- **Response**: `[uint32 magic=0x5731314E ("W11N")] [uint16 status (0=OK)] [uint16 opcode] [uint32 payloadLen] [payload]`

### Opcodes
| Opcode | Name | Request Payload | Response Payload |
|---|---|---|---|
| `0x0001` | `OP_STATUS` | Empty | UTF-8 JSON (`backend`, `qnnRuntimePresent`, `qnnHtpSkelPresent`, `avgInferenceMs`, `models`) |
| `0x0002` | `OP_LOAD_MODEL` | `[u16 keyLen][key][u8 srcType: 0=rawBytes,1=asset,2=file][u32 dataLen][data]` | UTF-8 JSON (`key`, `backend`, `inputBytes`, `outputBytes`, `inputShape`, `outputShape`) |
| `0x0003` | `OP_RUN_INFER` | `[u16 keyLen][key][u32 inputBytesLen][rawTensorBytes]` | `[u32 latencyMicros][u32 outputBytesLen][rawOutputBytes]` |
| `0x0004` | `OP_UNLOAD_MODEL` | UTF-8 `key` | `"OK"` |

### Example Windows Python Client (running inside Wine)
```python
import socket, struct, json

MAGIC = 0x5731314E

def rpc(sock, opcode, payload=b""):
    sock.sendall(struct.pack(">IHHI", MAGIC, 1, opcode, len(payload)) + payload)
    hdr = sock.recv(12)
    magic, status, op, length = struct.unpack(">IHHI", hdr)
    data = bytearray()
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            break
        data.extend(chunk)
    return status, bytes(data)

with socket.create_connection(("127.0.0.1", 20011)) as s:
    st, info = rpc(s, 0x0001)
    print("NPU status:", json.loads(info.decode()))

    # Load bundled INT8 ESPCN 2x super-resolution model
    key = b"espcn_x2_int8"
    asset = b"npu/espcn_x2_int8.tflite"
    req = struct.pack(">H", len(key)) + key + struct.pack(">BI", 1, len(asset)) + asset
    st, meta = rpc(s, 0x0002, req)
    meta = json.loads(meta.decode())
    print("Loaded:", meta)

    # Run inference on an INT8 160x90x3 frame
    frame = bytes(meta["inputBytes"])
    infer_req = struct.pack(">H", len(key)) + key + struct.pack(">I", len(frame)) + frame
    st, out = rpc(s, 0x0003, infer_req)
    latency_us, out_len = struct.unpack(">II", out[:8])
    print(f"Ran on {meta['backend']} in {latency_us / 1000.0:.2f} ms, output={out_len} bytes")
```
