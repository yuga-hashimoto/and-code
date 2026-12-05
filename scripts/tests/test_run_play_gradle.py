from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "run_play_gradle.sh"
KSP = "- Plugin Repositories (could not resolve plugin artifact 'com.google.devtools.ksp:symbol-processing-gradle-plugin:2.0.21-1.0.28')"


class RunPlayGradleTest(unittest.TestCase):
    def run_wrapper(self, first_message, first_status, retry_status=0):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            wrapper = root / "scripts" / SCRIPT.name
            shutil.copyfile(SCRIPT, wrapper)
            (root / "first_message").write_text(first_message + "\n")
            gradle = root / "gradlew"
            gradle.write_text(
                "#!/usr/bin/env bash\n"
                "echo \"$*\" >> calls\n"
                f"if [[ \"$*\" == *--refresh-dependencies* ]]; then exit {retry_status}; fi\n"
                f"cat first_message >&2\nexit {first_status}\n"
            )
            gradle.chmod(0o700)
            result = subprocess.run(
                ["bash", wrapper, ":app:assemblePlayDebug", ":app:testPlayDebugUnitTest"],
                cwd=root, capture_output=True, text=True, check=False,
            )
            return result, (root / "calls").read_text().splitlines()

    def test_success_runs_once(self):
        result, calls = self.run_wrapper("BUILD SUCCESSFUL", 0)
        self.assertEqual(0, result.returncode)
        self.assertEqual(1, len(calls))

    def test_retries_resolution_once_with_exact_tasks(self):
        result, calls = self.run_wrapper(KSP, 1)
        self.assertEqual(0, result.returncode)
        self.assertEqual([
            "--console=plain :app:assemblePlayDebug :app:testPlayDebugUnitTest",
            "--console=plain --refresh-dependencies :app:assemblePlayDebug :app:testPlayDebugUnitTest",
        ], calls)

    def test_never_retries_real_task_failures_or_unrelated_resolution(self):
        for message in ("> Task :app:testPlayDebugUnitTest FAILED\n" + KSP, "Could not resolve an unrelated plugin"):
            result, calls = self.run_wrapper(message, 3)
            self.assertEqual(3, result.returncode)
            self.assertEqual(1, len(calls))

    def test_failure_after_retry_still_fails(self):
        result, calls = self.run_wrapper(KSP, 1, 5)
        self.assertEqual(5, result.returncode)
        self.assertEqual(2, len(calls))
