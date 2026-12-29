#!/usr/bin/env python3
"""Check a Zig-built arm64 Mach-O. Native macOS regression tests run separately."""

import hashlib
import struct
import sys
from pathlib import Path


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


def check_signature(data, start, length):
    # Embedded ad hoc signature, SHA-256 CodeDirectory, no Apple signing identity.
    def u32(pos):
        return struct.unpack_from(">I", data, pos)[0]

    require(u32(start) == 0xfade0cc0 and u32(start + 4) <= length <= len(data) - start,
            "Bad signature container")
    slots = {u32(i): start + u32(i + 4)
             for i in range(start + 12, start + 12 + 8 * u32(start + 8), 8)}
    cd = slots[0]
    require(u32(cd) == 0xfade0c02 and u32(cd + 12) & 2, "Missing ad hoc CodeDirectory")
    pages = u32(cd + 28)
    block = 1 << data[cd + 39]
    first = cd + u32(cd + 16)
    require(data[cd + 36:cd + 38] == bytes([32, 2]) and u32(cd + 32) == start and
            pages == (start + block - 1) // block and first + 32 * pages <= cd + u32(cd + 4),
            "Unexpected code signature layout")
    for i in range(pages):
        digest = hashlib.sha256(data[i * block:min(start, (i + 1) * block)]).digest()
        require(digest == data[first + 32 * i:first + 32 * (i + 1)], f"Bad signature page {i}")
    return pages


def check(path):
    data = path.read_bytes()
    magic, cpu, _, kind, commands, _, flags, _ = struct.unpack_from("<8I", data)
    require((magic, cpu, kind) == (0xfeedfacf, 0x0100000c, 6) and flags & 1,
            "Expected a linked arm64 Mach-O dynamic library")
    offset = 32
    dependencies = []
    install_name = signature = target = symbols = None
    for _ in range(commands):
        cmd, size = struct.unpack_from("<II", data, offset)
        require(size >= 8 and offset + size <= len(data), "Bad Mach-O load command")
        if cmd == 2:  # LC_SYMTAB
            symbols = struct.unpack_from("<4I", data, offset + 8)
        elif cmd == 0x32:  # LC_BUILD_VERSION
            target = struct.unpack_from("<II", data, offset + 8)
        elif cmd == 0x1d:  # LC_CODE_SIGNATURE
            signature = struct.unpack_from("<II", data, offset + 8)
        elif cmd in (0xc, 0xd, 0x80000018, 0x8000001f, 0x80000023):
            pos = offset + struct.unpack_from("<I", data, offset + 8)[0]
            name = data[pos:data.index(0, pos, offset + size)]
            if cmd == 0xd:
                install_name = name
            else:
                dependencies.append(name)
        offset += size
    require(target == (1, 0xb0000), "Expected macOS deployment target 11.0")
    require(install_name == b"@rpath/libbulletjme.dylib" and
            dependencies == [b"/usr/lib/libSystem.B.dylib"], "Unexpected dynamic dependency")
    require(signature and symbols, "Missing signature or symbol table")
    pages = check_signature(data, *signature)
    exports = set()
    sym, count, strings, length = symbols
    for i in range(count):
        index, kind = struct.unpack_from("<IB", data, sym + i * 16)
        if kind & 0xf != 0xf:  # N_SECT | N_EXT
            continue
        pos = strings + index
        name = data[pos:data.index(0, pos, strings + length)]
        if name.startswith(b"_Java_"):
            exports.add(name[1:])
    names = b"".join(e + b"\n" for e in sorted(exports))
    require(hashlib.sha256(names).hexdigest() == "861519e5a6772323ba2cad533364c21bf2395f3f77f143c4e1cd98effbcc741a",
            "Unexpected JNI export set")
    print(f"macOS 11.0 arm64, libSystem, {len(exports)} JNI exports, {pages} signature pages OK")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
