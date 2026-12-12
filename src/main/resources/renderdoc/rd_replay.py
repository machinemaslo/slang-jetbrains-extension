"""Handle ownership shared by the packaged reader and the independent playground checks."""

from contextlib import contextmanager

import renderdoc as rd


class Failure(Exception):
    def __init__(self, code, detail):
        super().__init__(detail)
        self.code = code


@contextmanager
def capture_file(path=None):
    handle = rd.OpenCaptureFile()
    try:
        if path is not None:
            status = handle.OpenFile(str(path), "", None)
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
    status, controller = handle.OpenCapture(rd.ReplayOptions(), None)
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
