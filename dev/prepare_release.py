"""Check the verifier's distribution without executing any plugin code."""

import hashlib
import io
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def prepare(tag, directory):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ValueError("Expected vMAJOR.MINOR.PATCH")
    archive, = directory.glob("*.zip")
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
    output.write_bytes(data)
    digest = hashlib.sha256(data).hexdigest()
    output.with_suffix(".zip.sha256").write_text(f"{digest}  {output.name}\n")
    print(f"{output.name}: {digest}")


if __name__ == "__main__":
    prepare(sys.argv[1], Path(sys.argv[2]))
