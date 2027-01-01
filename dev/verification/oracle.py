"""Data-only CUDA recipe 4. Expected bytes never come from a remote report."""

import base64
import struct


CASES = (
    ([2, 7, 3, 4, 5, 6], (2, 3, 4, 5, 6, 9)),
    ([-1.0002, 8, 9, -3, 2, 0.5], (-1, 9, -3, 2, 0.5, 10)),
    ([4, 0, 1, 2, 3, 4], None),
)
SENTINEL = b"\xa5" * 608


def check_layout(reflection):
    """Compare Slang reflection with the independent driver and oracle contract."""
    try:
        entry, = reflection["entryPoints"]
        params = reflection["parameters"]
        tile = params[0]["type"]["resultType"]

        def layout(fields):
            return [(f["name"], f["binding"]["offset"], f["binding"]["size"]) for f in fields]

        if (entry["name"] == "main" and entry["stage"] == "compute" and entry["threadGroupSize"] == [2, 1, 1]
                and layout(params) == [("tiles", 0, 16), ("settings", 16, 8), ("material", 24, 8)]
                and layout(tile["fields"]) == [("scale", 0, 4), ("tint", 16, 16), ("weight", 32, 4)]
                and tile["sizes"] == [{"kind": "uniform", "value": 48, "alignment": 16}]):
            return
    except (KeyError, IndexError, TypeError, ValueError):
        pass
    raise ValueError("guarded CUDA layout or launch mismatch")


def verify(observation, digest):
    if not isinstance(observation, dict) or observation.get("ptx") != digest:
        raise ValueError("wrong loaded PTX")
    capability = observation.get("capability")
    if (not isinstance(observation.get("device"), str) or not observation["device"].strip()
            or type(observation.get("driver")) is not int or observation["driver"] <= 0
            or not isinstance(capability, list) or len(capability) != 2
            or not all(type(x) is int and x >= 0 for x in capability) or not capability[0]
            or observation.get("launch") != [1, 1, 1, 2, 1, 1]
            or not all(type(x) is int for x in observation["launch"])):
        raise ValueError("invalid device or launch")
    cases = observation.get("cases")
    if not isinstance(cases, list) or len(cases) != len(CASES):
        raise ValueError("incomplete CUDA cases")
    padding = []
    for case, (inputs, expected) in zip(cases, CASES):
        if (not isinstance(case, dict) or case.get("inputs") != inputs
                or not all(type(x) in (int, float) for x in case["inputs"])
                or not isinstance(case.get("bytes"), str) or len(case["bytes"]) != 812):
            raise ValueError("wrong CUDA inputs or length")
        raw = base64.b64decode(case["bytes"], validate=True)
        if len(raw) != 608 or raw[:256] != SENTINEL[:256] or raw[352:] != SENTINEL[352:]:
            raise ValueError("invalid CUDA guards")
        if expected is None:
            if raw != SENTINEL:
                raise ValueError("CUDA no-write control modified")
            continue
        for index in range(2):
            start = 256 + index * 48
            for offset, value in zip((0, 16, 20, 24, 28, 32), expected):
                pos = start + offset
                if raw[pos:pos + 4] != struct.pack("<f", value + 16 * index):
                    raise ValueError(f"CUDA readback mismatch at record {index}, offset {offset}")
            padding.append((raw[start + 4:start + 16] + raw[start + 36:start + 48]).hex())
    return padding
