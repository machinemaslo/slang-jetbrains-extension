"""Check the verifier's distribution without executing any plugin code."""

import hashlib
import io
import json
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def provenance(archive, run):
    return {"sha": os.environ["GITHUB_SHA"], "repository": os.environ["GITHUB_REPOSITORY"],
            "run": run, "filename": archive.name, "sha256": hashlib.sha256(archive.read_bytes()).hexdigest()}


def record(directory):
    archive, = directory.glob("*.zip")
    metadata = provenance(archive, os.environ["GITHUB_RUN_ID"])
    (directory / "provenance.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")


def prepare(tag, directory):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ValueError("Expected vMAJOR.MINOR.PATCH")
    archive, = directory.glob("*.zip")
    expected = json.loads((directory / "provenance.json").read_text(encoding="utf-8"))
    if expected != provenance(archive, os.environ["SOURCE_RUN"]):
        raise ValueError("Verified ZIP digest, producer or revision mismatch")
    descriptors = []
    with ZipFile(archive) as plugin:
        for entry in plugin.infolist():
            if not entry.filename.endswith(".jar"):
                continue
            with ZipFile(io.BytesIO(plugin.read(entry))) as jar:
                if "META-INF/plugin.xml" in jar.namelist():
                    descriptors.append(ET.fromstring(jar.read("META-INF/plugin.xml")))
    descriptor, = descriptors
    if descriptor.findtext("id") != "slanglsp_r" or descriptor.findtext("version") != tag[1:]:
        raise ValueError(f"Expected slanglsp_r {tag}")
    output = Path(f"slang-{tag}.zip")
    data = archive.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if expected["sha256"] != digest:
        raise ValueError("ZIP changed during validation")
    output.write_bytes(data)
    output.with_suffix(".zip.sha256").write_text(f"{digest}  {output.name}\n")
    print(f"{output.name}: {digest}")


if __name__ == "__main__":
    if sys.argv[1] == "--record":
        record(Path(sys.argv[2]))
    else:
        prepare(sys.argv[1], Path(sys.argv[2]))
