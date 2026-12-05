import hashlib
from io import BytesIO
import sys
import unittest
from pathlib import Path
from zipfile import ZipFile
import warnings

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from prepare_play_arm32_probe_apk import ABI, LIBRARIES, locked_libraries


class ProbeApkTest(unittest.TestCase):
    def fixture(self, skip=None, replace=None, duplicate=None):
        data = BytesIO()
        by_name = {}
        with ZipFile(data, "w") as apk:
            for name in LIBRARIES:
                expected = name.encode()
                by_name[name] = {"sha256": hashlib.sha256(expected).hexdigest()}
                if name == skip:
                    continue
                entry = f"lib/{ABI}/{name}"
                apk.writestr(entry, b"changed" if name == replace else expected)
                if name == duplicate:
                    with warnings.catch_warnings():
                        warnings.simplefilter("ignore", UserWarning)
                        apk.writestr(entry, expected)
            apk.writestr("assets/play-runtime/large", b"not needed for the loader comparison")
        return data, {"nativeLibraries": {ABI: by_name}}

    def test_keeps_only_exact_shipped_loader_closure(self):
        data, lock = self.fixture()
        self.assertEqual(
            {f"lib/{ABI}/{name}": name.encode() for name in LIBRARIES},
            dict(locked_libraries(data, lock)),
        )

    def test_rejects_missing_changed_and_duplicated_bins(self):
        for failure in ("skip", "replace", "duplicate"):
            with self.subTest(failure=failure):
                data, lock = self.fixture(**{failure: LIBRARIES[0]})
                with self.assertRaises(ValueError):
                    dict(locked_libraries(data, lock))


if __name__ == "__main__":
    unittest.main()
