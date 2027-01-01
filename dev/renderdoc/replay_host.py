"""Launch local developer probes with the same private native profile as IDE workers."""

from pathlib import Path
import re
import sys


def canonical_trace(data):
    """Resource numbers are capture-local. Preserve all equality relationships."""
    ids = {}

    def ordinal(match):
        return b"\tResourceId::" + str(ids.setdefault(match[1], len(ids) + 1)).encode()

    return re.sub(rb"\tResourceId::([1-9][0-9]*)(?=/mip)", ordinal, data)


def replay_command(work, script, env):
    command = ["qrenderdoc", "--python", script]
    if sys.platform != "linux":
        return command
    launcher = Path(__file__).resolve().parents[2] / "src/main/resources/renderdoc/replay-linux.sh"
    profile = work / ".renderdoc"
    profile.mkdir(exist_ok=True)
    env.update(HOME=str(work), XDG_CACHE_HOME=str(work), XDG_CONFIG_HOME=str(work))
    return ["/bin/sh", launcher, profile, *command]
