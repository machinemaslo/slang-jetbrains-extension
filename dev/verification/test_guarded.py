import base64
import hashlib
import json
from pathlib import Path
import struct
import tempfile
import unittest

from dev.renderdoc.replay_host import canonical_trace
from . import nvidia, oracle


class GuardedTest(unittest.TestCase):
    def setUp(self):
        self.raw = []
        for values in [(2, 3, 4, 5, 6, 9), (-1, 9, -3, 2, 0.5, 10), None]:
            data = bytearray(b"\xa5" * 608)
            if values:
                for start, delta in ((256, 0), (304, 16)):
                    struct.pack_into("<f12x4ff", data, start, *(v + delta for v in values))
            self.raw.append(data)
        self.observation = {"ptx": "known", "device": "synthetic", "driver": 12090, "capability": [7, 5],
                            "launch": [1, 1, 1, 2, 1, 1], "cases": [
                                {"inputs": inputs, "bytes": base64.b64encode(raw).decode()}
                                for raw, (inputs, _) in zip(self.raw, oracle.CASES)]}

    def test_every_byte_except_record_padding_is_checked(self):
        self.assertEqual(len(oracle.verify(self.observation, "known")), 4)
        for case, data in enumerate(self.raw):
            for pos in range(608):
                changed = data.copy()
                changed[pos] ^= 1
                record = self.observation["cases"][case]
                prior = record["bytes"]
                record["bytes"] = base64.b64encode(changed).decode()
                lane = (pos - 256) % 48
                if case < 2 and 256 <= pos < 352 and (4 <= lane < 16 or lane >= 36):
                    oracle.verify(self.observation, "known")
                else:
                    with self.assertRaises(ValueError, msg=(case, pos)):
                        oracle.verify(self.observation, "known")
                record["bytes"] = prior

    def test_stride_swaps_empty_and_stale_identity(self):
        data = self.raw[0]
        wrong = data.copy()
        wrong[280:328] = data[304:352]
        wrong[328:352] = b"\xa5" * 24
        for raw in (wrong, data[:256] + data[304:352] + data[256:304] + data[352:], data[:-1], self.raw[2]):
            self.observation["cases"][0]["bytes"] = base64.b64encode(raw).decode()
            with self.assertRaises(ValueError):
                oracle.verify(self.observation, "known")
        self.observation["cases"][0]["bytes"] = base64.b64encode(data).decode()
        for key, value in (("device", ""), ("driver", False), ("capability", []), ("ptx", "wrong"),
                           ("launch", [1] * 6)):
            with self.assertRaises(ValueError):
                oracle.verify({**self.observation, key: value}, "known")
        self.observation["cases"][1]["inputs"] = []
        with self.assertRaises(ValueError):
            oracle.verify(self.observation, "known")

    def test_offline_replay_never_loads_ptx(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            data = b".target sm_75\n.const .align 8 .b8 SLANG_globalParams[32];\n.visible .entry main_0() {}"

            def field(name, offset, size):
                return {"name": name, "binding": {"offset": offset, "size": size}}

            tile = {"fields": [field("scale", 0, 4), field("tint", 16, 16), field("weight", 32, 4)],
                    "sizes": [{"kind": "uniform", "value": 48, "alignment": 16}]}
            params = [field("tiles", 0, 16), field("settings", 16, 8), field("material", 24, 8)]
            params[0]["type"] = {"resultType": tile}
            entry = {"name": "main", "stage": "compute", "threadGroupSize": [2, 1, 1]}
            reflection = {"entryPoints": [entry], "parameters": params}
            nvidia.evidence.save(root / "reflection.json", reflection)
            (root / nvidia.SOURCE.name).write_bytes(nvidia.SOURCE.read_bytes())
            self.observation["ptx"] = hashlib.sha256(data).hexdigest()
            identity = {"recipe": 4, "producer": "slang", "version": nvidia.SLANG["version"],
                        "reflection": nvidia.evidence.sha256(root / "reflection.json"),
                        "source": nvidia.evidence.sha256(nvidia.SOURCE), "helper": nvidia.evidence.sha256(nvidia.HELPER),
                        "ptx": self.observation["ptx"], "compiler": "0" * 64, "nonce": "0" * 32}
            (root / "guarded.ptx").write_bytes(data)
            nvidia.evidence.save(root / "inputs.json", identity)
            response = dict(identity=identity, stdout=json.dumps(self.observation), stderr="", code=0)
            nvidia.evidence.save(root / "result.json", response)
            self.assertEqual(nvidia.replay(root)["status"], "passed")
            for change in ({"status": "passed", "code": 77}, {"identity": {**identity, "producer": "nvcc"}}):
                with self.assertRaises(ValueError):
                    nvidia.replay(root, nvidia.PREFIX + json.dumps({**response, **change}))
            tile["sizes"][0]["value"] = 24
            with self.assertRaisesRegex(ValueError, "layout"):
                oracle.check_layout(reflection)
            (root / "guarded.ptx").write_bytes(b"modified")
            with self.assertRaises(ValueError):
                nvidia.replay(root)

    def test_capture_local_ids_preserve_aliases(self):
        trace = b"store\tResourceId::93/mip0\nsample\tResourceId::93/mip0\n"
        self.assertEqual(canonical_trace(trace), canonical_trace(trace.replace(b"93", b"95")))
        self.assertNotEqual(canonical_trace(trace), canonical_trace(trace.replace(b"93", b"95", 1)))
        self.assertNotEqual(canonical_trace(trace), canonical_trace(trace.replace(b"mip0", b"mip1")))
