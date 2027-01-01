"""Preflight local replay and verify the exported trace without touching the captures."""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from replay_host import canonical_trace, replay_command


root = Path(__file__).resolve().parent
helpers = root.parents[1] / "src/main/resources/renderdoc"
build = root.parents[1] / "build/renderdoc"
build.mkdir(parents=True, exist_ok=True)
for directory in (root, helpers):
    for source in directory.glob("*.py"):
        compile(source.read_bytes(), str(source), "exec")

missing = [tool for tool in ("qrenderdoc", "renderdoccmd") if not shutil.which(tool)]


def fixture(name, files=()):
    key = f"SLANG_RENDERDOC_{name}"
    value = os.getenv(key)
    path = Path(value or ".").resolve()
    for item in [path / f for f in files] or [path]:
        if not value or not item.is_file() or not os.access(item, os.R_OK):
            missing.append(key)
            break
    return path


basic = fixture("CAPTURE")
extended = fixture("EXTENDED")
trace = "frame.slang-gpu.tsv"
sources = fixture("FIXTURE", [trace, "resolve.frag.slang", "tonemap.frag.slang", "blend.frag.slang",
                              "fill.comp.slang", "fullscreen.vert.slang"])
for option in ("SLANG_RENDERDOC_VKCUBE", "SLANG_RENDERDOC_WINDOWS_FRAMES"):
    print(option, "configured" if os.getenv(option) else "skipped")
if missing:
    raise SystemExit("Missing or unreadable replay prerequisites: " + ", ".join(missing))

with tempfile.TemporaryDirectory(dir=build) as temp:
    work = Path(temp)
    (work / "qrenderdoc").mkdir()
    shutil.copyfile(helpers / "UI.config", work / "qrenderdoc/UI.config")
    for script in [*helpers.glob("*.py"), root / "check_bindings.py"]:
        shutil.copy(script, work)
    env = dict(os.environ, XDG_DATA_HOME=temp, APPDATA=temp, QT_QPA_PLATFORM="offscreen",
               PLAYGROUND_RDC=str(basic), PLAYGROUND_EXTENDED=str(extended),
               PLAYGROUND_WORK=temp, PLAYGROUND_SOURCES=str(sources))
    command = replay_command(work, root / "replay.py", env)
    subprocess.run(command, cwd=work, env=env, check=True, timeout=120)
    if (work / "failure.txt").exists():
        raise SystemExit((work / "failure.txt").read_text())
    if not (work / trace).exists():
        raise SystemExit("Embedded RenderDoc Python bindings or local replay unavailable")
    actual = (work / trace).read_bytes()
    exported = basic.with_name(trace)
    if exported.is_file() and exported.read_bytes() != actual:
        raise SystemExit("Exported trace belongs to a different capture")
    if canonical_trace(actual) != canonical_trace((root.parent / "playground/renderdoc" / trace).read_bytes()):
        raise SystemExit("Replay differs from the checked-in trace")
