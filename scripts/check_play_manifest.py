#!/usr/bin/env python3
"""Check the permissions and release configuration in a decoded Play manifest."""

import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
PLAY_PACKAGE = "com.yugahashimoto.andcode.play"
FORBIDDEN_PERMISSIONS = {
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "com.google.android.gms.permission.AD_ID",
}
RELEASE_TOOLING_ACTIVITIES = {
    "androidx.activity.ComponentActivity",
    "androidx.compose.ui.tooling.PreviewActivity",
}


def findings(root, release):
    errors = []
    if root.tag != "manifest" or root.get("package") != PLAY_PACKAGE:
        errors.append(f"Expected Play application ID {PLAY_PACKAGE}")
    sdk = root.find("uses-sdk")
    target = sdk.get(ANDROID + "targetSdkVersion", "") if sdk is not None else ""
    if not (target.isascii() and target.isdecimal() and int(target) >= 36):
        errors.append("Expected Play targetSdkVersion >= 36")
    permissions = {
        node.get(ANDROID + "name") for node in root
        if node.tag == "uses-permission" or node.tag.startswith("uses-permission-sdk-")
    }
    for name in sorted(permissions & FORBIDDEN_PERMISSIONS):
        errors.append(f"Unexpected Play permission: {name}")
    app = root.find("application")
    if app is None:
        return errors + ["Play manifest has no application element"]
    if app.get(ANDROID + "allowBackup") != "false":
        errors.append("Play application must explicitly disallow backup")
    if ANDROID + "requestLegacyExternalStorage" in app.attrib:
        errors.append("Play application must not declare requestLegacyExternalStorage")
    if any(p.get(ANDROID + "name") == "com.google.firebase.provider.FirebaseInitProvider" for p in app.findall("provider")):
        errors.append("Play application must not initialize Firebase")
    if release:
        if app.get(ANDROID + "debuggable") not in (None, "false"):
            errors.append("Play release application must not be debuggable")
        for component in app.findall("activity") + app.findall("activity-alias"):
            if any(component.get(ANDROID + field) in RELEASE_TOOLING_ACTIVITIES for field in ("name", "targetActivity")):
                errors.append("Debug tooling activity packaged in the Play release")
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args()
    try:
        errors = findings(ET.parse(args.manifest).getroot(), args.release)
    except (OSError, ET.ParseError) as exc:
        parser.exit(1, f"Cannot read Play manifest: {exc}\n")
    if errors:
        parser.exit(1, "\n".join(errors) + "\n")
    print("Play release bundle manifest passed" if args.release else "Play debug manifest passed")


if __name__ == "__main__":
    main()
