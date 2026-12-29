"""Emit an atomic, project-local shader identity alongside Slang's normal build outputs."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time


def digest(data):
    return hashlib.sha256(data).hexdigest()


def compile_shader(compiler, source, output, manifest, stage, *options):
    source = Path(source).resolve()
    output = Path(output).resolve()
    manifest = Path(manifest)
    manifest.parent.mkdir(parents=True, exist_ok=True)
    depfile = Path(str(output) + ".d")
    started = time.time_ns()
    subprocess.run([compiler, source, *options, "-depfile", depfile, "-o", output], check=True)
    dependencies = depfile.read_text(encoding="utf-8").replace("\\\n", " ").split(": ", 1)[1]
    paths = {source}
    for token in re.findall(r"(?:\\.|[^\s\\])+", dependencies):
        paths.add(Path(re.sub(r"\\([ #:\\])", r"\1", token.replace("$$", "$"))).resolve())
    inputs = {}
    for path in sorted(paths):
        text = path.read_bytes().decode("utf-8-sig").replace("\r\n", "\n")
        if path.stat().st_mtime_ns > started:
            raise RuntimeError(f"Shader input changed during compilation: {path}")
        inputs[path.as_posix()] = digest(text.encode())
    entry = options[options.index("-entry") + 1]
    record = dict(version=1, binary=digest(output.read_bytes()), source=source.as_posix(),
                  inputs=inputs, entry=entry, stage=stage, options=options)
    pending = manifest.with_suffix(".tmp")
    pending.write_text(json.dumps(record, ensure_ascii=False), encoding="utf-8")
    pending.replace(manifest)


if __name__ == "__main__":
    compile_shader(*sys.argv[1:])
