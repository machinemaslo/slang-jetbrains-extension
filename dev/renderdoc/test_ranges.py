"""Run with python3 dev/renderdoc/test_ranges.py; no controller or GPU required."""

from pathlib import Path
import sys
import struct
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "src/main/resources/renderdoc"))
sys.modules.setdefault("renderdoc", SimpleNamespace())
from shader_reflection import record_layout, record_ranges, storage_directions
from analysis import event_ids
from graph_inputs import GraphInputs
from rd_replay import Failure


class CoverageTest(unittest.TestCase):
    def test_expanded_descriptor_cursor_preserves_slot_identity(self):
        pipe = SimpleNamespace(IsCaptureVK=lambda: True, IsCaptureD3D12=lambda: False)
        inputs = GraphInputs(None, expanded=True, offset=1024)
        inputs.vulkan_layout = lambda *_: [dict(space=2, slot=i, status="declared") for i in range(1025)]
        event = dict(accesses=[])
        inputs.collect(pipe, event, False, [], {}, {})
        self.assertEqual(1025, event["descriptorCount"])
        self.assertEqual([1024], [row["slot"] for row in event["descriptors"]])

    def test_event_limit_counts_the_union(self):
        timeline = range(1, 100_002)
        self.assertEqual(list(timeline), list(event_ids(timeline, timeline, len(timeline))))
        self.assertEqual([1, 2, 3], list(event_ids([1, 3], [2], 3)))
        with self.assertRaisesRegex(Failure, "unique event limit"):
            list(event_ids([1, 3], [2, 4], 3))

    def test_late_event_retains_bindings_after_constant_exhaustion(self):
        variables = [SimpleNamespace(name=f"field{i}", byteOffset=i * 4) for i in range(33)]
        block = SimpleNamespace(fixedBindSetOrSpace=0, fixedBindNumber=0, byteSize=132,
                                variables=variables, name="settings")
        shader = SimpleNamespace(constantBlocks=[block])
        use = SimpleNamespace(access=SimpleNamespace(index=0, staticallyUnused=False), descriptor=None)
        pipe = SimpleNamespace(IsCaptureVK=lambda: True, IsCaptureD3D12=lambda: False,
                               GetShaderReflection=lambda stage: shader, GetSamplers=lambda *_: [],
                               GetConstantBlocks=lambda *_: [use])

        def collect(expanded, remaining):
            inputs = GraphInputs(None, expanded)
            inputs.remaining = remaining
            inputs.vulkan_layout = lambda *_: [dict(space=0, slot=i, status="declared") for i in range(65)]
            event = dict(accesses=[])
            with patch("bindings.constant_source", return_value="PushConstants"), \
                    patch("descriptors.constant_values") as read_values:
                inputs.collect(pipe, event, True, [(0, "shader")], {}, {})
                read_values.assert_not_called()
            return event

        summary = collect(False, 4096)
        self.assertEqual(65, summary["descriptorCount"])
        self.assertEqual(64, len(summary["descriptors"]))
        self.assertEqual(32, len(summary["push"][0]["fields"]))
        self.assertEqual({"name": "field31", "offset": 124}, summary["push"][0]["fields"][-1])
        self.assertEqual("limited", summary["constantCoverage"])
        exhausted = collect(False, 0)
        self.assertEqual("limited", exhausted["constantCoverage"])
        self.assertNotIn("push", exhausted)
        self.assertEqual(summary["descriptors"], exhausted["descriptors"])
        expanded = collect(True, 4096)
        self.assertEqual(65, len(expanded["descriptors"]))
        self.assertEqual(33, len(expanded["push"][0]["fields"]))
        self.assertNotIn("bindingCoverage", expanded)
        self.assertNotIn("constantCoverage", expanded)


def member(name, offset, children=(), count=1, stride=0):
    value = SimpleNamespace(members=children, elements=count, arrayByteStride=stride,
                            baseType=SimpleNamespace(name="Float"), rows=1, columns=4,
                            RowMajor=lambda: False, matrixByteStride=0)
    return SimpleNamespace(name=name, type=value, bitFieldSize=0, byteOffset=offset)


class RangeTest(unittest.TestCase):
    layout = record_layout("Tile", 160, [
        member("header", 0),
        member("layers", 32, [member("colors", 8, count=2, stride=24)], count=2, stride=64)
    ])

    def test_component_of_nested_array(self):
        self.assertEqual(record_ranges(self.layout, {(0, 2, 1, 1, 0, 1, 3)}),
                         [dict(offset=460, size=4)])

    def test_aggregate_excludes_padding(self):
        self.assertEqual(record_ranges(self.layout, {(0, 0, 1, 0)}),
                         [dict(offset=40, size=16), dict(offset=64, size=16)])

    def test_incomplete_evidence_invalidates_all_ranges(self):
        for invalid in ((0, -1), (0, 0, 2), (0, 0, 1, -1), (0, 0, 1, 2),
                        (0, 0, 1, 1, 0, 2), (0, 0, 1, 1, 0, 0, 4)):
            self.assertEqual(record_ranges(self.layout, {(0, 0, 0), invalid}), [])

    def test_conflicting_bindings_discard_previously_collected_paths(self):
        words = [0x07230203, 0x10000, 0, 64, 0]

        def emit(opcode, *args):
            words.extend([((len(args) + 1) << 16) | opcode, *args])

        emit(15, 5, 10, 0)
        for variable in (1, 2):
            emit(71, variable, 33, 3)
            emit(71, variable, 34, 4)
            emit(59, 20, variable, 12)
        emit(43, 21, 5, 0)
        emit(54, 22, 10, 0, 23)
        emit(248, 11)
        emit(65, 24, 12, 1, 5, 5)
        emit(61, 21, 13, 12)
        emit(253)
        emit(56)
        paths = {}
        directions = storage_directions(struct.pack(f"<{len(words)}I", *words), paths)
        self.assertEqual(directions, {(4, 3): "MODIFY"})
        self.assertEqual(paths, {})


if __name__ == "__main__":
    unittest.main()
