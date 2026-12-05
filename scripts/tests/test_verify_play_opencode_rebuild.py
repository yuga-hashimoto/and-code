from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class VerifyPlayOpenCodeRebuildTest(unittest.TestCase):
    def test_ci_lock_rejects_identical_rebuilds_with_unexpected_digest(self):
        verifier = Path(__file__).resolve().parents[1] / "verify_play_opencode_rebuild.sh"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / "scripts"
            scripts.mkdir()
            shutil.copyfile(verifier, scripts / verifier.name)
            builder = scripts / "build_play_opencode_candidate.sh"
            builder.write_text("""#!/usr/bin/env bash
set -euo pipefail
mkdir -- "$1"
cd -- "$1"
printf '{}' > models.json
printf 'test binary' > opencode
for abi in arm64 x64; do
  tar --format=ustar --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=0755 \\
    -cf - opencode | gzip -n > "opencode-linux-$abi-musl.tar.gz"
done
sha256sum models.json opencode-linux-arm64-musl.tar.gz opencode-linux-x64-musl.tar.gz > SHA256SUMS
""")
            builder.chmod(0o700)
            sample = root / "sample"
            subprocess.run([builder, sample], check=True)
            lock = root / "runtime_tools/play-opencode/ci-sha256.txt"
            lock.parent.mkdir(parents=True)
            executable = subprocess.check_output(["sha256sum", "opencode"], cwd=sample, text=True).split()[0]
            valid = (sample / "SHA256SUMS").read_text() + "".join(
                f"{executable}  opencode-linux-{abi}-musl.tar.gz:opencode\n" for abi in ("arm64", "x64")
            )
            command = ["bash", scripts / verifier.name, root / "rebuild", "--check-ci-lock"]
            lock.write_text(valid)
            subprocess.run(command, capture_output=True, text=True, check=True)
            self.assertFalse((root / "rebuild").exists())
            retained = command + ["--retain-verified-output"]
            subprocess.run(retained, capture_output=True, text=True, check=True)
            verified = root / "rebuild/verified"
            self.assertEqual({p.name for p in sample.glob("*.tar.gz")} | {"models.json", "SHA256SUMS.evidence"},
                             {p.name for p in verified.iterdir()})
            self.assertEqual(valid, (verified / "SHA256SUMS.evidence").read_text())
            for archive in verified.glob("*.tar.gz"):
                self.assertEqual((sample / archive.name).read_bytes(), archive.read_bytes())
            shutil.rmtree(root / "rebuild")
            lock.write_text("0" * 64 + valid[64:])
            rejected = subprocess.run(retained, capture_output=True, text=True, check=False)
            self.assertNotEqual(0, rejected.returncode)
            self.assertIn("models.json", rejected.stdout)
            self.assertFalse((root / "rebuild").exists())
