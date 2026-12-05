import sys
import tempfile
import unittest
import subprocess
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "check_play_download_size.py"


class CheckPlayDownloadSizeTest(unittest.TestCase):
    def run_check(self, base, initial):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            base_path, initial_path = root / "base.csv", root / "initial.csv"
            base_path.write_text(base)
            initial_path.write_text(initial)
            return subprocess.run(
                [sys.executable, SCRIPT, "--base", base_path, "--initial", initial_path],
                text=True, capture_output=True, check=False,
            )

    def test_reports_maximum_device_variant_and_warns_without_blocking(self):
        result = self.run_check(
            "ABI,MIN,MAX\narm64-v8a,170000000,210000000\nx86_64,210000000,245000000\n",
            "MIN,MAX\n170000000,260000000\n",
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("245,000,000 bytes", result.stdout)
        self.assertIn("200 MB", result.stdout)

    def test_rejects_both_limits_independently(self):
        for base, initial in ((500000001, 550000000), (100000000, 4000000001)):
            with self.subTest(base=base, initial=initial):
                result = self.run_check(f"MIN,MAX\n1,{base}\n", f"MIN,MAX\n1,{initial}\n")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("exceeds Google Play size limits", result.stderr)

    def test_fails_closed_on_invalid_partial_or_empty_measurements(self):
        for invalid in ("", "MIN,MAX\n", "MIN,MAX\n170 MB,200 MB\n", "MIN,MAX\n7,3\n", "MIN,MAX\n0,0\n"):
            with self.subTest(invalid=invalid):
                self.assertNotEqual(0, self.run_check(invalid, "MIN,MAX\n7,8\n").returncode)


if __name__ == "__main__":
    unittest.main()
