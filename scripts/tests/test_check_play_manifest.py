import sys
from pathlib import Path
import unittest
from xml.etree import ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_play_manifest import findings  # noqa: E402


def manifest(content="", app_attrs='android:allowBackup="false"', app_content="", name="com.yugahashimoto.andcode.play", sdk="36"):
    return ET.fromstring(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        f'package="{name}"><uses-sdk android:targetSdkVersion="{sdk}"/>'
        f'{content}<application {app_attrs}>{app_content}</application></manifest>'
    )


class PlayManifestTest(unittest.TestCase):
    def test_accepts_expected_policy_and_harmless_collection_metadata(self):
        root = manifest(app_content='<meta-data android:name="firebase_crashlytics_collection_enabled" android:value="false"/>')
        self.assertEqual(findings(root, False), [])
        self.assertEqual(findings(root, True), [])

    def test_rejects_storage_and_ad_tracking_permission_in_api_specific_nodes(self):
        contents = (
            '<uses-permission-sdk-23 android:name="android.permission.READ_EXTERNAL_STORAGE"/>'
            '<uses-permission android:name="com.google.android.gms.permission.AD_ID"/>'
        )
        errors = findings(manifest(content=contents), True)
        self.assertEqual(len(errors), 2)
        self.assertTrue(any("READ_EXTERNAL_STORAGE" in error for error in errors))
        self.assertTrue(any("AD_ID" in error for error in errors))

    def test_rejects_missing_backup_opt_out_and_legacy_attribute(self):
        self.assertEqual(len(findings(manifest(app_attrs='android:requestLegacyExternalStorage="false"'), False)), 2)

    def test_rejects_firebase_provider_even_when_not_exported(self):
        content = '<provider android:name="com.google.firebase.provider.FirebaseInitProvider" android:exported="false"/>'
        self.assertEqual(findings(manifest(app_content=content), True), ["Play application must not initialize Firebase"])

    def test_debug_tooling_only_allowed_on_debug_manifest(self):
        root = manifest(
            app_attrs='android:allowBackup="false" android:debuggable="true"',
            app_content='<activity-alias android:name=".Alias" android:targetActivity="androidx.compose.ui.tooling.PreviewActivity"/>',
        )
        self.assertEqual(findings(root, False), [])
        self.assertEqual(len(findings(root, True)), 2)

    def test_rejects_non_play_package_and_low_or_unresolved_target(self):
        for sdk in ("34", "@integer/target", ""):
            with self.subTest(sdk=sdk):
                self.assertEqual(len(findings(manifest(name="example", sdk=sdk), True)), 2)

    def test_rejects_missing_application_and_sdk(self):
        root = ET.fromstring('<manifest package="com.yugahashimoto.andcode.play"/>')
        self.assertEqual(len(findings(root, True)), 2)


if __name__ == "__main__":
    unittest.main()
