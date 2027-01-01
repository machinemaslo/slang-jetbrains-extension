"""Execute a plan serially. Gradle suites share a build tree and must not race."""

from contextlib import contextmanager
import os
from pathlib import Path
import platform
import signal
import subprocess
import sys
import time
import uuid

from .catalog import ROOT, SUITES, plan
from . import coverage
from .evidence import inspect, test_counts
from .providers import command
from .report import save


OUTPUT = ROOT / "build/verification"


@contextmanager
def checkout_lock(root):
    """Keep concurrent CLI invocations from replacing each other's Gradle results."""
    root.mkdir(parents=True, exist_ok=True)
    with (root / ".run.lock").open("a+b") as stream:
        try:
            if os.name == "nt":
                import msvcrt
                stream.seek(0)
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except (BlockingIOError, PermissionError) as error:
            raise ValueError("another verification run is using this checkout") from error
        yield


def execute(suite, log, tools, output):
    args, env = command(suite, tools, output)
    with log.open("wb") as stream:
        proc = subprocess.Popen(args, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                start_new_session=os.name == "posix")
        try:
            code = proc.wait(timeout=suite.timeout)
        except (subprocess.TimeoutExpired, KeyboardInterrupt) as error:
            if os.name == "posix":
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            else:
                subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], check=False)
            proc.wait()
            if isinstance(error, KeyboardInterrupt):
                raise
            return "inconclusive", f"timeout after {suite.timeout}s"
    if code < 0:
        return "inconclusive", f"terminated by signal {-code}"
    if code == 77:
        return "unavailable", "required capability unavailable; see log"
    return ("failed", f"exit {code}") if code else ("passed", "")


def run(names, tools, root=OUTPUT, suites=SUITES, *, provider="local"):
    with checkout_lock(root):
        return _run(names, tools, root, suites, provider)


def _run(names, tools, root, suites, provider):
    order = plan(names, suites)
    if not order:
        raise ValueError("empty verification plan")
    run_id = uuid.uuid4().hex
    logs = Path("diagnostics") / run_id
    (root / logs).mkdir(parents=True)
    results = {}
    report = {"schema": 1, "id": run_id, "platform": sys.platform, "provider": provider, "status": "incomplete",
              "environment": {"os": sys.platform, "machine": platform.machine(), "python": platform.python_version(),
                              "run": os.getenv("GITHUB_RUN_ID"), "repository": os.getenv("GITHUB_REPOSITORY"),
                              "revision": os.getenv("GITHUB_SHA"), "processors": os.cpu_count()},
              "tools": {k: tools.get(k) for k in sorted({k for n in order for k in suites[n].requires})},
              "plan": order, "results": results}
    save(report, root)
    for name in order:
        suite = suites[name]
        started = time.monotonic()
        missing = [key for key in suite.requires if not tools.get(key)]
        blocked = [key for key in suite.needs if results[key]["status"] != "passed"]
        row = {}
        if blocked:
            status, reason = "blocked", "dependency: " + ", ".join(blocked)
        elif missing:
            status, reason = "unavailable", "requires: " + ", ".join(missing)
        else:
            log = logs / (name + ".log")
            print(f"Running {name}: {root / log}", flush=True)
            row["log"] = log.as_posix()
            output = Path("evidence") / run_id / name
            try:
                status, reason = execute(suite, root / log, tools, root / output)
                if status == "passed":
                    row.update(inspect(suite, root / output, name=name))
                    if name in coverage.UNITTEST:
                        row.update(test_counts(root / log))
                    coverage.validate_row(name, sys.platform, row)
            except (OSError, ValueError) as error:
                status, reason = "inconclusive", str(error)
            except KeyboardInterrupt:
                status, reason = "cancelled", "interrupted"
            if (root / output).is_dir():
                row["output"] = output.as_posix()
        row.update(status=status, reason=reason, seconds=round(time.monotonic() - started, 3))
        results[name] = row
        if status != "passed":
            report.setdefault("firstProblem", name)
        print(name, status, reason, flush=True)
        save(report, root)
        if status == "cancelled":
            break
    statuses = {r["status"] for r in results.values()}
    report["status"] = next(s for s in ("cancelled", "failed", "inconclusive", "unavailable", "passed")
                            if s in statuses)
    save(report, root)
    return report
