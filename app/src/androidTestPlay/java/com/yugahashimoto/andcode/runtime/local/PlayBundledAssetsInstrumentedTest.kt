package com.yugahashimoto.andcode.runtime.local

import android.Manifest
import android.content.pm.PackageManager
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.core.storage.DeviceStorageAccess
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class PlayBundledAssetsInstrumentedTest {
    @Test
    fun localTlsIdentityPersistsPrivatelyOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "tls-test-").toFile()
        try {
            val identity = PlayLoopbackIdentityStore(directory).getOrCreate()
            val reopened = checkNotNull(PlayLoopbackIdentityStore(directory).load())
            assertEquals(identity.certificate, reopened.certificate)
            assertEquals(identity.privateKeyFile, reopened.privateKeyFile)
            assertEquals(0, Os.stat(identity.privateKeyFile.absolutePath).st_mode and GROUP_OR_OTHER_PERMISSIONS)
            assertTrue(PlayLoopbackTls(identity.certificate, LOOPBACK_TEST_PORT).baseUrl.isHttps)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    @Suppress("DEPRECATION") // The int flags overload also runs below API 33.
    fun playDoesNotRequestOrMountBroadStorage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pkg = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val broadStorage =
            setOf(
                Manifest.permission.MANAGE_EXTERNAL_STORAGE,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            )
        assertTrue(pkg.requestedPermissions.orEmpty().none { it in broadStorage })
        assertFalse(DeviceStorageAccess(context).isGranted())
        assertEquals(DeviceStorage.Mounts.None, DeviceStorage.mounts())
    }

    @Test
    fun bundledArchivesAreAvailableUncompressedAndMatchTheManifest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manifest = LocalRuntimeManifestReader(context).read()
        val apkCacheHashes =
            context.assets.open("play-runtime/apk-cache-hashes.json").bufferedReader().use { JSONObject(it.readText()) }
        val notices = context.assets.open("legal/oss_licenses.md").bufferedReader().use { it.readText() }
        assertTrue(notices.contains("Bun 1.4.4 and JavaScriptCore"))
        assertTrue(notices.contains("GNU LIBRARY GENERAL PUBLIC LICENSE"))
        assertTrue(notices.contains("Version 2.1, February 1999"))
        for (abi in listOf("arm64-v8a", "x86_64")) {
            val architecture = manifest.architecture(abi)
            for (
            (name, expected) in
            listOf(
                "alpine" to architecture.alpineSha256,
                "opencode" to architecture.openCodeSha256,
                "apk-cache" to apkCacheHashes.getString(abi),
            )
            ) {
                val path = "play-runtime/$abi/$name.tgz"
                context.assets.openFd(path).use { assertTrue(it.length > 0) }
                val digest = MessageDigest.getInstance("SHA-256")
                context.assets.open(path).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                assertEquals(expected, digest.digest().joinToString("") { "%02x".format(it) })
            }
        }
    }

    private companion object {
        // The low six mode bits cover all read, write and execute bits for group/other.
        const val GROUP_OR_OTHER_PERMISSIONS = 63
        const val LOOPBACK_TEST_PORT = 4107
    }
}
