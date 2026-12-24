"""Handle ownership shared by the packaged reader and the independent playground checks."""

from contextlib import contextmanager
from time import perf_counter_ns

import renderdoc as rd


timings = {}


def measured(phase, call, *args):
    start = perf_counter_ns()
    try:
        return call(*args)
    finally:
        timings[phase] = timings.get(phase, 0) + perf_counter_ns() - start


class Failure(Exception):
    def __init__(self, code, detail):
        super().__init__(detail)
        self.code = code


def color_location(locations, index):
    """Vulkan dynamic rendering can remap an attachment index or mark it unused."""
    location = locations[index] if index < len(locations) else index
    return -1 if location == 0xffffffff else location


def row(event, *cells):
    return dict(event=event, cells=[str(value)[:4096] for value in cells])


def require(condition):
    if not condition:
        raise Failure("UNSUPPORTED", "resource inspection")


@contextmanager
def capture_file(path=None):
    handle = rd.OpenCaptureFile()
    try:
        if path is not None:
            status = measured("file", handle.OpenFile, str(path), "", None)
            if status != rd.ResultCode.Succeeded:
                raise Failure("OPEN", str(status))
        yield handle
    finally:
        handle.Shutdown()


@contextmanager
def replay(handle, support=None):
    if support is None:
        support = handle.LocalReplaySupport()
    if support == rd.ReplaySupport.Unsupported:
        raise Failure("UNSUPPORTED", handle.DriverName())
    status, controller = measured("open", handle.OpenCapture, rd.ReplayOptions(), None)
    if status != rd.ResultCode.Succeeded:
        raise Failure("REPLAY", str(status))
    try:
        yield controller
    finally:
        controller.Shutdown()


def actions(controller):
    pending = list(reversed(controller.GetRootActions()))
    while pending:
        action = pending.pop()
        pending.extend(reversed(action.children))
        if not action.flags & rd.ActionFlags.MultiAction:
            yield action
