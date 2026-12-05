import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

path = Path(__file__).resolve().parents[1] / 'generate_play_apk_inventory.py'
ROOT = path.parents[1]
spec = importlib.util.spec_from_file_location('generate_play_apk_inventory', path)
try:
    inventory = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(inventory)
except FileNotFoundError:
    inventory = None

GENERATOR_INPUTS = (
    'scripts/generate_play_apk_inventory.py',
    'runtime_tools/play-apk-cache.lock.json',
    'app/src/main/assets/legal/oss_licenses.md',
    'app/src/play/assets/legal/oss_licenses.md',
    'THIRD_PARTY_LICENSES/Bun-1.4.4.md',
    'THIRD_PARTY_LICENSES/LGPL-2.0-JavaScriptCore.txt',
    'THIRD_PARTY_LICENSES/LGPL-2.1-Bun.txt',
    'docs/play-store/ALPINE_PACKAGE_INVENTORY.md',
)


def copy_generator_inputs(destination):
    for relative in GENERATOR_INPUTS:
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / relative, target)


class PlayApkInventoryTest(unittest.TestCase):
    def test_play_notice_includes_bun_and_javascriptcore_license_texts(self):
        text = inventory.compose_play_notice('base', 'alpine', 'bun upstream text', 'jsc upstream text', 'lgpl21 upstream text')
        self.assertIn('bun upstream text', text)
        self.assertIn('jsc upstream text', text)
        self.assertIn('lgpl21 upstream text', text)
        self.assertIn('JavaScriptCore', text)
        self.assertIn('QEMU user-mode 11.1.3', text)
        self.assertIn('5a8289c7940dc77d3873c81a6c29ba3afe1446fc9d36e77fa1658cdbecb84b22', text)

    def test_qemu_notice_uses_the_documented_recipe_snapshot(self):
        document = (ROOT / 'docs/play-store/QEMU_SOURCE_INVENTORY.md').read_text()
        text = inventory.compose_play_notice('base', 'alpine', 'bun', 'jsc', 'lgpl21')
        self.assertIn('okhttp-tls 4.12.0, under Apache License 2.0', text)
        self.assertIn(inventory.QEMU_RECIPE_COMMIT, document)
        self.assertIn(inventory.QEMU_RECIPE_COMMIT, text)
        self.assertNotIn('7251e3f37e348a6b9bb30951d7649b83f84d4c14', text)
        self.assertIn('libandqemu.so', text)
        self.assertIn('libandq00.so', text)

    def test_includes_base_and_cached_packages_with_exact_recipe_revisions(self):
        self.assertIsNotNone(inventory, 'Play Alpine inventory generator is required')
        package = {'package': 'bash', 'version': '5-r0', 'origin': 'bash', 'license': 'GPL-3.0-or-later',
                   'aportsCommit': 'a' * 40, 'repository': 'main'}
        base = {'name': 'apk-tools', 'version': '3-r0', 'origin': 'apk-tools', 'license': 'GPL-2.0-only',
                'aportsCommit': 'b' * 40, 'repository': 'main', 'abi': 'arm64-v8a'}
        result = inventory.render({'architectures': {'arm64-v8a': {'packages': [package]}}, 'basePackages': [base]})
        self.assertIn('bash 5-r0', result)
        self.assertIn('apk-tools 3-r0', result)
        self.assertIn('github.com/alpinelinux/aports/tree/' + 'a' * 40 + '/main/bash', result)
        self.assertIn('GPL-2.0-only', result)

    def test_clean_and_cached_trees_generate_identical_bytes_under_c_locale(self):
        self.assertIsNotNone(inventory, 'Play Alpine inventory generator is required')
        outputs = inventory.build_outputs()
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            clean = root / 'clean'
            cached = root / 'cached'
            copy_generator_inputs(clean)
            copy_generator_inputs(cached)
            # A cached tree can contain stale generated files and stale bytecode. Neither may
            # influence the bytes produced from the checked-in lock and license inputs.
            for relative in (inventory.PLAY_NOTICE, inventory.DOCUMENTATION):
                target = cached / relative.relative_to(ROOT)
                target.write_bytes(b'stale contents\r\n')
            pycache = cached / 'scripts/__pycache__'
            pycache.mkdir(parents=True)
            (pycache / 'generate_play_apk_inventory.cpython-999.pyc').write_bytes(b'stale bytecode')

            environment = os.environ.copy()
            environment.update(LC_ALL='C', LANG='C', PYTHONUTF8='0')
            for tree in (clean, cached):
                script = tree / 'scripts/generate_play_apk_inventory.py'
                # Run from an unrelated directory so the generator cannot depend on cwd.
                subprocess.run([sys.executable, str(script)], cwd=root, env=environment,
                               check=True, capture_output=True)
                subprocess.run([sys.executable, str(script), '--check'], cwd=root,
                               env=environment, check=True, capture_output=True)

            for path, expected in outputs.items():
                relative = path.relative_to(ROOT)
                clean_bytes = (clean / relative).read_bytes()
                self.assertEqual(clean_bytes, (cached / relative).read_bytes())
                self.assertEqual(clean_bytes, expected.encode('utf-8'))
                self.assertNotIn(b'\r', clean_bytes)
                clean_bytes.decode('utf-8')

    def test_check_compares_bytes_so_line_ending_drift_is_rejected(self):
        self.assertIsNotNone(inventory, 'Play Alpine inventory generator is required')
        with tempfile.TemporaryDirectory() as temporary:
            notice = Path(temporary) / 'notice.md'
            notice.write_bytes(b'generated\r\n')
            self.assertEqual(notice.read_text(), 'generated\n')
            self.assertEqual([notice], inventory.stale_outputs({notice: 'generated\n'}))
            notice.write_bytes(b'generated\n')
            self.assertEqual([], inventory.stale_outputs({notice: 'generated\n'}))

    def test_changing_a_generator_input_marks_the_cached_notice_stale(self):
        self.assertIsNotNone(inventory, 'Play Alpine inventory generator is required')
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            base = root / 'base.md'
            play = root / 'play.md'
            documentation = root / 'inventory.md'
            base.write_text('base v1\n')
            with mock.patch.object(inventory, 'BASE_NOTICE', base), \
                    mock.patch.object(inventory, 'PLAY_NOTICE', play), \
                    mock.patch.object(inventory, 'DOCUMENTATION', documentation):
                outputs = inventory.build_outputs()
                for path, expected in outputs.items():
                    inventory.write_utf8(path, expected)
                self.assertEqual([], inventory.stale_outputs(outputs))

                # This is the CI merge shape: a base-notice update (for example the proot
                # repin) lands while the generated Play notice is still the old copy.
                base.write_text('base v2\n')
                refreshed = inventory.build_outputs()
                self.assertEqual([play], inventory.stale_outputs(refreshed))

if __name__ == '__main__':
    unittest.main()
