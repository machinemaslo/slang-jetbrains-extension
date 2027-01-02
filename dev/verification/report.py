"""Present the same verification results in local and hosted reports."""

import json
from html import escape

from .safety_controls import decisions
from .coverage import WORKLOADS


def safety_summary(report):
    controls = dict(decisions(report["controls"]))
    checks = list(next(iter(controls.values())))
    products = {row["target"] for row in report["artifacts"]}
    times = sorted(row["analysisNs"] for row in report["artifacts"] if row["target"] == "spirv")
    p95 = times[(95 * len(times) - 1) // 100]
    yield ""
    yield "## Safety controls"
    yield ""
    yield (f"{len(report['artifacts'])} generated outputs across {len(products)} targets. "
           f"SPIR-V workgroup store analysis P95: {p95 / 1e6:.3f} ms ({len(times)} cases).")
    yield ""
    yield ("Compiler codes describe the changed input. Unsupported means the control itself was rejected. "
           "Unresolved means the frontend accepted both inputs. The separate SPIR-V workgroup fixture "
           "establishes reachable indices for one guarded store. No runtime safety guarantee follows.")
    yield ""
    yield "| Target | Generated here | " + " | ".join(checks) + " |"
    yield "|" + "---|" * (len(checks) + 2)
    for target, results in controls.items():
        generated = "yes" if target in products else "—"
        yield f"| `{target}` | {generated} | " + " | ".join(results[key] for key in checks) + " |"


def benchmark_summary(timings):
    yield ""
    yield "## Validation latency"
    yield ""
    yield f"P95 milliseconds, {timings['tiny.edit.total'][0]} measured rounds per workload, one warmup."
    yield ""
    yield "| Workload | Edit to publication | Cache hit to publication | Error EDT work | Cancellation join |"
    yield "|---|---:|---:|---:|---:|"
    for workload in WORKLOADS:
        metrics = ("edit.total", "hit.total", "error.edt", "cancel.join")
        values = [timings[f"{workload}.{metric}"][2] / 1e6 for metric in metrics]
        yield f"| {workload} | " + " | ".join(f"{v:.3f}" for v in values) + " |"
    yield ""
    for target in ("spirv", "wgsl"):
        edit = timings[f"compute.{target}.edit.total"][2]
        hit = timings[f"compute.{target}.hit.total"][2]
        yield (f"- {target.upper()} compute validation excluding publication: "
               f"edit {edit / 1e6:.3f} ms; cache hit {hit / 1e6:.3f} ms.")
    for mode in ("SAVE", "TYPING"):
        total = timings[f"{mode}.repair.total"][2]
        hover = timings[f"{mode}.cachedLayoutHover"][2]
        yield (f"- {mode}: repair including debounce {total / 1e6:.3f} ms; "
               f"cached layout hover {hover / 1e6:.3f} ms.")


def summary(report, hosted=False):
    provider = report.get("provider", "local")
    lines = [f"# Verification: {report['status']} ({provider}, {report['platform']})", ""]
    if hosted:
        lines.extend(["Download this check's report from the run artifacts.", ""])
    if provider == "local":
        lines.extend(["Local results only. Merge verification requires the Linux, Windows and macOS jobs and replay.", ""])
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
        if row.get("excluded"):
            lines.append(f"  {len(row['excluded'])} excluded cases require other platform or suite evidence.")
        for platform, targets in row.get("targets", {}).items():
            builds = ", ".join(name for name, checks in targets.items() if "artifact" in checks)
            lines.append(f"  {platform}: {len(targets)} frontend contracts; generated and checked: {builds}.")
        link = "" if hosted or "log" not in row else f"[Log]({row['log']}) · "
        lines.append(f"  {link}`python -m dev.verification run {name}`")
        if "output" in row and not hosted:
            lines.append(f"  [Evidence]({row['output']}/)")
    for name in report.get("plan", []):
        if name not in report["results"]:
            lines.append(f"- **{name}**: not run")
    safety = report["results"].get("safety", {})
    if safety.get("status") == "passed":
        lines.extend(safety_summary(safety["safety"]))
    benchmark = report["results"].get("validation-benchmark", {})
    if benchmark.get("status") == "passed":
        lines.extend(benchmark_summary(benchmark["timings"]))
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


def candidate(verdict, revision, rows):
    lines = [f"# Candidate: {verdict}", "", f"Revision: `{revision}`", "",
             "| Check | Platform | Required suites | Result |", "|---|---|---|---|"]
    for key, row in rows.items():
        suites = ", ".join(row["suites"]) or "Actions"
        reason = "; ".join(row["problems"]) or "passed"
        lines.append(f"| {key} | {row['platform']} | {suites} | {reason} |")
    for key, row in rows.items():
        if row["problems"] and row["suites"]:
            lines.append(f"\nReproduce on {row['platform']}: `python -m dev.verification run --check {key}`")
    return "\n".join(lines) + "\n"
