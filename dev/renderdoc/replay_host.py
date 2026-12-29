"""Launch local developer probes with the same private native profile as IDE workers."""

from pathlib import Path
import sys


def replay_command(work, script, env):
    command = ["qrenderdoc", "--python", script]
    if sys.platform != "linux":
        return command
    launcher = Path(__file__).resolve().parents[2] / "src/main/resources/renderdoc/replay-linux.sh"
    profile = work / ".renderdoc"
    profile.mkdir(exist_ok=True)
    env.update(HOME=str(work), XDG_CACHE_HOME=str(work), XDG_CONFIG_HOME=str(work))
    return ["/bin/sh", launcher, profile, *command]
