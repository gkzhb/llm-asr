#!/usr/bin/env python3
"""Assemble the fixed offline MeloTTS model pack from already verified local artifacts."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import stat

MAGIC = b"LLMASR-MELO-V1\n"
ROOT = Path(__file__).resolve().parents[1]
STORE = ROOT / "android/app/src/org/llmasr/minimal/tts/MeloModelStore.kt"


def inventory():
    kotlin = STORE.read_text(encoding="utf-8")
    block = kotlin.split("private val ASSETS = arrayOf(", 1)[1].split("        )", 1)[0]
    entries = []
    for line in block.strip().splitlines():
        m = re.fullmatch(r'\s*Asset\("((?:dict/)?[a-zA-Z0-9._]+)", ([1-9][0-9]*), "([0-9a-f]{64})"\),', line)
        if not m:
            raise ValueError("invalid fixed inventory")
        name, size, digest = m.groups()
        entries.append((name, int(size), digest))
    names = [name for name, _, _ in entries]
    if len(names) != 11 or len(set(names)) != len(names) or "model.mnn" not in names or "LICENSE" not in names:
        raise ValueError("invalid fixed asset closure")
    if any(set(name.split("/")) & {".", ".."} for name in names):
        raise ValueError("invalid inventory path")
    return entries


def copy_verified(source, size, digest, dest):
    with os.fdopen(os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as f:
        attrs = os.fstat(f.fileno())
        if not stat.S_ISREG(attrs.st_mode) or attrs.st_size != size:
            raise ValueError(f"unexpected asset size or type: {source.name}")
        h = hashlib.sha256()
        left = size
        while left:
            block = f.read(min(left, 65536))
            if not block:
                raise ValueError(f"truncated asset: {source.name}")
            h.update(block)
            dest.write(block)
            left -= len(block)
        if f.read(1) or h.hexdigest() != digest:
            raise ValueError(f"asset digest mismatch: {source.name}")


def pack(model, assets, output):
    if not assets.is_dir() or (assets / "dict").is_symlink():
        raise ValueError("expected fixed MeloTTS assets and regular dict directory")
    # Do not destroy an existing file if exclusive creation fails.
    dest = output.open("xb")
    try:
        with dest:
            dest.write(MAGIC)
            for name, size, digest in inventory():
                copy_verified(model if name == "model.mnn" else assets / name, size, digest, dest)
    except BaseException:
        output.unlink()
        raise


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--model", type=Path, required=True)
    p.add_argument("--assets", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    a = p.parse_args()
    pack(a.model, a.assets, a.output)


if __name__ == "__main__":
    main()
