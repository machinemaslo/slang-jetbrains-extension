"""Linux differential checks for the pinned Slang CLI. Never execute generated code."""

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
COMPILER = os.environ.get("SLANGC", ROOT / "vcpkg_installed/x64-linux/tools/shader-slang/slangc")
FILL = ROOT / "dev/playground/renderdoc/fill.comp.slang"


def run(*args):
    result = subprocess.run(args, capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise AssertionError(f"{args}: {result.stderr}{result.stdout}")
    return result.stdout


def layout(path):
    parameters = json.loads(path.read_text())["parameters"]
    tiles, = (item for item in parameters if item["name"] == "tiles")
    record = tiles["type"]["resultType"]
    size, = (item for item in record["sizes"] if item["kind"] == "uniform")
    fields = record["fields"]
    if [field["name"] for field in fields] != ["scale", "tint", "weight"]:
        raise AssertionError(fields)
    return size["value"], tuple(field["binding"]["offset"] for field in fields)


class TargetReflection(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.report = self.root / "reflection.json"

    def compile(self, *options, source=FILL):
        self.report.unlink(missing_ok=True)
        run(COMPILER, source, "-entry", "main", *options, "-reflection-json", self.report)
        return layout(self.report)

    def test_advertised_frontends(self):
        targets = set(re.findall(r"^  ([\w-]+)", run(COMPILER, "-h", "target"), re.M)) - {"unknown", "none"}
        unavailable = {"c": "E36107", "cuobj": "E52009", "host-cpp": "E52009", "torch": "E52009"}
        compact = set("hlsl dxbc dxbc-asm dxil dxil-asm cpp hpp exe shader-sharedlib sharedlib host-callable "
                      "object-code host-host-callable metal metallib metallib-asm slangvm".split())
        aligned = set("glsl spirv spirv-asm cuda cuh ptx wgsl wgsl-spirv-asm wgsl-spirv "
                      "host-object-code llvm-host-ir llvm-shader-ir".split())
        self.assertEqual(targets, compact | aligned | unavailable.keys())
        for target in sorted(targets):
            with self.subTest(target=target):
                args = ("-target", target, "-no-codegen", "-o", self.root / "out")
                if target in unavailable:
                    with self.assertRaisesRegex(AssertionError, unavailable[target]):
                        self.compile(*args)
                    self.assertFalse(self.report.exists())
                else:
                    expected = (24, (0, 4, 20)) if target in compact else (48, (0, 16, 32))
                    self.assertEqual(expected, self.compile(*args))

    def test_multi_target_json_describes_only_first_target(self):
        spirv = ("-target", "spirv", "-o", self.root / "fill.spv")
        hlsl = ("-target", "hlsl", "-o", self.root / "fill.hlsl")
        self.assertEqual((48, (0, 16, 32)), self.compile(*spirv, *hlsl))
        self.assertEqual((24, (0, 4, 20)), self.compile(*hlsl, *spirv))

    def test_declarations_do_not_establish_entry_point_usage(self):
        source = self.root / "usage.slang"
        source.write_text("""[[vk::binding(0,0)]] RWStructuredBuffer<float> active;
[[vk::binding(1,0)]] StructuredBuffer<float> unused;
[shader("compute")] [numthreads(1,1,1)] void main() { active[0] = 1; }
""")
        binary = self.root / "usage.spv"
        args = (COMPILER, source, "-entry", "main", "-target", "spirv", "-o", binary,
                "-reflection-json", self.report)
        run(*args, "-no-codegen")
        frontend = json.loads(self.report.read_text())
        self.assertEqual(["active", "unused"], [item["name"] for item in frontend["parameters"]])
        self.assertNotIn("bindings", frontend["entryPoints"][0])
        self.report.unlink()
        run(*args)
        bindings = json.loads(self.report.read_text())["entryPoints"][0]["bindings"]
        self.assertEqual({"active": 1, "unused": 0}, {item["name"]: item["binding"]["used"] for item in bindings})
        text = run("spirv-dis", binary)
        self.assertEqual([("active", "0")], re.findall(r"OpDecorate %(\w+) Binding (\d+)", text))

    def test_multi_entry_usage_requires_entry_specific_evidence(self):
        source = self.root / "entries.slang"
        binary = self.root / "entries.spv"
        source.write_text("""[[vk::binding(3,1)]] RWStructuredBuffer<float> a : register(u3, space1);
[[vk::binding(4,1)]] RWStructuredBuffer<float> b : register(u4, space1);
[shader("compute")] [numthreads(1,1,1)] void first() { a[1] = 1; }
[shader("compute")] [numthreads(1,1,1)] void second() { b[1] = 1; }
""")
        run(COMPILER, source, "-target", "spirv", "-entry", "first", "-entry", "second",
            "-o", binary, "-reflection-json", self.report)
        entries = json.loads(self.report.read_text())["entryPoints"]
        self.assertEqual(["first", "second"], [entry["name"] for entry in entries])
        for entry in entries:
            bindings = entry["bindings"]
            self.assertEqual(["a", "b"], [item["name"] for item in bindings])
            self.assertTrue(all("used" not in item["binding"] for item in bindings))
        run("spirv-val", "--target-env", "vulkan1.2", binary)
        text = run("spirv-dis", binary)
        interfaces = re.findall(r'OpEntryPoint GLCompute %\w+ "(\w+)" (.+)', text)
        self.assertEqual([("first", "%a"), ("second", "%b")], interfaces)
        stripped = self.root / "stripped.spv"
        run("spirv-opt", "--strip-debug", binary, "-o", stripped)
        run("spirv-val", "--target-env", "vulkan1.2", stripped)
        stripped_text = run("spirv-dis", stripped)
        self.assertNotIn("OpName ", stripped_text)
        self.assertEqual(["3", "4"], sorted(re.findall(r"OpDecorate %\w+ Binding (\d+)", stripped_text)))

    def spirv_layout(self, binary):
        text = run("spirv-dis", binary)
        members = re.findall(r"OpMemberDecorate %Probe\w* (\d+) Offset (\d+)", text)
        offsets = sorted((int(i), int(n)) for i, n in members)
        self.assertEqual([0, 1, 2], [i for i, _ in offsets])
        stride, = re.findall(r"OpDecorate %_runtimearr_Probe\w* ArrayStride (\d+)", text)
        return int(stride), tuple(n for _, n in offsets)

    def test_explicit_offset_disagrees_with_json(self):
        source = self.root / "offset.slang"
        binary = self.root / "offset.spv"
        source.write_text("""struct Probe { float scale; [[vk::offset(64)]] float4 tint; float weight; };
RWStructuredBuffer<Probe> tiles;
[shader("compute")] [numthreads(1,1,1)] void main() { tiles[1].weight = 1; }
""")
        args = ("-target", "spirv", "-o", binary)
        self.assertEqual((48, (0, 16, 32)), self.compile(*args, "-no-codegen", source=source))
        self.assertEqual((48, (0, 16, 32)), self.compile(*args, source=source))
        run("spirv-val", "--target-env", "vulkan1.2", binary)
        self.assertEqual((96, (0, 64, 80)), self.spirv_layout(binary))
        source.write_text(source.read_text().replace("offset(64)", "offset(0)"))
        binary.unlink()
        self.assertEqual((48, (0, 16, 32)), self.compile(*args, source=source))
        with self.assertRaisesRegex(AssertionError, "overlaps"):
            run("spirv-val", "--target-env", "vulkan1.2", binary)

    def test_spirv_offsets_and_array_stride(self):
        source = self.root / "probe.slang"
        binary = self.root / "probe.spv"
        for field in ("float3", "float4", "float3[2]", "float2x3", "double3", "float2[2][3]", "Nested", "bool", "half3"):
            for flag in ("-matrix-layout-row-major", "-matrix-layout-column-major", "-fvk-use-scalar-layout",
                         "-fvk-use-dx-layout"):
                with self.subTest(field=field, flag=flag):
                    source.write_text(f"""struct Nested {{ float a; float3 b; }};
struct Probe {{ float scale; {field} tint; float weight; }};
RWStructuredBuffer<Probe> tiles;
[shader("compute")] [numthreads(1,1,1)] void main() {{ tiles[1].weight = 1; }}
""")
                    args = ("-target", "spirv", flag, "-o", binary)
                    frontend = self.compile(*args, "-no-codegen", source=source)
                    binary.unlink(missing_ok=True)
                    size, offsets = self.compile(*args, source=source)
                    self.assertEqual(frontend, (size, offsets))
                    options = ["--scalar-block-layout"] if flag.startswith("-fvk") else []
                    run("spirv-val", "--target-env", "vulkan1.2", *options, binary)
                    stride, emitted = self.spirv_layout(binary)
                    self.assertEqual(offsets, emitted)
                    if field == "double3" and flag.startswith("-fvk"):
                        self.assertEqual((36, 40), (size, stride))
                    else:
                        self.assertEqual(size, stride)

    def test_cpp_host_layout(self):
        cpp = self.root / "fill.cpp"
        size, offsets = self.compile("-target", "cpp", "-o", cpp)
        with cpp.open("a") as output:
            output.write(f"\n#include <cstddef>\nstatic_assert(sizeof(Tile_0) == {size});\n")
            for field, offset in zip(("scale", "tint", "weight"), offsets, strict=True):
                output.write(f"static_assert(offsetof(Tile_0, {field}_0) == {offset});\n")
        run("clang++", "-std=c++17", "-fsyntax-only", cpp)


if __name__ == "__main__":
    unittest.main()
