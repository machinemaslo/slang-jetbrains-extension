"""Event-local numerical inspection. No native handles escape a request."""

import renderdoc as rd
from rd_replay import Failure, actions, measured, require, row


def counters(c, q, result):
    require(hasattr(c, "EnumerateCounters") and hasattr(c, "FetchCounters"))
    props = c.GetAPIProperties()
    result["device"] = f"{props.localRenderer.name} · {props.vendor.name}"
    available = c.EnumerateCounters()
    if q["kind"] == "COUNTERS":
        result["rows"] = [row(int(i), c.DescribeCounter(i).name, c.DescribeCounter(i).unit.name) for i in available]
        return

    # Pipeline and texture inspection never need the statistics module.
    import math
    import statistics

    counter = next((rd.GPUCounter(int(i)) for i in available if int(i) == q["counter"]), None)
    require(counter is not None)
    desc = c.DescribeCounter(counter)
    field = {("Float", 8): "d", ("Float", 4): "f", ("UInt", 8): "u64",
             ("UInt", 4): "u32"}.get((desc.resultType.name, desc.resultByteWidth))
    require(field)
    samples = {}
    for _ in range(3):
        for sample in measured("readback", c.FetchCounters, [counter]):
            value = getattr(sample.value, field)
            if sample.counter == counter and math.isfinite(value) and value >= 0:
                samples.setdefault(sample.eventId, []).append(value)
    for event, values_ in sorted(samples.items()):
        result["rows"].append(row(event, desc.name, desc.unit.name, len(values_),
                                  statistics.median(values_), min(values_), max(values_)))


def execute(request, work, c):
    q = request["query"]
    result = dict(version=1, rows=[])
    if q["kind"] in ("COUNTERS", "MEASURE"):
        first = next((a for a in actions(c) if a.flags & (rd.ActionFlags.Drawcall | rd.ActionFlags.Dispatch)), None)
        measured("seek", c.SetFrameEvent, first.eventId if first else 0, True)
        counters(c, q, result)
        return result
    timeline = sorted(actions(c), key=lambda a: a.eventId)
    events = sorted({e.eventId for a in timeline for e in a.events} | {a.eventId for a in timeline})
    previous = dict(zip(events, [0] + events))
    if q["kind"] in ("TEXELS", "PICK", "HISTORY"):
        from texture_detail import texture_detail
        texture_detail(c, timeline, previous, q, work, result)
        return result
    event = q["event"]
    require(event in previous)
    paired = q["kind"] == "BUFFER" and q["compare"]
    measured("seek", c.SetFrameEvent, previous[event] if q["before"] or paired else event, True)
    if q["kind"] == "PIPELINE":
        from pipeline_state import pipeline
        action = next((a for a in timeline if a.eventId == event), None)
        require(action)
        result["version"] = 2
        result["properties"] = pipeline(c, action, result)
    elif q["kind"] == "BUFFER":
        b = next((b for b in c.GetBuffers() if str(b.resourceId) == q["resource"]), None)
        require(b and 0 < q["count"] <= 65536 and 0 <= q["offset"] <= b.length - q["count"])
        resource = b.resourceId
        if paired:
            require(not q["before"])
            (work / "prior.bin").write_bytes(measured("readback", c.GetBufferData, resource, q["offset"], q["count"]))
            measured("seek", c.SetFrameEvent, event, True)
        (work / "page.bin").write_bytes(measured("readback", c.GetBufferData, resource, q["offset"], q["count"]))
    else:
        raise Failure("PROTOCOL", "query")
    return result
