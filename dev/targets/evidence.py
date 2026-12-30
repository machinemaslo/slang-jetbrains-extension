"""Version 1 target evidence. Verification is offline and never invokes recorded commands."""

import hashlib
import json

if __package__:
    from . import replay
else:
    import replay


SOURCE = replay.SOURCE
verify = replay.verify
NATIVE = {"win32": "windows", "darwin": "macos"}


def sha256(path):
    with path.open("rb") as stream:
        return _digest(stream)


def _digest(stream):
    digest = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(block)
    return digest.hexdigest()


def load(path):
    return replay.parse_json(path.read_bytes())


def save(path, data):
    path.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def inventory(root):
    files = {name: _digest(stream) for name, stream in replay.files(root) if name != replay.MANIFEST}
    return [{"path": key, "sha256": files[key]} for key in sorted(files)]
