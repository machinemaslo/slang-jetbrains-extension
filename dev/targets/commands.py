"""Trusted collection commands. Offline replay never imports this module."""

import subprocess


PROFILES = {"dxil": "sm_6_0", "dxbc": "sm_5_0"}


def invoke(directory, key, *args):
    command = list(map(str, args))
    log = directory / f"{key}.log"
    result = {"command": command, "log": log.name, "status": "failed"}
    with log.open("xb") as stream:
        try:
            proc = subprocess.run(command, cwd=directory, timeout=90, stdout=stream, stderr=subprocess.STDOUT)
            result["exitCode"] = proc.returncode
            if proc.returncode == 0:
                result["status"] = "passed"
            elif proc.returncode == 0xC0000135:
                result.update(status="missing", reason="required DLL unavailable")
        except FileNotFoundError as error:
            result.update(status="missing", reason=str(error))
        except (OSError, subprocess.TimeoutExpired) as error:
            result["reason"] = str(error)
    return result, log.read_text(encoding="utf-8", errors="replace").strip()
