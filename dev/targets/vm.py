"""Slang 2026.22 compute fixtures without host functions."""

PREFIX = b"SVMC" + (100).to_bytes(4, "little") + b"SVFN" + (4).to_bytes(4, "little") + bytes(4) + b"SVKN"


def kernel_size(header, length):
    size = int.from_bytes(header[24:28], "little")
    if not header.startswith(PREFIX) or header[28:32] != b"RIFF" or not 12 <= size <= length - 28:
        raise ValueError("invalid Slang VM kernel header or length")
    return size
