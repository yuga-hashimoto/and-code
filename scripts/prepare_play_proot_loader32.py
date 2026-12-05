#!/usr/bin/env python3
"""Build 16 KB-aligned PRoot 32-bit loaders from pinned source."""
import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import platform
import shutil
import stat
import struct
import subprocess
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener
import zipfile

from check_android_elf_alignment import PAGE_SIZE, load_alignments, load_segments_congruent

SOURCE_URL = 'https://github.com/termux/proot/archive/v5.1.107.104.zip'
SOURCE_SHA256 = '7d4886c519b743afcdb30a0b796038c7bf58ecd3447e9edb517062ba3ca15de8'
SOURCE_ROOT = 'proot-5.1.107.104'
MAX_SOURCE_BYTES = 16 * 1024 * 1024
TARGETS = {
    'arm64-v8a': ('armv7a-linux-androideabi26-clang', 40, 0x20000000, ()),
    'x86_64': ('i686-linux-android26-clang', 3, 0xa0000000, ('-mregparm=3',)),
}


class GitHubRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urlsplit(newurl)
        if (parsed.scheme != 'https' or parsed.hostname not in ('github.com', 'codeload.github.com') or
                parsed.username or parsed.password):
            raise ValueError('Unexpected PRoot source redirect')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def verify_loader(data, abi):
    if abi not in TARGETS or len(data) < 52 or data[:6] != b'\x7fELF\x01\x01':
        raise ValueError(f'Invalid 32-bit loader for {abi}')
    _, machine, entry, _ = TARGETS[abi]
    kind, actual_machine = struct.unpack_from('<HH', data, 16)
    actual_entry = struct.unpack_from('<I', data, 24)[0]
    if kind != 2 or actual_machine != machine or actual_entry != entry:
        raise ValueError(f'Unexpected loader architecture, type or entry for {abi}')
    if not all(a >= PAGE_SIZE and a & (a - 1) == 0 for a in load_alignments(data)):
        raise ValueError(f'Loader is not 16 KB aligned for {abi}')
    if not load_segments_congruent(data):
        raise ValueError(f'Loader segments are not 16 KB congruent for {abi}')
    phoff = struct.unpack_from('<I', data, 28)[0]
    entsize, count = struct.unpack_from('<HH', data, 42)
    entry_mapped = False
    for index in range(count):
        kind, offset, address, _, filesz, memsz, flags, _ = struct.unpack_from('<IIIIIIII', data, phoff + index * entsize)
        if kind in (2, 3):
            raise ValueError(f'Loader must be static for {abi}')
        if kind == 1:
            if filesz > memsz or offset + filesz > len(data):
                raise ValueError(f'Invalid loader segment for {abi}')
            if flags & 1 and address <= entry < address + memsz:
                entry_mapped = True
    if not entry_mapped:
        raise ValueError(f'Loader entry is not executable for {abi}')


def read_source(archive):
    if archive is not None:
        if archive.stat().st_size > MAX_SOURCE_BYTES:
            raise ValueError('Oversized PRoot source archive')
        data = archive.read_bytes()
    else:
        with build_opener(GitHubRedirects()).open(SOURCE_URL, timeout=60) as response:
            data = response.read(MAX_SOURCE_BYTES + 1)
    if len(data) > MAX_SOURCE_BYTES or hashlib.sha256(data).hexdigest() != SOURCE_SHA256:
        raise ValueError('PRoot source integrity failure')
    return data


def extract_source(data, destination):
    import io
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        selected = []
        for item in archive.infolist():
            path = PurePosixPath(item.filename)
            if not path.parts or path.parts[0] != SOURCE_ROOT or any(p in ('', '.', '..') for p in path.parts):
                raise ValueError(f'Unexpected source path: {item.filename}')
            if len(path.parts) < 2 or path.parts[1] != 'src':
                continue
            if stat.S_ISLNK(item.external_attr >> 16):
                raise ValueError(f'Source symlink is not supported: {item.filename}')
            if item.file_size > MAX_SOURCE_BYTES:
                raise ValueError(f'Oversized source file: {item.filename}')
            selected.append(item)
        archive.extractall(destination, members=selected)
    return destination / SOURCE_ROOT / 'src'


def build(ndk, output, archive=None, strip=False):
    if output.exists():
        raise ValueError('Output already exists')
    host = {'Darwin': 'darwin-x86_64', 'Linux': 'linux-x86_64'}.get(platform.system())
    if host is None:
        raise ValueError('Unsupported NDK host')
    toolchain = ndk / 'toolchains/llvm/prebuilt' / host / 'bin'
    data = read_source(archive)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        root = Path(temporary)
        source = extract_source(data, root)
        staging = root / 'output'
        for abi, (compiler, _, entry, extra) in TARGETS.items():
            cc = toolchain / compiler
            if not cc.is_file():
                raise ValueError(f'NDK compiler is unavailable: {cc}')
            objects = []
            for relative in ('loader/loader.c', 'loader/assembly.S'):
                obj = root / (abi + '-' + Path(relative).name + '.o')
                subprocess.run([str(cc), '-O2', '-fPIC', '-ffreestanding', '-fno-stack-protector',
                                '-I', str(source), *extra, '-c', str(source / relative), '-o', str(obj)], check=True)
                objects.append(str(obj))
            target = staging / abi / 'libopencode_android_proot_loader32.so'
            target.parent.mkdir(parents=True)
            flags = f'-Wl,--build-id=none,-Ttext={hex(entry)},-z,noexecstack,-z,max-page-size=16384,-z,common-page-size=16384'
            subprocess.run([str(cc), *extra, '-static', '-nostdlib', flags, *objects, '-o', str(target)], check=True)
            if strip:
                subprocess.run([str(toolchain / 'llvm-strip'), '--strip-unneeded', str(target)], check=True)
            verify_loader(target.read_bytes(), abi)
            target.chmod(0o755)
        os.rename(staging, output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ndk', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--source-archive', type=Path)
    parser.add_argument('--strip', action='store_true', help='Strip the loader binaries for packaging')
    args = parser.parse_args()
    try:
        build(args.ndk, args.output, args.source_archive, strip=args.strip)
    except (OSError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, f'ERROR: {error}\n')


if __name__ == '__main__':
    main()
