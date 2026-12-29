#!/usr/bin/env python3
"""Fail-closed ELF LOAD and APK placement checks for Android 16 KB pages."""
from __future__ import annotations

import argparse
import hashlib
import struct
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Any

PAGE_SIZE = 16 * 1024
PT_LOAD = 1
ELF_MACHINES = {
    "armeabi-v7a": 40,  # EM_ARM
    "arm64-v8a": 183,   # EM_AARCH64
    "x86": 3,           # EM_386
    "x86_64": 62,       # EM_X86_64
    "riscv64": 243,     # EM_RISCV
}


class AlignmentError(ValueError):
    """An APK or native ELF does not meet the requested 16 KB alignment."""


def inspect_elf(data: bytes, label: str) -> list[dict[str, int]]:
    if len(data) < 52 or data[:4] != b"\x7fELF":
        raise AlignmentError(f"{label}: invalid or truncated ELF header")
    elf_class = data[4]
    data_encoding = data[5]
    if elf_class not in (1, 2) or data_encoding not in (1, 2):
        raise AlignmentError(f"{label}: unsupported ELF class or byte order")
    endian = "<" if data_encoding == 1 else ">"
    if elf_class == 1:
        if len(data) < 52:
            raise AlignmentError(f"{label}: truncated ELF32 header")
        machine = struct.unpack_from(endian + "H", data, 18)[0]
        phoff = struct.unpack_from(endian + "I", data, 28)[0]
        ehsize = struct.unpack_from(endian + "H", data, 40)[0]
        phentsize = struct.unpack_from(endian + "H", data, 42)[0]
        phnum = struct.unpack_from(endian + "H", data, 44)[0]
        expected_phentsize = 32
    else:
        if len(data) < 64:
            raise AlignmentError(f"{label}: truncated ELF64 header")
        machine = struct.unpack_from(endian + "H", data, 18)[0]
        phoff = struct.unpack_from(endian + "Q", data, 32)[0]
        ehsize = struct.unpack_from(endian + "H", data, 52)[0]
        phentsize = struct.unpack_from(endian + "H", data, 54)[0]
        phnum = struct.unpack_from(endian + "H", data, 56)[0]
        expected_phentsize = 56
    if ehsize < (52 if elf_class == 1 else 64):
        raise AlignmentError(f"{label}: invalid ELF header size")
    if phnum == 0 or phnum > 4096 or phentsize < expected_phentsize:
        raise AlignmentError(f"{label}: invalid program-header table dimensions")
    if phoff + phentsize * phnum > len(data):
        raise AlignmentError(f"{label}: program-header table exceeds ELF file")

    segments: list[dict[str, int]] = []
    for index in range(phnum):
        offset = phoff + index * phentsize
        if elf_class == 1:
            p_type, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_flags, p_align = struct.unpack_from(
                endian + "IIIIIIII", data, offset
            )
        else:
            p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = struct.unpack_from(
                endian + "IIQQQQQQ", data, offset
            )
        if p_type != PT_LOAD:
            continue
        if p_align < PAGE_SIZE:
            raise AlignmentError(f"{label}: PT_LOAD[{index}] p_align=0x{p_align:x} is below 16 KB")
        if p_align & (p_align - 1):
            raise AlignmentError(f"{label}: PT_LOAD[{index}] p_align is not a power of two")
        if p_offset % p_align != p_vaddr % p_align:
            raise AlignmentError(f"{label}: PT_LOAD[{index}] p_offset and p_vaddr are not congruent")
        if p_offset + p_filesz > len(data):
            raise AlignmentError(f"{label}: PT_LOAD[{index}] file range exceeds the ELF payload")
        segments.append({"index": index, "offset": p_offset, "vaddr": p_vaddr, "align": p_align})
    if not segments:
        raise AlignmentError(f"{label}: ELF contains no PT_LOAD segment")
    return segments


def _native_entries(archive: zipfile.ZipFile) -> list[zipfile.ZipInfo]:
    return sorted(
        (info for info in archive.infolist() if info.filename.startswith("lib/") and info.filename.endswith(".so")),
        key=lambda info: info.filename,
    )


def _local_data_offset(apk: Path, info: zipfile.ZipInfo) -> int:
    with apk.open("rb") as raw:
        raw.seek(info.header_offset)
        header = raw.read(30)
        if len(header) != 30 or struct.unpack_from("<I", header, 0)[0] != 0x04034B50:
            raise AlignmentError(f"{apk.name}:{info.filename}: invalid ZIP local file header")
        name_length, extra_length = struct.unpack_from("<HH", header, 26)
        data_offset = info.header_offset + 30 + name_length + extra_length
        if data_offset + info.compress_size > apk.stat().st_size:
            raise AlignmentError(f"{apk.name}:{info.filename}: ZIP payload exceeds APK length")
        return data_offset


