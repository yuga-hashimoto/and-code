from copy import deepcopy
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "prepare_play_opencode_sources", Path(__file__).resolve().parents[1] / "prepare_play_opencode_sources.py",
)
sources = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sources)


class PreparePlayOpenCodeSourcesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.repo = self.root / "webkit.git"
        self.repo.mkdir()
        self.git("init", "-q")
        (self.repo / "COPYING.LIB").write_text("Fixture license")
        self.git("add", ".")
        self.git("-c", "user.email=fixture@example.com", "-c", "user.name=Fixture", "commit", "-qm", "source")
        self.lock = {
            "schemaVersion": 1,
            "snapshots": {},
            "webkit": {"repo": "oven-sh/WebKit", "commit": self.git("rev-parse", "HEAD"),
                       "tree": self.git("rev-parse", "HEAD^{tree}")},
        }
        self.snapshot_dir = self.root / "source"
        self.snapshot_dir.mkdir()
        for component, repo in sources.REPOS.items():
            file = self.snapshot_dir / f"{component}.tar.gz"
            file.write_text(f"{component} archive fixture")
            self.lock["snapshots"][component] = {"repo": repo, "commit": "a" * 40, "sha256": sources.digest(file)}
        for recipe in sources.RECIPES:
            target = self.root / recipe
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(recipe)
        self.write_lock(self.lock)

    def git(self, *args):
        return subprocess.check_output(["git", "-C", self.repo, *args], text=True).strip()

    def write_lock(self, lock):
        lock_path = self.root / sources.LOCK
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        lock_path.write_text(json.dumps(lock))

    def test_repository_snapshots_match_the_pinned_build_recipe(self):
        root = Path(__file__).resolve().parents[2]
        lock = json.loads((root / sources.LOCK).read_text())
        recipe = (root / "scripts/build_play_opencode_candidate.sh").read_text()
        for component, variable in (("opencode", "opencode_revision"), ("models", "models_revision")):
            self.assertIn(f"{variable}={lock['snapshots'][component]['commit']}", recipe)
        provenance = (root / "docs/play-store/BUILD_AND_RELEASE.md").read_text()
        self.assertIn(lock["snapshots"]["bun"]["commit"], provenance)
        self.assertIn(lock["webkit"]["commit"], provenance)

    def test_exports_pinned_sources_and_reproducible_manifest_locally(self):
        for dest in ("first", "second"):
            sources.collect(self.root, self.root / dest, self.snapshot_dir, self.repo)
        first = self.root / "first"
        self.assertEqual((first / "SHA256SUMS").read_text(), (self.root / "second/SHA256SUMS").read_text())
        self.assertIn("recipes/runtime_tools/play-opencode/loopback-tls.patch", (first / "SHA256SUMS").read_text())
        for line in (first / "SHA256SUMS").read_text().splitlines():
            digest, name = line.split("  ", 1)
            self.assertEqual(digest, sources.digest(first / name))
        with tarfile.open(first / "upstream/webkit.tar.gz") as archive:
            member = f"WebKit-{self.lock['webkit']['commit']}/COPYING.LIB"
            self.assertEqual(b"Fixture license", archive.extractfile(member).read())

    def test_rejects_wrong_snapshot_and_never_finalizes_output(self):
        (self.snapshot_dir / "opencode.tar.gz").write_text("not pinned")
        output = self.root / "unverified"
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            sources.collect(self.root, output, self.snapshot_dir, self.repo)
        self.assertFalse(output.exists())

    def test_rejects_wrong_webkit_tree(self):
        lock = deepcopy(self.lock)
        lock["webkit"]["tree"] = "0" * 40
        self.write_lock(lock)
        output = self.root / "unverified"
        with self.assertRaisesRegex(ValueError, "pinned commit"):
            sources.collect(self.root, output, self.snapshot_dir, self.repo)
        self.assertFalse(output.exists())

    def test_refuses_untrusted_download_hosts_and_verifies_pinned_bytes(self):
        dest = self.root / "downloaded"
        payload = b"fixture"
        expected = self.root / "expected"
        expected.write_bytes(payload)
        opener = lambda _url, timeout: io.BytesIO(payload)
        with self.assertRaisesRegex(ValueError, "host"):
            sources.download("https://example.org/a", dest, sources.digest(expected), opener)
        sources.download("https://codeload.github.com/test/a", dest, sources.digest(expected), opener)
        self.assertEqual(payload, dest.read_bytes())


if __name__ == "__main__":
    unittest.main()
