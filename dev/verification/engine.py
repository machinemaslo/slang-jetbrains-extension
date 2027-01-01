"""Serial execution: Gradle suites share a build tree and must not race."""

import json
from html import escape
import os
import platform
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import uuid

from .registry import ROOT, SUITES, plan
from .toolchains import environment


OUTPUT = ROOT / "build/verification"


def test_counts(log):
    """Read only the final unittest summary, even for large diagnostic logs."""
    with log.open("rb") as stream:
        stream.seek(max(0, log.stat().st_size - 4096))
        tail = stream.read()
    match = re.search(rb"Ran (\d+) tests? in [\d.]+s\s+OK(?: \(([^)]*)\))?\s*\Z", tail)
    if not match:
        return {}
    skipped = re.search(rb"skipped=(\d+)", match[2] or b"")
    return {"tests": int(match[1]), "skipped": int(skipped[1]) if skipped else 0}


def execute(suite, log, tools, output, provider, session):
    args = [{"{slangc}": tools.get("slangc"), "{output}": str(output)}.get(arg, arg) for arg in suite.command]
    env = environment(tools) if "slangc" in suite.requires or "vcpkg" in suite.requires else os.environ.copy()
    if "renderDocTest" in args:
        env = environment(tools)
        env.update(SLANG_RENDERDOC_CAPTURE=str(ROOT / "build/renderdoc/frame.rdc"),
                   SLANG_RENDERDOC_EXTENDED=str(ROOT / "build/renderdoc/extended.rdc"),
                   SLANG_RENDERDOC_FIXTURE=str(ROOT / "dev/playground/renderdoc"))
    if provider == "colab":
        args.extend(["--colab", tools["colab"]])
        if session:
            args.extend(["--session", session])
    if args[0] == "python":
        args[0] = sys.executable
        if "webgpu" in suite.requires and tools["webgpu"] != sys.prefix:
            args[0] = str(Path(tools["webgpu"]) / "bin/python")
    else:
        args[0] = str(ROOT / args[0])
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
    if code == 0 and "{output}" in suite.command:
        for filename in suite.outputs:
            if not (output / filename).is_file():
                return "inconclusive", f"missing {filename}"
    return ("failed", f"exit {code}") if code else ("passed", "")


def summary(report, hosted=False):
    provider = report.get("provider", "local")
    lines = [f"# Verification: {report['status']} ({provider}, {report['platform']})", ""]
    if hosted:
        lines.extend(["Download the verification artifact from this run for logs and evidence.", ""])
    problem = report.get("firstProblem")
    if problem:
        lines.extend([f"First problem: **{problem}** ({report['results'][problem]['status']})", ""])
    if report.get("environment", {}).get("revision"):
        lines.extend([f"Revision: `{report['environment']['revision']}`", ""])
    for name, row in report["results"].items():
        reason = row["reason"].replace("\n", " ")
        lines.append(f"- **{name}**: {row['status']} ({row['seconds']:.2f}s) {reason}")
        if "tests" in row:
            lines.append(f"  {row['tests']} tests, {row['skipped']} skipped.")
        option = " --provider colab" if provider == "colab" else ""
        link = "" if hosted or "log" not in row else f"[Log]({row['log']}) · "
        lines.append(f"  {link}`python -m dev.verification run {name}{option}`")
        if "output" in row and not hosted:
            lines.append(f"  [Evidence]({row['output']}/)")
        if name in ("runtime.cuda", "runtime.nvcc") and row["status"] == "passed":
            lines.append("  Verified guarded CUDA readback for two records, changed inputs and no-write control.")
    for name in report.get("plan", []):
        if name not in report["results"]:
            lines.append(f"- **{name}**: not run")
    return "\n".join(lines) + "\n"


def save(report, root):
    coverage = {name: report["results"].get(name, {}).get("status", "not run") for name in report["plan"]}
    rows = []
    for name, status in coverage.items():
        row = report["results"].get(name, {})
        link = f'<a href="{escape(row["log"])}">Log</a>' if "log" in row else ""
        rows.append(f'<tr><td>{escape(name)}</td><td>{escape(status)}</td>'
                    f'<td>{escape(row.get("reason", ""))}</td><td>{link}</td></tr>')
    html = ('<!doctype html><meta charset="utf-8"><title>Slang verification</title>'
            '<style>body{font:16px system-ui;margin:2rem}td,th{padding:.5rem;text-align:left}</style>'
            f'<h1>Verification: {escape(report["status"])}</h1><table>'
            '<tr><th>Suite</th><th>Result</th><th>Reason</th><th>Diagnostics</th></tr>'
            + "".join(rows) + '</table><a href="results.json">Run details</a>'
            + '<pre>' + escape(summary(report)) + '</pre>')
    for name, text in (("results.json", json.dumps(report, indent=2) + "\n"), ("summary.md", summary(report)),
                       ("coverage.json", json.dumps(coverage, indent=2)), ("report.html", html),
                       ("environment.json", json.dumps(report["environment"], indent=2))):
        temp = root / (report["id"] + ".tmp")
        temp.write_text(text, encoding="utf-8")
        temp.replace(root / name)


def run(names, tools, root=OUTPUT, suites=SUITES, *, provider="local", session=None):
    order = plan(names, suites)
    if not order:
        raise ValueError("empty verification plan")
    run_id = uuid.uuid4().hex
    logs = Path("diagnostics") / run_id
    (root / logs).mkdir(parents=True)
    results = {}
    report = {"schema": 1, "id": run_id, "platform": sys.platform, "provider": provider, "status": "incomplete",
              "environment": {"os": sys.platform, "machine": platform.machine(), "python": platform.python_version(),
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
            try:
                output = Path("evidence") / run_id / name
                status, reason = execute(suite, root / log, tools, root / output, provider, session)
                if (root / output).is_dir():
                    row["output"] = output.as_posix()
                if status == "passed" and suite.command[0] == "python":
                    row.update(test_counts(root / log))
                    if row.get("tests") == 0 or ("tests" in row and row["skipped"] == row["tests"]):
                        status, reason = "unavailable", "no tests executed"
            except OSError as error:
                status, reason = "inconclusive", str(error)
            except KeyboardInterrupt:
                status, reason = "cancelled", "interrupted"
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
