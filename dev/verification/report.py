"""Present the same verification results in local and hosted reports."""

import json
from html import escape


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