def inspect_apk(apk: Path, *, require_native: bool = False) -> list[dict[str, Any]]:
    apk = Path(apk)
    if not apk.is_file() or not zipfile.is_zipfile(apk):
        raise AlignmentError(f"{apk}: missing or invalid APK/ZIP")
    results: list[dict[str, Any]] = []
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = _native_entries(archive)
            if require_native and not entries:
                raise AlignmentError(f"{apk.name}: expected native shared libraries but found none")
            for info in entries:
                if info.compress_type != zipfile.ZIP_STORED:
                    raise AlignmentError(f"{apk.name}:{info.filename}: native library must be uncompressed for direct APK loading")
                data_offset = _local_data_offset(apk, info)
                if data_offset % PAGE_SIZE:
                    raise AlignmentError(
                        f"{apk.name}:{info.filename}: APK data offset 0x{data_offset:x} is not 16 KB aligned"
                    )
                parts = info.filename.split("/")
                if len(parts) != 3 or parts[1] not in ELF_MACHINES:
                    raise AlignmentError(f"{apk.name}:{info.filename}: unknown Android ABI path")
                payload = archive.read(info)
                segments = inspect_elf(payload, f"{apk.name}:{info.filename}")
                machine = struct.unpack_from("<H" if payload[5] == 1 else ">H", payload, 18)[0]
                expected_machine = ELF_MACHINES[parts[1]]
                if machine != expected_machine:
                    raise AlignmentError(
                        f"{apk.name}:{info.filename}: ELF machine {machine} does not match ABI {parts[1]} ({expected_machine})"
                    )
                results.append(
                    {
                        "path": info.filename,
                        "abi": parts[1],
                        "data_offset": data_offset,
                        "sha256": hashlib.sha256(payload).hexdigest(),
                        "segments": segments,
                    }
                )
    except zipfile.BadZipFile as error:
        raise AlignmentError(f"{apk}: invalid APK ZIP structure: {error}") from error
    return results


def verify_zipalign(zipalign: Path, apk: Path) -> str:
    if not Path(zipalign).is_file():
        raise AlignmentError(f"zipalign tool does not exist: {zipalign}")
    result = subprocess.run(
        [str(zipalign), "-c", "-P", "16", "-v", "4", str(apk)],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    if result.returncode != 0:
        raise AlignmentError(f"zipalign rejected {apk}:\n{result.stdout}")
    return result.stdout.strip()


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", action="append", required=True, type=Path)
    parser.add_argument("--require-native", action="append", default=[], type=Path)
    parser.add_argument("--zipalign", required=True, type=Path)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--build-sha", required=True)
    parser.add_argument("--run-id", required=True)
    args = parser.parse_args(argv)
    if len(args.source_sha) != 40 or len(args.build_sha) != 40:
        raise AlignmentError("source and build SHA values must be full 40-character Git commit IDs")
    apk_set = {path.resolve() for path in args.apk}
    if any(path.resolve() not in apk_set for path in args.require_native):
        raise AlignmentError("--require-native must name one of the supplied --apk files")

    print(f"source_sha={args.source_sha}")
    print(f"build_sha={args.build_sha}")
    print(f"github_run_id={args.run_id}")
    for apk in args.apk:
        results = inspect_apk(apk, require_native=apk.resolve() in {path.resolve() for path in args.require_native})
        print(f"apk={apk} sha256={hashlib.sha256(apk.read_bytes()).hexdigest()}")
        if not results:
            print(f"apk={apk} native_libraries=none")
        for item in results:
            print(
                f"native={item['path']} abi={item['abi']} apk_data_offset=0x{item['data_offset']:x} "
                f"sha256={item['sha256']}"
            )
            for segment in item["segments"]:
                print(
                    f"  PT_LOAD[{segment['index']}] offset=0x{segment['offset']:x} "
                    f"vaddr=0x{segment['vaddr']:x} p_align=0x{segment['align']:x}"
                )
        output = verify_zipalign(args.zipalign, apk)
        print(f"zipalign_16kb=PASS apk={apk}\n{output}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main(sys.argv[1:]))
    except (AlignmentError, OSError, subprocess.SubprocessError) as error:
        print(f"16 KB APK alignment verification failed: {error}", file=sys.stderr)
        raise SystemExit(1)
