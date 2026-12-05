#!/usr/bin/env python3
"""Build the pinned patchelf host tool used for the Play QEMU experiment."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
from urllib.request import urlopen

URL = 'https://codeload.github.com/NixOS/patchelf/tar.gz/refs/tags/0.18.0'
SHA256 = '1451d01ee3a21100340aed867d0b799f46f0b1749680028d38c3f5d0128fb8a7'
SOURCE_FILES = ('elf.h', 'patchelf.h', 'patchelf.cc')


def build(data, output):
    if hashlib.sha256(data).hexdigest() != SHA256:
        raise ValueError('source archive hash mismatch')
    if output.exists():
        raise ValueError('output already exists')
    compiler = shutil.which('c++')
    if not compiler:
        raise ValueError('C++ compiler not found')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        directory = Path(tmp)
        with tarfile.open(fileobj=io.BytesIO(data), mode='r:gz') as archive:
            for name in SOURCE_FILES:
                member = archive.getmember('patchelf-0.18.0/src/' + name)
                if not member.isfile() or member.size > 2_000_000:
                    raise ValueError('invalid source archive member')
                (directory / name).write_bytes(archive.extractfile(member).read())
        tool = directory / 'patchelf'
        subprocess.run([compiler, '-std=c++17', '-O2', str(directory / 'patchelf.cc'), '-o', str(tool)], check=True)
        os.rename(tool, output)
    print(f'Built pinned patchelf host tool at {output}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.archive:
            data = args.archive.read_bytes()
        else:
            with urlopen(URL, timeout=60) as response:
                data = response.read(2_000_001)
        if len(data) > 2_000_000:
            raise ValueError('source archive too large')
        build(data, args.output)
    except (OSError, ValueError, KeyError, tarfile.TarError, subprocess.CalledProcessError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
