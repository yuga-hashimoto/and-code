#!/usr/bin/env python3
"""Create a small debuggable ARM32 probe APK from the verified Play launcher files."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile

ABI = "arm64-v8a"
LIBRARIES = (
    "libopencode_android_proot.so",
    "libopencode_android_proot_loader.so",
    "libopencode_android_proot_loader32.so",
    "libandroid-shmem.so",
    "libtalloc.so",
)
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.yugahashimoto.andcode.play" android:versionCode="1">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="28" />
    <application android:debuggable="true" android:hasCode="false"
        android:extractNativeLibs="true" android:label="AndCode ARM loader probe" />
</manifest>
"""


def locked_libraries(apk, lock):
    """Return exactly the PRoot closure from the real app; refuse changed or ambiguous entries."""
    expected = lock["nativeLibraries"][ABI]
    with ZipFile(apk) as source:
        for name in LIBRARIES:
            member = f"lib/{ABI}/{name}"
            if source.namelist().count(member) != 1:
                raise ValueError(f"Missing or duplicate {member} in the Play app")
            data = source.read(member)
            if hashlib.sha256(data).hexdigest() != expected[name]["sha256"]:
                raise ValueError(f"Play app hash mismatch: {member}")
            yield member, data


def build(apk, output, lock, build_tools, android_jar):
    files = dict(locked_libraries(apk, lock))
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists():
        raise ValueError(f"Refusing to overwrite {output}")
    with TemporaryDirectory() as directory:
        root = Path(directory)
        manifest = root / "AndroidManifest.xml"
        manifest.write_text(MANIFEST, encoding="utf-8")
        unsigned = root / "unsigned.apk"
        aligned = root / "aligned.apk"
        keystore = root / "probe.p12"
        subprocess.run([build_tools / "aapt2", "link", "-o", unsigned, "--manifest", manifest, "-I", android_jar], check=True)
        with ZipFile(unsigned, "a", compression=ZIP_DEFLATED) as archive:
            for name, data in files.items():
                archive.writestr(name, data)
        subprocess.run([build_tools / "zipalign", "4", unsigned, aligned], check=True)
        # This disposable key is not an upload credential and is removed with the temporary directory.
        subprocess.run(
            ["keytool", "-genkeypair", "-alias", "probe", "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "2", "-dname", "CN=AndCode ARM loader test", "-keystore", keystore,
             "-storetype", "PKCS12", "-storepass", "android", "-noprompt"],
            check=True,
        )
        signed = root / "signed.apk"
        subprocess.run(
            [build_tools / "apksigner", "sign", "--ks", keystore, "--ks-pass", "pass:android",
             "--out", signed, aligned],
            check=True,
        )
        subprocess.run([build_tools / "apksigner", "verify", "--min-sdk-version", "26", signed], check=True)
        if dict(locked_libraries(signed, lock)) != files:
            raise ValueError("Probe APK changed the shipped launcher bytes")
        with output.open("xb") as target:
            target.write(signed.read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("apk", "output", "lock", "build-tools", "android-jar"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    args = parser.parse_args()
    build(args.apk, args.output, json.loads(args.lock.read_text()), args.build_tools, args.android_jar)


if __name__ == "__main__":
    main()
