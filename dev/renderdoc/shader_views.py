"""Two fixed-layout views of the extended playground. Run overview.py with --shader-views."""

import struct

from PIL import Image, ImageDraw, ImageOps

from overview import READ, WRITE, filename, font, primary, request


BG, CARD, LINE = "#191b20", "#25282f", "#40444e"
TEXT, SECONDARY, ACCENT = "#f4f5f7", "#b9bfcb", "#88cfff"


class Sheet:
    def __init__(self, width, height):
        self.image = Image.new("RGB", (width * 2, height * 2), BG)
        self.pen = ImageDraw.Draw(self.image)

    def text(self, x, y, value, size=15, color=TEXT, bold=False, anchor="lm"):
        self.pen.text((2*x, 2*y), value, font=font(2*size, bold), fill=color, anchor=anchor)

    def box(self, x, y, w, h):
        self.pen.rounded_rectangle((2*x, 2*y, 2*(x+w), 2*(y+h)), 22, CARD, LINE, 2)

    def photo(self, image, x, y, size):
        thumb = ImageOps.contain(image, (size*2, size*2))
        self.image.paste(thumb, (2*x, 2*y))

    def arrow(self, x, y, end, target, color=ACCENT):
        points = []
        for i in range(101):
            t = i / 100
            u = t*t*(3-2*t)
            points.append((2*(x+(end-x)*t), 2*(y+(target-y)*u)))
        self.pen.line(points, BG, 14)
        self.pen.line(points, color, 4)
        self.pen.polygon([(2*end, 2*target), (2*end-18, 2*target-9), (2*end-18, 2*target+9)], color)

    def save(self, path):
        self.image.resize(tuple(n//2 for n in self.image.size), Image.Resampling.LANCZOS).save(path)


def render_views(work, capture, folder, analysis, events, rows, images):
    shaders = analysis["shaders"]

    def source(index):
        return next((primary(shaders[k]) for k in events[index]["shaders"]
                     if shaders[k]["stage"] in ("Compute", "Pixel")), None)

    def title(index):
        src = source(index)
        return filename(src).split(".")[0].capitalize() if src else events[index]["flags"][0].removesuffix("call")

    def number(i):
        return f"#{events[i]['id']}"

    def photo(index, key):
        rid, mip, layer, _, _ = key
        return images[events[index]["id"], rid, mip, layer]

    writes = [[] for _ in events]
    inputs = [[] for _ in events]
    for key, uses in rows.items():
        producer = None
        for i, access, name in uses:
            if access["mode"] in WRITE:
                producer = i
                writes[i].append((key, name))
            elif access["mode"] in READ and producer is not None:
                inputs[i].append((producer, key, name, access))

    roots = [i for i in range(len(events)) if not inputs[i]]
    copies = [i for i, e in enumerate(events) if "Copy" in e["flags"]]
    draws = [i for i, e in enumerate(events) if inputs[i] and "Drawcall" in e["flags"]]
    if len(roots) != 2 or len(copies) != 1 or len(draws) != 4:
        raise ValueError("Shader views require the extended playground capture")
    resolve, fill = roots
    copy = copies[0]
    texture = inputs[copy][0][1]
    buffer, buffer_name = writes[fill][0]
    emission = dict(writes[resolve])[texture]
    copied = writes[copy][0][0]
    selected = next(i for i in draws if len(inputs[i]) == 2 and source(i))
    record = next(item for item in inputs[selected] if item[1] == buffer)
    access = record[3]
    binding = next(b for b in shaders[access["shader"]]["bindings"]
                   if b["slot"] == access["slot"] and b["space"] == access["space"])
    request(work, capture, "detail", query=dict(kind="BUFFER", compare=False, before=True,
            event=events[selected]["id"], resource=buffer[0], offset=buffer[3], count=binding["stride"]))
    raw = (work / "page.bin").read_bytes()
    values = []
    for field in binding["fields"]:
        if field["scalar"] != "Float" or field["rows"] != 1:
            raise ValueError("Expected a float or float vector")
        parts = struct.unpack_from("<" + "f"*field["columns"], raw, field["offset"])
        values.append((field["name"], ", ".join(f"{v:g}" for v in parts)))

    sheet = Sheet(1110, 684)
    text = sheet.text
    text(36, 38, "Shader flow", 26, bold=True)
    text(1070, 38, capture.name, 15, SECONDARY, anchor="rm")
    text(36, 76, f"{title(resolve)} produces {emission}.  {title(fill)} supplies {buffer_name} to "
         f"{sum(any(p == fill for p, *_ in inputs[i]) for i in draws)} draws.", 17, SECONDARY)
    positions = {resolve: (308, 218), fill: (308, 522), copy: (596, 340)}
    for i, y in zip(draws, (167, 305, 457, 595)):
        ports = sorted(inputs[i], key=lambda a: a[1] == buffer)
        for j, (p, key, name, _) in enumerate(ports):
            port = y + (j*32-16 if len(inputs[i]) > 1 else 0)
            sheet.arrow(*positions[p], 768, port, SECONDARY if p == fill else ACCENT)
        sheet.box(768, y-57, 304, 114)
        text(786, y-23, title(i), 19, bold=True)
        text(952, y-23, number(i), 14, SECONDARY, anchor="rm")
        text(786, y+6, filename(source(i)) if source(i) else "Source unavailable", 14, SECONDARY)
        text(786, y+31, " + ".join(a[2] for a in ports), 14, ACCENT)
        sheet.photo(photo(i, writes[i][0][0]), 967, y-45, 90)
    sheet.arrow(*positions[resolve], 382, 340)
    sheet.box(382, 296, 214, 88)
    text(398, 322, f"{title(copy)}  {number(copy)}", 17, bold=True)
    text(398, 354, f"Mip {copied[1]}, layer {copied[2]}", 14, SECONDARY)
    sheet.photo(photo(copy, copied), 516, 308, 64)
    for i, y in [(resolve, 130), (fill, 450)]:
        sheet.box(36, y, 272, 182)
        text(54, y+29, title(i), 20, bold=True)
        text(289, y+29, number(i), 14, SECONDARY, anchor="rm")
        text(54, y+58, filename(source(i)), 15, SECONDARY)
    sheet.photo(photo(resolve, texture), 54, 215, 78)
    text(144, 248, emission, 16, ACCENT, True)
    text(144, 273, "Texture", 14, SECONDARY)
    text(54, 550, buffer_name, 17, ACCENT, True)
    text(54, 581, f"{buffer[4] // binding['stride']} records   ·   {buffer[4]} bytes", 15, SECONDARY)
    sheet.save(capture.with_suffix(".flow.png"))

    src = source(selected)
    lines = (folder / src["matches"][0]).read_text(encoding="utf-8-sig").splitlines()
    start = next(i for i, line in enumerate(lines) if "return " in line)
    p, key, name, _ = next(item for item in inputs[selected] if item[1] != buffer)
    sheet = Sheet(1050, 535)
    text = sheet.text
    text(32, 40, f"{title(selected)}  {number(selected)}", 26, bold=True)
    text(1016, 40, f"{filename(src)}   /   {capture.name}", 15, SECONDARY, anchor="rm")
    sheet.box(32, 90, 274, 122)
    sheet.photo(photo(p, key), 47, 105, 92)
    text(154, 126, name, 19, bold=True)
    text(154, 156, emission, 15, ACCENT)
    text(154, 184, f"{title(p)}  {number(p)}", 14, SECONDARY)
    sheet.box(32, 243, 274, 166)
    text(50, 272, buffer_name + "[0]", 18, bold=True)
    text(288, 272, f"{title(fill)}  {number(fill)}", 14, SECONDARY, anchor="rm")
    for i, (field, value) in enumerate(values):
        text(50, 313+32*i, field, 16, SECONDARY)
        text(288, 313+32*i, value, 16, ACCENT, anchor="rm")
    sheet.arrow(306, 150, 390, 211)
    sheet.arrow(306, 325, 390, 277)
    sheet.box(390, 171, 272, 148)
    text(526, 209, title(selected), 22, bold=True, anchor="mm")
    text(526, 247, filename(src), 16, ACCENT, anchor="mm")
    text(526, 282, f"Line {start+1}", 14, SECONDARY, anchor="mm")
    sheet.arrow(662, 245, 740, 245)
    sheet.photo(photo(selected, writes[selected][0][0]), 740, 110, 270)
    text(875, 404, f"Color after draw {number(selected)}", 16, anchor="mm")
    for i in (start-1, start):
        text(32, 460+31*(i-start+1), str(i+1), 15, SECONDARY)
        text(78, 460+31*(i-start+1), lines[i].strip(), 17)
    sheet.save(capture.with_suffix(".shader.png"))
