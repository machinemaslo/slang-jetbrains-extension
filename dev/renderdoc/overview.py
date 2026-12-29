"""Render a trusted RenderDoc capture using the plugin's worker, qrenderdoc and Pillow."""

import argparse
from collections import defaultdict
from functools import lru_cache
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile

from PIL import Image, ImageDraw, ImageFont, ImageOps


ROOT = Path(__file__).resolve().parents[2]
WRITE = {"WRITE", "DESTINATION"}
READ = {"READ", "SOURCE"}
BG, PANEL, RULE = "#11151d", "#1a202b", "#303947"
TEXT, MUTED = "#f1f4fa", "#a6b4c7"
BLUE, MINT, GOLD, PURPLE = "#91bcff", "#62e0bf", "#ffcb87", "#c6abff"


def request(work, capture, operation, **fields):
    payload = dict(protocol=1, standalone=False, path=str(capture), operation=operation, **fields)
    (work / "request.json").write_text(json.dumps(payload))
    reply = work / "reply.json"
    reply.unlink(missing_ok=True)
    env = dict(os.environ, SLANG_RENDERDOC_WORK=str(work), SLANG_RENDERDOC_SESSION="0",
               QT_QPA_PLATFORM="offscreen", HOME=str(work), XDG_DATA_HOME=str(work),
               XDG_CONFIG_HOME=str(work), XDG_CACHE_HOME=str(work))
    subprocess.run(["qrenderdoc", "--python", work / "worker.py"], env=env, cwd=work,
                   stdout=subprocess.DEVNULL, timeout=120, check=True)
    result = json.loads(reply.read_text())
    if "error" in result:
        raise RuntimeError(result["detail"])
    return result["data"]


def source_matches(folder, shaders):
    local = defaultdict(list)
    for path in sorted(folder.rglob("*.slang")):
        content = path.read_text(encoding="utf-8-sig")
        local[hashlib.sha256(content.encode()).hexdigest()].append(str(path.relative_to(folder)))
    for shader in shaders.values():
        for source in shader["sources"]:
            source.pop("text", None)
            source["matches"] = local.get(source["digest"], [])


def primary(shader):
    index = shader["sourceIndex"]
    if 0 <= index < len(shader["sources"]):
        return shader["sources"][index]
    return None


def filename(source):
    return source["path"].replace("\\", "/").split("/")[-1]


def access_name(access, shaders):
    shader = shaders.get(access.get("shader"))
    if not shader:
        return ""
    if access["evidence"] == "ColorTarget":
        for output in shader["outputs"]:
            if output["system"] == "ColorOutput" and output["slot"] == access["slot"]:
                return output["name"].rpartition(".")[2] if "." in output["name"] else ""
    for binding in shader["bindings"]:
        if (binding["space"], binding["slot"]) == (access.get("space"), access.get("slot")):
            return binding["name"]
    return ""


def collect(analysis):
    shaders = analysis["shaders"]
    resources = {r["id"]: r for r in analysis["resources"]}
    rows = defaultdict(list)
    events, clears, items = [], [], []
    for event in analysis["events"]:
        for access in event["accesses"]:
            clear = access["evidence"] == "Clear"
            if not clear and access["mode"] not in READ | WRITE:
                continue
            resource = resources[access["resource"]]
            region = access.get("region", {})
            mip, layer = region.get("mip", 0), region.get("layer", 0)
            if clear:
                clears.append((event, access))
            else:
                if not events or event is not events[-1]:
                    events.append(event)
                if resource["kind"] == "Texture":
                    key = (resource["id"], mip, layer, region.get("mips", 1), region.get("layers", 1))
                else:
                    key = (resource["id"], 0, 0, region.get("offset", 0), region.get("size", resource["size"]))
                rows[key].append((len(events) - 1, access, access_name(access, shaders)))
            if resource["kind"] == "Texture" and (clear or access["mode"] in WRITE):
                items.append(dict(event=event["id"], resource=resource["id"], mip=mip, layer=layer,
                                  component=access.get("component", ""), sample=0, large=False,
                                  stencil=False, before=False))
    return events, rows, clears, items


