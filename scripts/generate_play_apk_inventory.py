#!/usr/bin/env python3
"""Render the pinned Play Alpine package and upstream build-recipe inventory."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
# The generated assets are shipped in the APK, so pin both the source and destination
# encoding/newlines. Otherwise the bytes depend on the host locale and platform.
ENCODING = 'utf-8'
LOCK = ROOT / 'runtime_tools/play-apk-cache.lock.json'
BASE_NOTICE = ROOT / 'app/src/main/assets/legal/oss_licenses.md'
PLAY_NOTICE = ROOT / 'app/src/play/assets/legal/oss_licenses.md'
DOCUMENTATION = ROOT / 'docs/play-store/ALPINE_PACKAGE_INVENTORY.md'
BUN_LICENSE = ROOT / 'THIRD_PARTY_LICENSES/Bun-1.4.4.md'
JSC_LICENSE = ROOT / 'THIRD_PARTY_LICENSES/LGPL-2.0-JavaScriptCore.txt'
LGPL21_LICENSE = ROOT / 'THIRD_PARTY_LICENSES/LGPL-2.1-Bun.txt'
# Candidate Termux snapshot for the locked QEMU packages. Every locked package version in
# runtime_tools/play-qemu-experiment.lock.json matches this tree. It is not proof that the
# tree built the exact shipped binaries; see docs/play-store/QEMU_SOURCE_INVENTORY.md.
QEMU_RECIPE_COMMIT = '1dc30cb612ec83c50f8679c0322deae0c304e758'


def render(lock):
    groups = defaultdict(lambda: {'packages': set(), 'licenses': set(), 'abis': set()})
    def add(item, abi, name):
        origin, commit, repo = item['origin'], item['aportsCommit'], item['repository']
        if not re.fullmatch(r'[a-zA-Z0-9+_.-]+', origin) or not re.fullmatch(r'[0-9a-f]{40}', commit):
            raise ValueError('Invalid source provenance in Alpine lock')
        if repo not in ('main', 'community'):
            raise ValueError('Invalid Alpine repository')
        group = groups[(origin, commit, repo)]
        group['packages'].add(f"{name} {item['version']}")
        group['licenses'].add(item['license'])
        group['abis'].add(abi)
    for item in lock['basePackages']:
        add(item, item['abi'], item['name'])
    for abi, architecture in lock['architectures'].items():
        for item in architecture['packages']:
            add(item, abi, item['package'])
    lines = [
        '# Play Alpine package inventory', '',
        'This inventory lists packages in the bundled Alpine base and mandatory offline cache.',
        'Versions, declared licenses and aports revisions come from Alpine package metadata.',
        'The linked aports directories contain the matching APKBUILD and packaging files.',
        'They refer to upstream source archives; this inventory alone is not a complete',
        'corresponding-source bundle or a substitute for reviewing each license obligation.', '',
        'Package archive hashes and signed repository index hashes are recorded in',
        'runtime_tools/play-apk-cache.lock.json in the AndCode source repository.', '',
    ]
    for (origin, commit, repo), group in sorted(groups.items()):
        lines += [f'## {origin}',
                  'Packages: ' + ', '.join(sorted(group['packages'])),
                  'Architectures: ' + ', '.join(sorted(group['abis'])),
                  'Declared licenses: ' + '; '.join(sorted(group['licenses'])),
                  f'Alpine build recipe: https://github.com/alpinelinux/aports/tree/{commit}/{repo}/{origin}', '']
    return '\n'.join(lines).rstrip() + '\n'


def compose_play_notice(base, alpine, bun, jsc, lgpl21):
    return (base.rstrip() + '\n\n# Play-only OkHttp TLS helper\n\n'
            'The Play build also includes okhttp-tls 4.12.0, under Apache License 2.0.\n'
            'Upstream: https://github.com/square/okhttp/tree/parent-4.12.0/okhttp-tls .\n'
            '\n# Play PRoot compatibility loaders\n\n'
            'The Play 32-bit PRoot loaders are built from the pinned source archive above using\n'
            'scripts/prepare_play_proot_loader32.py and NDK 28.2.13676358, linked with 16 KB\n'
            'alignment and stripped for packaging. The other Play PRoot and Termux native\n'
            'runtime files still come from the corresponding pinned Termux packages.\n'
            '\n# Play x86_64 compatibility runtime\n\n'
            'The experimental Play build includes QEMU user-mode 11.1.3 for x86_64 Android devices with\n'
            'pages larger than 4 KB, and dynamically linked dependencies from pinned Termux packages.\n'
            'Termux identifies QEMU as GPL-2.0; the full license text is bundled with the GPL notices.\n'
            'Upstream source: https://download.qemu.org/qemu-11.1.3.tar.xz ; SHA-256\n'
            '5a8289c7940dc77d3873c81a6c29ba3afe1446fc9d36e77fa1658cdbecb84b22. Candidate Termux\n'
            f'packaging snapshot: commit {QEMU_RECIPE_COMMIT} under\n'
            'packages/qemu-system-x86-64-headless; every locked QEMU dependency version matches\n'
            'that snapshot, but that is not proof it built the exact shipped binaries. AndCode\n'
            'adjusts ELF library names and search paths. The shipped names are libandqemu.so and\n'
            'libandq00.so through libandq22.so; docs/play-store/QEMU_SOURCE_INVENTORY.md maps each\n'
            'name to its locked package, original ELF and candidate recipe.\n'
            'Package versions and hashes are in runtime_tools/play-qemu-experiment.lock.json.\n'
            'The corresponding-source and individual license-notice review for QEMU and its\n'
            'dependencies is incomplete; do not distribute this build.\n\n' + alpine.rstrip() +
            '\n\n# Bun 1.4.4 and JavaScriptCore\n\n'
            'The Play-bundled OpenCode binary identifies Bun 1.4.4. Bun documents a statically linked\n'
            'JavaScriptCore component; the notices below reproduce its upstream license information.\n'
            'Full corresponding-source and relinking obligations remain under review.\n\n'
            '## Bun upstream license information\n\n' + bun.rstrip() +
            '\n\n## JavaScriptCore upstream LGPL text\n\n' + jsc.rstrip() +
            '\n\n## LGPL 2.1 (Bun linked libraries)\n\n' + lgpl21.rstrip() + '\n')


def read_utf8(path):
    return path.read_text(encoding=ENCODING)


def write_utf8(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', encoding=ENCODING, newline='\n') as stream:
        stream.write(text)


def build_outputs():
    content = render(json.loads(read_utf8(LOCK)))
    return {
        PLAY_NOTICE: compose_play_notice(
            read_utf8(BASE_NOTICE), content, read_utf8(BUN_LICENSE),
            read_utf8(JSC_LICENSE), read_utf8(LGPL21_LICENSE),
        ),
        DOCUMENTATION: content,
    }


def stale_outputs(outputs):
    # Compare bytes, not decoded text: read_text() normalises CRLF, which would hide a
    # checkout/regeneration that is not byte-identical to the committed asset.
    return [path for path, expected in outputs.items()
            if not path.is_file() or path.read_bytes() != expected.encode(ENCODING)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    outputs = build_outputs()
    if args.check:
        stale = stale_outputs(outputs)
        if stale:
            raise SystemExit(f'Outdated Alpine package inventory: {stale[0].relative_to(ROOT)}')
    else:
        for path, expected in outputs.items():
            write_utf8(path, expected)


if __name__ == '__main__':
    main()
