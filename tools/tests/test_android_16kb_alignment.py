from __future__ import annotations

import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.verify_android_16kb_apk_alignment import AlignmentError, inspect_apk, inspect_elf


PAGE = 16 * 1024


def elf32(*, align: int = PAGE, virtual_address: int = PAGE) -> bytes:
    data = bytearray(84)
    data[:7] = b"\x7fELF\x01\x01\x01"
    struct.pack_into("<HHI", data, 16, 3, 40, 1)
    struct.pack_into("<I", data, 28, 52)
    struct.pack_into("<HHH", data, 40, 52, 32, 1)
    struct.pack_into("<IIIIIIII", data, 52, 1, 0, virtual_address, virtual_address, 84, 84, 5, align)
    return bytes(data)


def elf64(*, align: int = PAGE, virtual_address: int = PAGE) -> bytes:
    data = bytearray(120)
    data[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<HHI", data, 16, 3, 62, 1)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HHH", data, 52, 64, 56, 1)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, virtual_address, virtual_address, 120, 120, align)
    return bytes(data)


def write_apk(path: Path, payload: bytes, *, aligned: bool = True, compression: int = zipfile.ZIP_STORED) -> None:
    entry = "lib/x86_64/libserea_android_bridge.so"
    info = zipfile.ZipInfo(entry)
    info.compress_type = compression
    if aligned:
        base = 30 + len(entry.encode("utf-8"))
        padding = (-base) % PAGE
        if padding and padding < 4:
            padding += PAGE
        if padding:
            info.extra = struct.pack("<HH", 0xFFFF, padding - 4) + bytes(padding - 4)
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr(info, payload)


class Android16KbAlignmentTest(unittest.TestCase):
    def test_accepts_16kb_aligned_elf32_and_elf64_load_segments(self) -> None:
        self.assertEqual(PAGE, inspect_elf(elf32(), "arm64-v8a/lib.so")[0]["align"])
        self.assertEqual(PAGE, inspect_elf(elf64(), "x86_64/lib.so")[0]["align"])

    def test_rejects_4kb_load_alignment(self) -> None:
        with self.assertRaisesRegex(AlignmentError, "below 16 KB"):
            inspect_elf(elf64(align=4096), "x86_64/lib.so")

    def test_rejects_noncongruent_load_offset_and_virtual_address(self) -> None:
        with self.assertRaisesRegex(AlignmentError, "congruent"):
            inspect_elf(elf64(virtual_address=PAGE + 4096), "x86_64/lib.so")

    def test_requires_stored_native_library_data_to_be_16kb_aligned_in_apk(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            apk = Path(temporary) / "aligned.apk"
            write_apk(apk, elf64())
            native = inspect_apk(apk, require_native=True)
            self.assertEqual("lib/x86_64/libserea_android_bridge.so", native[0]["path"])
            self.assertEqual(0, native[0]["data_offset"] % PAGE)

    def test_rejects_unaligned_or_compressed_native_library_entries(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            unaligned = Path(temporary) / "unaligned.apk"
            write_apk(unaligned, elf64(), aligned=False)
            with self.assertRaisesRegex(AlignmentError, "APK data offset"):
                inspect_apk(unaligned, require_native=True)

            compressed = Path(temporary) / "compressed.apk"
            write_apk(compressed, elf64(), compression=zipfile.ZIP_DEFLATED)
            with self.assertRaisesRegex(AlignmentError, "uncompressed"):
                inspect_apk(compressed, require_native=True)

    def test_rejects_truncated_or_non_elf_native_payload(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            apk = Path(temporary) / "invalid.apk"
            write_apk(apk, b"not an ELF")
            with self.assertRaisesRegex(AlignmentError, "ELF header"):
                inspect_apk(apk, require_native=True)


if __name__ == "__main__":
    unittest.main()
