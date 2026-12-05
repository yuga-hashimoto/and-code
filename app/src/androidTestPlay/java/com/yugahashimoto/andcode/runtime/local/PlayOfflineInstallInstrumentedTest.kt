package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Run only after the test device's Wi-Fi and mobile data have both been disabled. */
@RunWith(AndroidJUnit4::class)
class PlayOfflineInstallInstrumentedTest {
    @Test
    fun installsAndRunsOpenCodeAndRequiredToolsWithoutNetwork() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            assertEquals("This test requires no active network", null, connectivity.activeNetwork)
            assertEquals("App process must use 16 KB pages", 16384L, Os.sysconf(OsConstants._SC_PAGESIZE))
            val abi = Build.SUPPORTED_ABIS.first { it == "arm64-v8a" || it == "x86_64" }
            val directory = File(context.cacheDir, "play-offline-install-test")
            val failureLog = File(context.cacheDir, "play-offline-opencode-failure.log")
            directory.deleteRecursively()
            failureLog.delete()
            var succeeded = false
            try {
                val installer = LocalRuntimeInstaller(context, directory, abi)
                val installed = installer.install(setOf(LocalAgent.OPEN_CODE))
                val openCode = checkNotNull(installed.openCode)
                val pinnedDigest = RuntimeArchive.sha256(openCode)
                // Model a prior same-version install, ensuring a binary upgrade preserves guest state.
                val preserved = File(installed.rootfs, "root/.andcode-migration-fixture").apply { writeText("keep") }
                openCode.writeText("old binary fixture")
                val runtime = installer.migrateBundledOpenCode(installed)
                assertEquals(pinnedDigest, RuntimeArchive.sha256(checkNotNull(runtime.openCode)))
                assertEquals("keep", preserved.readText())
                assertNotNull(runtime.openCode)
                assertTrue(runtime.openCode!!.isFile)
                assertTrue(File(runtime.rootfs, "usr/bin/git").isFile)
                assertTrue(File(runtime.rootfs, "usr/bin/python3").isFile)
                assertTrue(File(directory, "cache/play-apk-$abi").isDirectory)
                assertFalse(File(directory, "cache/apk").exists())
                val suite = runtime.commandSuite
                if (abi == "x86_64") {
                    assertNotNull("16 KB x86_64 must use the packaged QEMU", suite.qemu)
                    assertEquals("libandqemu.so", suite.qemu!!.name)
                    assertTrue(suite.qemu!!.isFile && suite.qemu!!.canExecute())
                    assertEquals("1", suite.environment()["PROOT_FORCE_FOREIGN_BINARY"])
                }
                val process =
                    ProcessBuilder(
                        suite.launcherArguments() +
                            listOf(
                                "--kill-on-exit",
                                "--link2symlink",
                                "-0",
                                "-r",
                                runtime.rootfs.absolutePath,
                                "-b",
                                "/dev",
                                "-b",
                                "/proc",
                                "-w",
                                "/root",
                                "/bin/sh",
                                "-c",
                                "/usr/bin/git --version && /usr/local/bin/opencode --version && " +
                                    "/usr/bin/python3 -c 'import json,zlib,subprocess; " +
                                    "assert json.loads(zlib.decompress(zlib.compress(b\"{\\\"ok\\\":true}\")))[\"ok\"]; " +
                                    "subprocess.run([\"/usr/bin/git\",\"--version\"],check=True); print(\"python-child-exec-ok\")'",
                            ),
                    ).redirectErrorStream(true).apply {
                        environment().putAll(suite.environment())
                        environment()["PROOT_TMP_DIR"] = File(directory, "proot-tmp").absolutePath
                    }.start()
                assertTrue("Runtime version commands timed out", process.waitFor(60, TimeUnit.SECONDS))
                val output = process.inputStream.bufferedReader().readText()
                assertEquals(output, 0, process.exitValue())
                assertTrue(output, output.contains("git version"))
                assertTrue(output, output.contains("1.19.6"))
                assertTrue(output, output.contains("python-child-exec-ok"))
                val port = ServerSocket(0).use { it.localPort }
                val isolatedRuntime = runtime.copy(metadata = runtime.metadata.copy(port = port))
                val password = LocalServerAuth.password(directory)
                val authorization = Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
                val security = requireNotNull(flavorOpenCodeSecurity(context, abi))
                val portProbe: (Int) -> Boolean = { candidate ->
                    runCatching { Socket("127.0.0.1", candidate).use { } }.isSuccess
                }
                val launcher = LocalRuntimeProcessLauncher(directory, portProbe = portProbe, openCodeSecurity = security)
                try {
                    ServerSocket(0).use { foreign ->
                        foreign.soTimeout = 3000
                        val occupied = runtime.copy(metadata = runtime.metadata.copy(port = foreign.localPort))
                        assertThrows(IllegalStateException::class.java) { launcher.start(occupied) }
                        foreign.accept().use { connection ->
                            connection.soTimeout = 3000
                            assertEquals(-1, connection.getInputStream().read())
                        }
                        assertFalse(foreign.isClosed)
                    }
                    val server = launcher.start(isolatedRuntime)
                    assertTrue("Bundled OpenCode must prove its TLS identity before auth", security.ready(port))
                    val endpoint = security.endpoint(port)
                    val client = endpoint.client
                    val backend = LocalOpenCodeBackend(portProvider = { port }, passwordProvider = { password }, security = security)
                    assertTrue(backend.health().healthy)
                    val baseUrl = endpoint.baseUrl.trimEnd('/')

                    fun request(
                        method: String,
                        path: String,
                        body: String? = null,
                    ): String {
                        val requestBody = body?.toRequestBody("application/json".toMediaType())
                        val request =
                            Request.Builder().url("$baseUrl$path")
                                .header("Authorization", "Basic $authorization")
                                .method(method, requestBody).build()
                        return client.newCall(request).execute().use { response ->
                            assertEquals("$method $path", 200, response.code)
                            response.body?.string().orEmpty()
                        }
                    }
                    repeat(6) {
                        val health = request("GET", "/global/health")
                        assertTrue(health.contains("\"healthy\":true"))
                        assertTrue("OpenCode server exited during health checks", server.isAlive)
                        Thread.sleep(5000)
                    }

                    val created = JSONObject(request("POST", "/session", "{\"title\":\"Offline test\"}"))
                    val sessionId = created.getString("id")
                    assertEquals(sessionId, JSONObject(request("GET", "/session/$sessionId")).getString("id"))
                    assertEquals("true", request("DELETE", "/session/$sessionId").trim())
                    val streamCall =
                        client.newCall(
                            Request.Builder().url("$baseUrl/global/event")
                                .header("Authorization", "Basic $authorization").build(),
                        )
                    streamCall.timeout().timeout(10, TimeUnit.SECONDS)
                    streamCall.execute().use { response ->
                        assertEquals(200, response.code)
                        val source = requireNotNull(response.body).source()
                        val event = generateSequence { source.readUtf8Line() }.take(12).first { it.startsWith("data:") }
                        assertTrue(event, event.contains("server.connected"))
                    }
                } finally {
                    launcher.stop()
                }
                assertEquals("Network must remain disconnected", null, connectivity.activeNetwork)
                succeeded = true
            } finally {
                if (!succeeded) {
                    val log = File(directory, "logs/opencode-local.log")
                    if (log.isFile) log.copyTo(failureLog, overwrite = true)
                }
                directory.deleteRecursively()
            }
        }
}
