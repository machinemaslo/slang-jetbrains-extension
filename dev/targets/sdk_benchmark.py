"""Linux: compare CLI, fresh SDK workers and a worker retaining its global session."""

import argparse
import json
from pathlib import Path
from statistics import median
import subprocess
import sys
import tempfile
from time import perf_counter_ns

from . import sdk_worker as sdk
from .sdk_probe import require


LOCK = Path(__file__).parents[1] / "verification" / "slang.lock.json"


def cli_request(compiler, source, order):
    # Capture both pipes so communicate() waits for EOF without timed wait() polling.
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        snapshot = root / "fill.slang"
        snapshot.write_bytes(source)
        layouts, artifacts = {}, {}
        for key in order:
            name = sdk.TARGETS[key][0]
            output = root / f"out.{name}"
            report = root / f"{name}.json"
            command = sdk.cli_command(compiler, snapshot.name, key, output, report)
            subprocess.run([*sdk.LIMITS, *command], cwd=root, stdin=subprocess.DEVNULL,
                           capture_output=True, check=True, timeout=10)
            layouts[name] = sdk.layout(report)
            artifacts[name] = sdk.digest(output)
        return {"layouts": layouts, "artifacts": artifacts}


def measure(compiler, exe, sources, order, rounds):
    samples = []
    with sdk.Worker(compiler, exe) as fresh, sdk.Worker(compiler, exe) as reused:
        version = json.loads(LOCK.read_text())["version"]
        require(fresh.version == reused.version == version, f"expected Slang {version}")

        # Start with the last revision, so even the first timed request changes the source.
        initial = reused.request(sources[-1][1], order)
        require(initial["backend"] == "sdk", f"warm-up failed: {initial}")
        operations = {
            "cli": lambda source: cli_request(compiler, source, order),
            "fresh": lambda source: fresh.request(source, order),
            "reused": lambda source: reused.request(source, order),
        }
        modes = list(operations)
        for cycle in range(rounds):
            for revision, (name, source) in enumerate(sources):
                rotation = (cycle + revision) % len(modes)
                results = {}
                times = {}
                for mode in modes[rotation:] + modes[:rotation]:
                    start = perf_counter_ns()
                    results[mode] = operations[mode](source)
                    times[mode] = (perf_counter_ns() - start) / 1e6
                    if mode == "fresh":
                        fresh.close()

                for mode, index in (("fresh", 0), ("reused", len(samples) + 1)):
                    result = results[mode]
                    require(result["backend"] == "sdk" and result["index"] == index,
                            f"unexpected {mode} worker response: {result}")
                    for field in ("layouts", "artifacts"):
                        require(result[field] == results["cli"][field], f"{mode}/{name}: {field} mismatch")
                require(results["reused"]["pid"] == initial["pid"], "worker restarted")
                samples.append({"revision": name, "wallMs": times,
                                "residentKiB": results["reused"]["residentKiB"]})

    medians = {mode: median(row["wallMs"][mode] for row in samples) for mode in modes}
    return {"version": version, "targets": [sdk.TARGETS[key][0] for key in order],
            "medianMs": medians, "samples": samples}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path, default=Path(sdk.COMPILER))
    parser.add_argument("--rounds", type=int, default=3)
    args = parser.parse_args()
    if sys.platform != "linux":
        parser.error("requires Linux")
    if not 1 <= args.rounds <= (sdk.MAX_REQUESTS - 2) // 3:
        parser.error("use 1 to 20 rounds to avoid worker recycling")

    compiler = args.slangc.absolute()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        exe = root / "probe"
        sdk.build_probe(compiler, exe)
        sources = [(path.stem, path.read_bytes()) for path in sdk.revisions(root)]
        reports = [measure(compiler, exe, sources, order, args.rounds) for order in ("s", "sh")]
        print(json.dumps(reports, indent=2))


if __name__ == "__main__":
    main()