def thumbnails(work, capture, items):
    images = {}
    for start in range(0, len(items), 12):
        batch = items[start:start + 12]
        result = request(work, capture, "images", images=1, items=batch)
        for i, status in enumerate(result["statuses"]):
            item = batch[i]
            item["status"] = status
            if status == "ok":
                raw = (work / f"{i}.rgb").read_bytes()
                width, height, _ = struct.unpack(">III", raw[:12])
                key = item["event"], item["resource"], item["mip"], item["layer"]
                images[key] = Image.frombytes("RGB", (width, height), raw[12:])
    return images


@lru_cache
def font(size, bold):
    for name in ("NotoSans", "DejaVuSans"):
        try:
            return ImageFont.truetype(name + ("-Bold.ttf" if bold else "-Regular.ttf"), size)
        except OSError:
            continue
    return ImageFont.load_default(size=size)


def render(capture, data, events, rows, clears, images):
    analysis = data["analysis"]
    shaders = analysis["shaders"]
    resources = {r["id"]: r for r in analysis["resources"]}
    left = 226
    step = max(176, 732 // max(1, len(events)))
    width = max(990, left + len(events) * step + 32)
    bottom = 356 + 57 * len(rows)
    canvas = Image.new("RGB", (width, bottom + 134), BG)
    draw = ImageDraw.Draw(canvas)

    def label(x, y, value, size=14, color=TEXT, bold=False, center=False, limit=None):
        face = font(size, bold)
        if limit and face.getlength(value) > limit:
            while value and face.getlength(value + "…") > limit:
                value = value[:-1]
            value += "…"
        draw.text((x, y), value, font=face, fill=color, anchor="mm" if center else "lm")

    def preview(event, access, x, y, size):
        region = access.get("region", {})
        key = event["id"], access["resource"], region.get("mip", 0), region.get("layer", 0)
        image = images.get(key)
        if image is None:
            label(x, y, "N/A", 12, MUTED, center=True)
            return
        thumb = ImageOps.contain(image, (size, size))
        canvas.paste(thumb, (x - thumb.width // 2, y - thumb.height // 2))

    def column(i):
        return left + i * step + step // 2

    label(32, 36, data.get("application") or capture.stem, 26, bold=True, limit=width - 530)
    dispatches = "dispatch" if data["dispatches"] == 1 else "dispatches"
    label(32, 71, f"{capture.name}   /   {data['api']}   /   {data['draws']} draws   /   "
          f"{data['dispatches']} {dispatches}   /   {len(analysis['events'])} recorded events", 15, MUTED,
          limit=width - 440)
    matched = {path for s in shaders.values() for f in s["sources"] for path in f["matches"]}
    label(width - 387, 37, f"{len(matched)} local source files matched by content", 15, MINT, True)
    label(width - 387, 70, f"RenderDoc {analysis['renderDoc']}   /   SHA-256  {data['sha256'][:12]}", 13, MUTED)
    draw.line((32, 100, width - 32, 100), RULE)
    label(32, 135, "Execution order", 17, bold=True)
    draw.line((177, 135, 202, 135), MUTED, 2)
    draw.line([(196, 129), (202, 135), (196, 141)], MUTED, 2)
    label(32, 168, "Fragment / compute", 14, MUTED)
    label(32, 224, "After each write", 15, bold=True)
    label(32, 248, "Textures or buffer size", 13, MUTED)
    label(32, 323, "Resource access", 17, bold=True)
    label(left + 12, 323, "W   Write", 14, MINT, True)
    label(left + 120, 323, "R   Read", 14, BLUE, True)
    label(left + 230, 323, "Lines connect accesses to the same resource range", 14, MUTED)
    vertices = defaultdict(list)
    for i, event in enumerate(events):
        x = column(i)
        stages = [shaders[k] for k in event["shaders"]]
        for stage in stages:
            if stage["stage"] == "Vertex" and primary(stage):
                vertices[filename(primary(stage))].append(event["id"])
        shader = next((s for s in stages if s["stage"] in ("Pixel", "Compute")), None)
        source = primary(shader) if shader else None
        kind = next(iter(event["flags"]), "Event")
        title = filename(source).split(".")[0] if source else kind.removesuffix("call")
        detail = filename(source) if source else ("Source unavailable" if shader else event.get("command", ""))
        color = (PURPLE if shader["stage"] == "Compute" else BLUE) if source else GOLD
        draw.rounded_rectangle((x - 84, 114, x + 84, 289), 8, PANEL)
        label(x, 137, f"{title[:1].upper() + title[1:]}  #{event['id']}", 17, color, True, True, 158)
        label(x, 164, detail, 13, MUTED, center=True, limit=158)
        outputs = [a for a in event["accesses"] if a["mode"] in WRITE]
        for j, access in enumerate(outputs):
            resource = resources[access["resource"]]
            cx = x + int((j - (len(outputs) - 1) / 2) * 156 / len(outputs))
            if resource["kind"] == "Texture":
                preview(event, access, cx, 232, min(94, 152 // len(outputs)))
            else:
                label(cx, 219, access_name(access, shaders), 17, PURPLE, True, True, 150)
                label(cx, 247, f"{resource['size']:,} B", 15, MUTED, center=True)

    def span(start, count):
        return str(start) if count == 1 else f"{start}–{start + count - 1}"

    ordered = sorted(rows.items(), key=lambda row: all(a["mode"] in WRITE for _, a, _ in row[1]))
    for i, ((rid, mip, layer, first, second), uses) in enumerate(ordered):
        y = 381 + i * 57
        resource = resources[rid]
        if i % 2 == 0:
            draw.rounded_rectangle((24, y - 27, width - 24, y + 27), 6, PANEL)
        name = next((name for _, _, name in uses if name), resource["name"])
        label(36, y - 9, name, 15, bold=True, limit=left - 45)
        if resource["kind"] == "Texture":
            info = f"mip {span(mip, first)} · layer {span(layer, second)}"
        else:
            info = f"{second} B at {first}"
        label(36, y + 12, f"{rid.split(':')[-1]}  /  {info}", 12, MUTED)
        for (previous, _, _), (index, access, _) in zip(uses, uses[1:]):
            if access["mode"] in READ:
                draw.line((column(previous), y - 7, column(index), y - 7), "#537598", 2)
        for index, access, binding in uses:
            x = column(index)
            write = access["mode"] in WRITE
            color = MINT if write else BLUE
            draw.rounded_rectangle((x - 16, y - 18, x + 16, y + 5), 5, color)
            label(x, y - 7, "W" if write else "R", 14, BG, True, True)
            if not write:
                label(x, y + 16, binding or access["evidence"], 12, color, center=True, limit=160)

    draw.line((32, bottom + 9, width - 32, bottom + 9), RULE)
    for i, (name, ids) in enumerate(vertices.items()):
        label(32, bottom + 41 + i * 24, f"Vertex   /   {name}    × {len(ids)}", 15, BLUE, True)
    values = [f"{p['name']}.{f['name']} = {f['value']}" for e in events
              for p in e.get("push", []) for f in p["fields"]]
    if values:
        label(32, bottom + 76, "Captured inputs", 14, PURPLE, True)
        label(32, bottom + 101, "     ".join(values), 14, TEXT, limit=width - 560)
    for i, (event, access) in enumerate(clears[:4]):
        x = width - 386 + i * 100
        preview(event, access, x, bottom + 57, 66)
        label(x, bottom + 106, f"#{event['id']}  {access.get('aspect', 'clear')}", 12, MUTED, center=True)
    if clears:
        caption = "Clears" if len(clears) <= 4 else f"4 of {len(clears)} clears"
        label(width - 520, bottom + 56, caption, 15, bold=True)
    canvas.save(capture.with_suffix(".overview.png"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("--shader-views", action="store_true", help="Render extended playground shader views")
    parser.add_argument("--sources", type=Path, default=ROOT / "dev/playground/renderdoc")
    args = parser.parse_args()
    capture = args.capture.resolve(strict=True)
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)
        shutil.copytree(ROOT / "src/main/resources/renderdoc", work, dirs_exist_ok=True)
        (work / "qrenderdoc").mkdir()
        shutil.copyfile(work / "UI.config", work / "qrenderdoc/UI.config")
        data = request(work, capture, "inspect")
        source_matches(args.sources, data["analysis"]["shaders"])
        events, rows, clears, items = collect(data["analysis"])
        images = thumbnails(work, capture, items)
        data["previews"] = items
        render(capture, data, events, rows, clears, images)
        if args.shader_views:
            from shader_views import render_views
            render_views(work, capture, args.sources, data["analysis"], events, rows, images)
        capture.with_suffix(".overview.json").write_text(json.dumps(data, indent=2) + "\n")


if __name__ == "__main__":
    main()
