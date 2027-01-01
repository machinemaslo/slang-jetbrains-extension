"""Build, capture and replay the Linux Vulkan playground without changing user settings."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from replay_host import canonical_trace, replay_command


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--extended", action="store_true")
mode = parser.add_mutually_exclusive_group()
mode.add_argument("--validate", action="store_true", help="Compare the trace to the checked-in fixture (default)")
mode.add_argument("--regenerate", action="store_true", help="Replace the checked-in trace")
args = parser.parse_args()
root = Path(__file__).resolve().parent
helpers = root.parents[1] / "src/main/resources/renderdoc"
build = Path(os.getenv("SLANG_CAPTURE_OUTPUT", root.parents[1] / "build/renderdoc"))
build.mkdir(parents=True, exist_ok=True)
headers = root.parents[1] / "build/renderdoc/sdk/usr/include"
options = [f"-DVulkan_INCLUDE_DIR={headers}"] if (headers / "vulkan/vulkan.hpp").exists() else []
if os.getenv("SLANGC"):
    options.append(f"-DSLANGC={Path(os.environ['SLANGC']).absolute()}")
subprocess.run(["cmake", "-S", root, "-B", build, "-G", "Ninja", *options], check=True)
subprocess.run(["cmake", "--build", build], check=True)

settings = {
    "rdocCaptureSettings": 1,
    "settings": {
        "executable": str(build / "playground"),
        "workingDir": str(build),
        "autoStart": False,
        "inject": False,
        "options": {"apiValidation": True, "allowVSync": True, "allowFullscreen": True},
    },
}
(build / "playground.cap").write_text(json.dumps(settings, indent=2) + "\n")

def capture(work, name, *args):
    subprocess.run([
        "renderdoccmd", "capture", "-w", "-c", work / name,
        "--opt-api-validation", "--opt-api-validation-unmute", "./playground", *args,
    ], cwd=build, check=True, timeout=60)
    captures = list(work.glob(name + "*.rdc"))
    if len(captures) != 1:
        raise SystemExit(f"Expected one {name} capture, got {len(captures)}; check the Vulkan driver")
    return captures[0]


# A fresh directory prevents accidentally replaying a previous run if capture fails.
with tempfile.TemporaryDirectory(dir=build) as temp:
    work = Path(temp)
    basic = capture(work, "frame")

    # Arch packages the Python API inside qrenderdoc, not as a standalone module.
    config = work / "qrenderdoc/UI.config"
    config.parent.mkdir()
    shutil.copyfile(helpers / "UI.config", config)
    for helper in helpers.glob("*.py"):
        shutil.copyfile(helper, work / helper.name)
    shutil.copyfile(root / "check_bindings.py", work / "check_bindings.py")
    env = dict(os.environ, XDG_DATA_HOME=temp, QT_QPA_PLATFORM="offscreen", PLAYGROUND_RDC=str(basic),
               PLAYGROUND_SOURCES=str(root.parent / "playground/renderdoc"))
    env.pop("PLAYGROUND_EXTENDED", None)
    if args.extended:
        extended = capture(work, "extended", "--extended")
        env["PLAYGROUND_EXTENDED"] = str(extended)
    with (build / "replay.log").open("w") as log:
        subprocess.run(replay_command(work, root / "replay.py", env), cwd=build, env=env,
                       stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)
    if (work / "failure.txt").exists():
        raise SystemExit((work / "failure.txt").read_text())
    trace = work / "frame.slang-gpu.tsv"
    if not trace.exists():
        raise SystemExit("RenderDoc did not export a trace. Check the qrenderdoc replay log.")
    print(trace.read_text())
    basic.replace(build / "frame.rdc")
    expected = root.parent / "playground/renderdoc" / trace.name
    exported = trace.replace(build / trace.name)
    if args.regenerate:
        shutil.copyfile(exported, expected)
    elif canonical_trace(exported.read_bytes()) != canonical_trace(expected.read_bytes()):
        raise SystemExit(f"Export differs from {expected}; inspect {exported}")
    print(f"Open in RenderDoc: {build / 'frame.rdc'}")

    if args.extended:
        env["SLANG_RENDERDOC_WORK"] = str(work)
        request = dict(protocol=1, operation="inspect", path=str(extended), standalone=False)
        (work / "request.json").write_text(json.dumps(request))
        with (build / "extended.log").open("w") as log:
            subprocess.run(replay_command(work, work / "worker.py", env), cwd=work, env=env,
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
        reply = json.loads((work / "reply.json").read_text())
        if "error" in reply:
            raise RuntimeError(reply)
        data = reply["data"]
        frame = data["analysis"]
        blocks = {b["source"]: b for event in frame["events"] for b in event.get("push", [])}
        material = blocks.get("InlineUniform", {})
        if ("PushConstants" not in blocks or material.get("slot") != 3 or material.get("space") != 2 or
                material["fields"][0] != {"name": "color", "offset": 0}):
            raise RuntimeError(f"Unexpected inline layout: {blocks}")
        accesses = [a for e in frame["events"] for a in e["accesses"]]
        writes = {a["resource"] for a in accesses if a["evidence"] == "CS_RWResource"}
        # Vulkan storage buffers are listed as RW even for a StructuredBuffer shader input.
        reads = {a["resource"] for a in accesses if a["evidence"] in ("PS_Resource", "PS_RWResource")}
        aliases = {a["view"] for a in accesses if a["mode"] == "READ" and
                   a["region"]["mip"] == 1 and a["region"]["layer"] == 1}
        if data["draws"] != 5 or data["dispatches"] != 1 or len(writes & reads) != 1 or len(aliases) != 2:
            raise RuntimeError(f"Unexpected extended frame: {writes}, {reads}, {aliases}")
        storage = [a["mode"] for a in accesses if a["resource"] in writes & reads and
                   a["evidence"].endswith(("_Resource", "_RWResource"))]
        if storage != ["WRITE", "READ", "READ", "READ"]:
            raise RuntimeError(f"Unexpected storage access directions: {storage}")
        layouts = [b for shader in frame["shaders"].values() for b in shader["bindings"] if "offsets" in b]
        if not any(b["offsets"].get("weight") == 32 and b["stride"] == 48 and
                   [(f["scalar"], f["columns"]) for f in b.get("fields", [])] ==
                   [("Float", 1), ("Float", 4), ("Float", 1)] for b in layouts):
            raise RuntimeError(f"Unexpected reflected layouts: {layouts}")
        clear_targets = {r["id"] for r in frame["resources"] if r.get("format") in ("D32", "R32G32B32A32_FLOAT")}
        clears = [a["resource"] for a in accesses if a["evidence"] == "Clear"]
        if len(clear_targets) != 2 or any(clears.count(t) != 2 for t in clear_targets):
            raise RuntimeError("Missing full or partial HDR/depth clears")
        if not any(a["mode"] == "DESTINATION" for a in accesses):
            raise RuntimeError("Missing copy destination")
        extended.replace(build / "extended.rdc")
        print("Verified typed compute → graphics, copy, two views of mip 1/layer 1 and HDR/depth clears")
