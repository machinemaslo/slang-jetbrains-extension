import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

if __package__:
    from . import listings
else:
    import listings


class ListingTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        data = bytearray(100)
        data[:4] = b"MTLB"
        data[16:24] = len(data).to_bytes(8, "little")
        self.library = self.directory / "fill.metallib"
        self.library.write_bytes(data)
        self.metal = "file format metallib\ndefine void @main_0() {\n store float 1\n ret void\n}\n!air.kernel = !{!1}"
        (self.directory / "metallib.validation.log").write_text("fill.metallib: " + self.metal)

    def test_metal_compares_body_ignoring_input_path_only(self):
        listing = self.directory / "fill.metallib-asm"
        for change, expected in (("1", "passed"), ("2", "failed")):
            listing.write_text("/tmp/other: " + self.metal.replace("float 1", f"float {change}"))
            result = listings.compare(self.directory, "metallib", {"status": "passed"})
            self.assertEqual(expected, result["status"])
        self.library.write_bytes(self.library.read_bytes()[:-1])
        with self.assertRaisesRegex(ValueError, "MTLB"):
            listings.inspect(self.directory, "metallib")

    def test_directx_listings_match_native_dump_and_reject_changed_instructions(self):
        bodies = {
            "dxil": 'define void @main() {\n call void @dx.op.bufferStore.f32(1)\n ret void\n}\n!"cs", i32 6, i32 0',
            "dxbc": "cs_5_0\ndcl_thread_group 1, 1, 1\ndcl_uav_structured u0, 24\nstore_structured u0.xy\nret",
        }
        for target, text in bodies.items():
            banner = "Microsoft (R) Direct3D Shader Compiler 10.1\nCopyright (C) 2013\n\n" if target == "dxbc" else ""
            (self.directory / f"{target}.validation.log").write_text(banner + text + "\n\n")
            listing = self.directory / f"fill.{target}-asm"
            with self.subTest(target=target), patch.object(listings.windows, "_inspect"):
                listing.write_bytes(text.replace("\n", "\r\n").encode() + b"\r\n\0")
                status = {"status": "passed"}
                self.assertEqual("passed", listings.compare(self.directory, target, status)["status"])
                for corrupt in (text + "\nextra", text.replace("ret", "bad"), text + "\0hidden"):
                    listing.write_text(corrupt)
                    self.assertEqual("failed", listings.compare(self.directory, target, status)["status"])
                self.assertEqual("skipped", listings.compare(self.directory, target, {"status": "failed"})["status"])
