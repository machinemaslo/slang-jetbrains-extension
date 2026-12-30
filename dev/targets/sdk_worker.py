"""Linux developer experiment: compile trusted, standalone fill shader revisions in order.

python3 -B -m dev.targets.sdk_worker [original.slang edit.slang ...]

One caller, fixed compute/main and tiles schema. Process limits are not a filesystem
sandbox. No project imports, shader execution, IDE integration or result cache.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import select
import subprocess
import tempfile
import time

from .cpu import layout
from .sdk_probe import COMPILER, TARGETS, build_probe, cli_command, parse_sample, revisions


SOURCE_LIMIT = 256 * 1024
FILE_LIMIT = 4 * 1024 * 1024
REPLY_LIMIT = 4096
MAX_REQUESTS = 64
RSS_LIMIT_KIB = 512 * 1024
LIMITS = ("prlimit", "--as=1073741824", f"--fsize={FILE_LIMIT}", "--core=0", "--")


def digest(path):
    with path.open("rb") as stream:
        data = stream.read(FILE_LIMIT + 1)
    if not 0 < len(data) <= FILE_LIMIT:
        raise ValueError("invalid artifact size")
    return hashlib.sha256(data).hexdigest()


def reply(pipe, count, deadline):
    data = bytearray()
    while data.count(b"\n") < count:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([pipe], [], [], remaining)[0]:
            raise TimeoutError("SDK response deadline")
        chunk = os.read(pipe.fileno(), REPLY_LIMIT + 1 - len(data))
        if not chunk:
            raise EOFError("SDK worker exited")
        data.extend(chunk)
        if len(data) > REPLY_LIMIT:
            raise ValueError("oversized SDK response")
    if data.count(b"\n") != count or not data.endswith(b"\n"):
        raise ValueError("unexpected SDK response")
    return iter(data[:-1].decode("ascii").split("\n"))


def cli(compiler, source, order):
    """Retry the entire immutable revision, never mixing partial SDK and CLI output."""
    layouts, artifacts = {}, {}
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        snapshot = root / "fill.slang"
        snapshot.write_bytes(source)
        for key in order:
            name = TARGETS[key][0]
            path = root / f"out.{name}"
            report = root / f"{name}.json"
            with (root / "diagnostics").open("w+b") as log:
                result = subprocess.run([*LIMITS, *cli_command(compiler, snapshot.name, key, path, report)],
                                        cwd=root, timeout=10, stdin=subprocess.DEVNULL, stdout=log,
                                        stderr=subprocess.STDOUT)
                if result.returncode:
                    log.seek(0)
                    raise RuntimeError(f"slangc {result.returncode}: {log.read(4096).decode(errors='replace')}")
            layouts[name] = layout(report)
            artifacts[name] = digest(path)
    return {"backend": "cli", "layouts": layouts, "artifacts": artifacts}


class Worker:
    def __init__(self, compiler, exe):
        self.compiler = Path(compiler).absolute()
        self.exe = Path(exe).absolute()
        self.version = subprocess.check_output([self.compiler, "-version"], text=True,
                                               stderr=subprocess.STDOUT, timeout=10).strip()
        self.process = None
        self.directory = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def close(self):
        if self.process:
            self.process.kill()
            self.process.wait()
            self.process.stdin.close()
            self.process.stdout.close()
            self.process = None
        if self.directory:
            self.directory.cleanup()
            self.directory = None

    def _start(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.index = 0
        self.process = subprocess.Popen([*LIMITS, self.exe, "--worker"], cwd=self.root,
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.DEVNULL, bufsize=0)

    def _compile(self, source, order, deadline):
        if not self.process:
            self._start()
        (self.root / "fill.slang").write_bytes(source)
        self.process.stdin.write(order.encode("ascii") + b"\n")
        lines = reply(self.process.stdout, len(order) + 1 + (self.index == 0), deadline)
        if self.index == 0:
            kind, version, _ = next(lines).split()
            if kind != "global" or version != self.version:
                raise ValueError("SDK and CLI versions differ")
        layouts, sample = parse_sample(lines, order, self.index)
        artifacts = {}
        for name in layouts:
            path = self.root / f"{self.index}.{name}"
            artifacts[name] = digest(path)
            path.unlink()
        result = {"backend": "sdk", "pid": self.process.pid, "index": self.index,
                  "layouts": layouts, "artifacts": artifacts, **sample}
        self.index += 1
        if self.index >= MAX_REQUESTS or sample["residentKiB"] >= RSS_LIMIT_KIB:
            self.close()
        return result

    def request(self, source, order="sh", *, timeout=5):
        if order not in ("s", "h", "sh", "hs") or not 0 < timeout <= 10:
            raise ValueError("invalid target order or timeout")
        if not isinstance(source, bytes) or not 0 < len(source) <= SOURCE_LIMIT or b"\0" in source:
            raise ValueError("invalid snapshot")
        start = time.monotonic()
        try:
            result = self._compile(source, order, start + timeout)
        except (OSError, EOFError, ValueError, AssertionError, StopIteration) as error:
            self.close()
            result = cli(self.compiler, source, order)
            result["fallback"] = type(error).__name__
        result["wallMs"] = (time.monotonic() - start) * 1000
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path, default=Path(COMPILER))
    parser.add_argument("--order", choices=("s", "h", "sh", "hs"), default="sh")
    parser.add_argument("sources", type=Path, nargs="*")
    args = parser.parse_args()
    compiler = args.slangc.absolute()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        exe = root / "sdk-probe"
        build_probe(compiler, exe)
        with Worker(compiler, exe) as worker:
            for path in args.sources or revisions(root):
                with path.open("rb") as stream:
                    source = stream.read(SOURCE_LIMIT + 1)
                print(json.dumps({"source": path.name, "version": worker.version,
                                  **worker.request(source, args.order)}), flush=True)


if __name__ == "__main__":
    main()
