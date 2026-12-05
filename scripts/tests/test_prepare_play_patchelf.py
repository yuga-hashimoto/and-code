from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/prepare_play_patchelf.py'


class PatchelfToolBuildTest(unittest.TestCase):
    def test_rejects_untrusted_archive_without_creating_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / 'patchelf.tar.gz'
            archive.write_bytes(b'not the pinned source')
            output = Path(tmp) / 'patchelf'
            result = subprocess.run([sys.executable, str(SCRIPT), '--archive', str(archive), '--output', str(output)],
                                    capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('source archive hash mismatch', result.stderr)
            self.assertFalse(output.exists())


if __name__ == '__main__':
    unittest.main()
