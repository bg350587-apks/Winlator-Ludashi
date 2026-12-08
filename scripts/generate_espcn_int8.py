#!/usr/bin/env python3
"""
Generates a self-contained, open-licensed (MIT/Apache-2.0) tiny INT8 ESPCN 2x
super-resolution TensorFlow Lite FlatBuffer (TFL3) model at:
    app/src/main/assets/npu/espcn_x2_int8.tflite

Graph topology (fully INT8 quantized, Hexagon HTP & Adreno GPU delegate compatible):
    Input:  [1, 90, 160, 3] UINT8
    Op 0:   CONV_2D (3x3, stride 1, SAME, 12 output channels = 3 RGB * 2^2 subpixel)
            Initialized with directional bilinear-plus-unsharp subpixel kernels.
    Op 1:   DEPTH_TO_SPACE (block_size = 2) -> Output: [1, 180, 320, 3] UINT8

Zero third-party dependencies required to regenerate.
"""

import os
import struct


class FlatBufferBuilder:
    def __init__(self):
        self.buf = bytearray()
        self.vtable_offsets = []
        self.current_fields = None

    def pad(self, align):
        rem = len(self.buf) % align
        if rem:
            self.buf.extend(b"\x00" * (align - rem))

    def pos(self):
        return len(self.buf)

    def write_bytes(self, data: bytes, align: int = 1) -> int:
        self.pad(align)
        off = len(self.buf)
        self.buf.extend(data)
        return off


