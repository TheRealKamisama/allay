#!/usr/bin/env python3
"""Generates the GameTest structure templates (plain stone floors) used by Allay's in-world tests.

Run from the repo root:  python3 mod/tools/gen_test_structures.py
"""
import gzip
import struct
from pathlib import Path

DATA_VERSION_1_21_1 = 3955
OUT = Path(__file__).resolve().parent.parent / "src/main/resources/data/allaymcp/structure"


def _str(s: str) -> bytes:
    b = s.encode("utf-8")
    return struct.pack(">H", len(b)) + b


def tag_int(name, v):
    return b"\x03" + _str(name) + struct.pack(">i", v)


def tag_str(name, v):
    return b"\x08" + _str(name) + _str(v)


def tag_list(name, elem_type, payloads):
    return b"\x09" + _str(name) + bytes([elem_type]) + struct.pack(">i", len(payloads)) + b"".join(payloads)


def tag_compound(name, children):
    return b"\x0a" + _str(name) + b"".join(children) + b"\x00"


def compound_payload(children):
    return b"".join(children) + b"\x00"


def int_payload(v):
    return struct.pack(">i", v)


def floor(name: str, sx: int, sy: int, sz: int, block: str = "minecraft:stone"):
    blocks = []
    for x in range(sx):
        for z in range(sz):
            blocks.append(compound_payload([
                tag_list("pos", 3, [int_payload(x), int_payload(0), int_payload(z)]),
                tag_int("state", 0),
            ]))
    root = tag_compound("", [
        tag_int("DataVersion", DATA_VERSION_1_21_1),
        tag_list("size", 3, [int_payload(sx), int_payload(sy), int_payload(sz)]),
        tag_list("palette", 10, [compound_payload([tag_str("Name", block)])]),
        tag_list("blocks", 10, blocks),
        tag_list("entities", 10, []),
    ])
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / f"{name}.nbt").write_bytes(gzip.compress(root, mtime=0))


if __name__ == "__main__":
    floor("floor_8", 8, 5, 8)
    floor("floor_16", 16, 6, 16)
    floor("tall_9", 9, 16, 9)
    floor("floor_32", 32, 8, 32)
    print("wrote", sorted(p.name for p in OUT.glob("*.nbt")))