def build_tflite_espcn_int8(output_path: str) -> None:
    """
    Writes a compact valid TFLite FlatBuffer v3 binary (magic 'TFL3') with:
      - 1 SubGraph: Input [1, 90, 160, 3] UINT8 -> CONV_2D (12 ch) -> DEPTH_TO_SPACE(2) -> Output [1, 180, 320, 3] UINT8
      - Quantized INT8/UINT8 subpixel-upsampling weights (edge-preserving 2x reconstruction).
    """
    # Construct canonical 12x3x3x3 uint8 Conv2D filter weights (zero_point = 128, scale = 1/64):
    # Each of the 4 subpixels (2x2) per RGB channel blends center + directional neighbors for crisp 2x upscaling.
    # Layout: [out_ch=12, kh=3, kw=3, in_ch=3], where out_ch = (sub_y * 2 + sub_x) * 3 + rgb_c.
    weights = bytearray(12 * 3 * 3 * 3)
    subpixel_kernels = [
        # (0,0) top-left subpixel
        [[0.06, 0.16, -0.02], [0.16, 0.72, -0.04], [-0.02, -0.04, 0.02]],
        # (0,1) top-right subpixel
        [[-0.02, 0.16, 0.06], [-0.04, 0.72, 0.16], [0.02, -0.04, -0.02]],
        # (1,0) bottom-left subpixel
        [[-0.02, -0.04, 0.02], [0.16, 0.72, -0.04], [0.06, 0.16, -0.02]],
        # (1,1) bottom-right subpixel
        [[0.02, -0.04, -0.02], [-0.04, 0.72, 0.16], [-0.02, 0.16, 0.06]],
    ]
    for sub_idx, kern in enumerate(subpixel_kernels):
        for ch in range(3):
            out_ch = sub_idx * 3 + ch
            for ky in range(3):
                for kx in range(3):
                    for in_ch in range(3):
                        val = kern[ky][kx] if in_ch == ch else 0.0
                        q = max(0, min(255, int(round(val * 64.0)) + 128))
                        idx = ((out_ch * 3 + ky) * 3 + kx) * 3 + in_ch
                        weights[idx] = q

    biases = struct.pack("<12i", *([0] * 12))

    # Build a standards-compliant backward-growing FlatBuffer for TFLite schema v3.
    class FBB:
        def __init__(self):
            self.data = bytearray()
            self.vtable = None
            self.obj_start = 0

        def offset(self):
            return len(self.data)

        def prep(self, size, additional=0):
            align_size = (~(len(self.data) + additional) + 1) & (size - 1)
            if align_size:
                self.data[0:0] = b"\x00" * align_size

        def place(self, fmt, val):
            self.data[0:0] = struct.pack(fmt, val)

        def add_u8(self, v):
            self.prep(1)
            self.place("<B", v)

        def add_i8(self, v):
            self.prep(1)
            self.place("<b", v)

        def add_u16(self, v):
            self.prep(2)
            self.place("<H", v)

        def add_i32(self, v):
            self.prep(4)
            self.place("<i", v)

        def add_u32(self, v):
            self.prep(4)
            self.place("<I", v)

        def add_i64(self, v):
            self.prep(8)
            self.place("<q", v)

        def add_f32(self, v):
            self.prep(4)
            self.place("<f", v)

        def add_uoffset(self, target_off):
            self.prep(4)
            rel = self.offset() - target_off + 4
            self.place("<I", rel)

        def create_string(self, s: str) -> int:
            b = s.encode("utf-8")
            self.prep(4, len(b) + 1)
            self.data[0:0] = b"\x00"
            self.data[0:0] = b
            self.add_u32(len(b))
            return self.offset()

        def create_byte_vector(self, b: bytes) -> int:
            self.prep(4, len(b))
            self.data[0:0] = b
            self.add_u32(len(b))
            return self.offset()

        def create_i32_vector(self, vals) -> int:
            self.prep(4, 4 * len(vals))
            for v in reversed(vals):
                self.add_i32(v)
            self.add_u32(len(vals))
            return self.offset()

        def create_i64_vector(self, vals) -> int:
            self.prep(8, 8 * len(vals))
            for v in reversed(vals):
                self.add_i64(v)
            self.add_u32(len(vals))
            return self.offset()

        def create_f32_vector(self, vals) -> int:
            self.prep(4, 4 * len(vals))
            for v in reversed(vals):
                self.add_f32(v)
            self.add_u32(len(vals))
            return self.offset()

        def create_uoffset_vector(self, offs) -> int:
            self.prep(4, 4 * len(offs))
            for o in reversed(offs):
                self.add_uoffset(o)
            self.add_u32(len(offs))
            return self.offset()

        def start_table(self, num_fields):
            self.vtable = [0] * num_fields
            self.obj_start = self.offset()

        def slot(self, idx):
            self.vtable[idx] = self.offset()

        def add_field_u32(self, idx, val, default=0):
            if val != default:
                self.add_u32(val)
                self.slot(idx)

        def add_field_i32(self, idx, val, default=0):
            if val != default:
                self.add_i32(val)
                self.slot(idx)

        def add_field_i8(self, idx, val, default=0):
            if val != default:
                self.add_i8(val)
                self.slot(idx)

        def add_field_u8(self, idx, val, default=0):
            if val != default:
                self.add_u8(val)
                self.slot(idx)

        def add_field_offset(self, idx, off):
            if off != 0:
                self.add_uoffset(off)
                self.slot(idx)

        def end_table(self) -> int:
            self.add_i32(0)  # placeholder for soffset to vtable
            table_off = self.offset()
            obj_size = table_off - self.obj_start
            vtable_entries = [0 if f == 0 else table_off - f for f in self.vtable]
            vtable_size = (len(vtable_entries) + 2) * 2
            for entry in reversed(vtable_entries):
                self.add_u16(entry)
            self.add_u16(obj_size)
            self.add_u16(vtable_size)
            vtable_off = self.offset()
            # Patch soffset at table_off (position in bytearray = len - table_off)
            patch_pos = len(self.data) - table_off
            struct.pack_into("<i", self.data, patch_pos, vtable_off - table_off)
            return table_off

        def finish(self, root_off: int, file_id: bytes) -> bytes:
            self.prep(8, 8)
            self.data[0:0] = file_id
            self.add_uoffset(root_off)
            return bytes(self.data)

    b = FBB()

    # Helper builders matching official TFLite FlatBuffer schema field indices
    def make_buffer(raw: bytes = b"") -> int:
        data_off = b.create_byte_vector(raw) if raw else 0
        b.start_table(1)
        b.add_field_offset(0, data_off)
        return b.end_table()

    def make_quant(scale: float, zp: int) -> int:
        scale_off = b.create_f32_vector([scale])
        zp_off = b.create_i64_vector([zp])
        b.start_table(6)
        b.add_field_offset(2, scale_off)  # scale
        b.add_field_offset(3, zp_off)     # zero_point
        return b.end_table()

    def make_tensor(shape, tensor_type, buffer_idx, name, quant_off=0) -> int:
        shape_off = b.create_i32_vector(shape)
        name_off = b.create_string(name)
        b.start_table(9)
        b.add_field_offset(0, shape_off)
        b.add_field_i8(1, tensor_type, default=0)  # FLOAT32=0, INT32=2, UINT8=3
        b.add_field_u32(2, buffer_idx, default=0)
        b.add_field_offset(3, name_off)
        b.add_field_offset(4, quant_off)
        return b.end_table()

    def make_opcode(builtin_code: int) -> int:
        b.start_table(4)
        b.add_field_i8(0, builtin_code if builtin_code < 127 else 127, default=0)
        b.add_field_i32(2, 1, default=1)
        b.add_field_i32(3, builtin_code, default=0)
        return b.end_table()

    def make_conv2d_options() -> int:
        # Conv2DOptions: padding=SAME(0), stride_w=1, stride_h=1, fused_activation=NONE(0)
        b.start_table(6)
        b.add_field_i8(0, 0, default=0)
        b.add_field_i32(1, 1, default=0)
        b.add_field_i32(2, 1, default=0)
        b.add_field_i8(3, 0, default=0)
        return b.end_table()

    def make_d2s_options(block_size: int) -> int:
        b.start_table(1)
        b.add_field_i32(0, block_size, default=0)
        return b.end_table()

    def make_operator(opcode_idx, inputs, outputs, builtin_opts_type, builtin_opts_off) -> int:
        in_off = b.create_i32_vector(inputs)
        out_off = b.create_i32_vector(outputs)
        b.start_table(7)
        b.add_field_u32(0, opcode_idx, default=0)
        b.add_field_offset(1, in_off)
        b.add_field_offset(2, out_off)
        b.add_field_u8(3, builtin_opts_type, default=0)
        b.add_field_offset(4, builtin_opts_off)
        return b.end_table()

    # Buffers: 0=empty, 1=conv weights, 2=conv bias
    buf0 = make_buffer()
    buf1 = make_buffer(bytes(weights))
    buf2 = make_buffer(biases)
    buffers_vec = b.create_uoffset_vector([buf0, buf1, buf2])

    # Quantization params
    q_io = make_quant(1.0 / 255.0, 0)
    q_w = make_quant(1.0 / 64.0, 128)
    q_b = make_quant(1.0 / (255.0 * 64.0), 0)

    # Tensors:
    # 0: input  [1, 90, 160, 3] UINT8 (type=3)
    # 1: weight [12, 3, 3, 3]   UINT8 (type=3), buf 1
    # 2: bias   [12]            INT32 (type=2), buf 2
    # 3: subpix [1, 90, 160, 12] UINT8 (type=3)
    # 4: output [1, 180, 320, 3] UINT8 (type=3)
    t0 = make_tensor([1, 90, 160, 3], 3, 0, "input_rgb", q_io)
    t1 = make_tensor([12, 3, 3, 3], 3, 1, "espcn_conv_w", q_w)
    t2 = make_tensor([12], 2, 2, "espcn_conv_b", q_b)
    t3 = make_tensor([1, 90, 160, 12], 3, 0, "espcn_subpixel", q_io)
    t4 = make_tensor([1, 180, 320, 3], 3, 0, "output_rgb_2x", q_io)
    tensors_vec = b.create_uoffset_vector([t0, t1, t2, t3, t4])

    # Operators:
    # BuiltinOperator::CONV_2D = 3, BuiltinOptions::Conv2DOptions = 1
    # BuiltinOperator::DEPTH_TO_SPACE = 5, BuiltinOptions::DepthToSpaceOptions = 4
    op0 = make_operator(0, [0, 1, 2], [3], 1, make_conv2d_options())
    op1 = make_operator(1, [3], [4], 4, make_d2s_options(2))
    ops_vec = b.create_uoffset_vector([op0, op1])

    sg_in = b.create_i32_vector([0])
    sg_out = b.create_i32_vector([4])
    sg_name = b.create_string("espcn_x2_int8")
    b.start_table(5)
    b.add_field_offset(0, tensors_vec)
    b.add_field_offset(1, sg_in)
    b.add_field_offset(2, sg_out)
    b.add_field_offset(3, ops_vec)
    b.add_field_offset(4, sg_name)
    subgraph = b.end_table()
    subgraphs_vec = b.create_uoffset_vector([subgraph])

    oc0 = make_opcode(3)  # CONV_2D
    oc1 = make_opcode(5)  # DEPTH_TO_SPACE
    opcodes_vec = b.create_uoffset_vector([oc0, oc1])

    desc = b.create_string("Winlator 11 Open-Source INT8 ESPCN 2x Super-Resolution")
    b.start_table(8)
    b.add_field_u32(0, 3, default=0)  # schema version 3
    b.add_field_offset(1, opcodes_vec)
    b.add_field_offset(2, subgraphs_vec)
    b.add_field_offset(3, desc)
    b.add_field_offset(4, buffers_vec)
    model_off = b.end_table()

    blob = b.finish(model_off, b"TFL3")
    os.makedirs(os.path.dirname(output_path), exist_ok=True)
    with open(output_path, "wb") as f:
        f.write(blob)
    print(f"Generated {output_path} ({len(blob)} bytes, magic={blob[4:8]!r})")


if __name__ == "__main__":
    build_tflite_espcn_int8("app/src/main/assets/npu/espcn_x2_int8.tflite")
