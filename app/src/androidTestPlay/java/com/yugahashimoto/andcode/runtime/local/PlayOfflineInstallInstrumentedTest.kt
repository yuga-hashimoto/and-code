package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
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
            val abi = Build.SUPPORTED_ABIS.first { it == "arm64-v8a" || it == "x86_64" }
            val directory = File(context.cacheDir, "play-offline-install-test")
            val failureLog = File(context.cacheDir, "play-offline-opencode-failure.log")
            directory.deleteRecursively()
            failureLog.delete()
            var succeeded = false
            try {
                val runtime = LocalRuntimeInstaller(context, directory, abi).install(setOf(LocalAgent.OPEN_CODE))
                assertNotNull(runtime.openCode)
                assertTrue(runtime.openCode!!.isFile)
                assertTrue(File(runtime.rootfs, "usr/bin/git").isFile)
                assertTrue(File(runtime.rootfs, "usr/bin/python3").isFile)
                assertTrue(File(directory, "cache/play-apk-$abi").isDirectory)
                assertFalse(File(directory, "cache/apk").exists())
                val suite = runtime.commandSuite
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
                                "/usr/bin/git --version && /usr/local/bin/opencode --version",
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
                val port = ServerSocket(0).use { it.localPort }
                val isolatedRuntime = runtime.copy(metadata = runtime.metadata.copy(port = port))
                val launcher =
                    LocalRuntimeProcessLauncher(directory, portProbe = { candidate ->
                        runCatching { Socket("127.0.0.1", candidate).use { } }.isSuccess
                    })
                try {
                    val server = launcher.start(isolatedRuntime)
                    val password = LocalServerAuth.password(directory)
                    val authorization = Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
                    repeat(6) {
                        val connection = URL("http://127.0.0.1:$port/global/health").openConnection() as HttpURLConnection
                        connection.connectTimeout = 5000
                        connection.readTimeout = 15000
                        connection.setRequestProperty("Connection", "close")
                        connection.setRequestProperty("Authorization", "Basic $authorization")
                        try {
                            assertEquals(200, connection.responseCode)
                            assertTrue(connection.inputStream.bufferedReader().use { it.readText() }.contains("\"healthy\":true"))
                        } catch (error: java.io.IOException) {
                            // Distinguish Android's HTTP client from a raw request made under the
                            // same app UID. Never include the server password in diagnostics.
                            val rawResult =
                                runCatching {
                                    Socket("127.0.0.1", port).use { socket ->
                                        socket.soTimeout = 5000
                                        socket.getOutputStream().write(
                                            (
                                                "GET /global/health HTTP/1.0\r\n" +
                                                    "Host: 127.0.0.1\r\n" +
                                                    "Authorization: Basic $authorization\r\n\r\n"
                                            ).toByteArray(),
                                        )
                                        socket.getInputStream().bufferedReader().readLine() ?: "empty response"
                                    }
                                }.getOrElse { it.javaClass.simpleName }
                            error.addSuppressed(IllegalStateException("Raw loopback probe: $rawResult; server alive: ${server.isAlive}"))
                            throw error
                        } finally {
                            connection.disconnect()
                        }
                        assertTrue("OpenCode server exited during health checks", server.isAlive)
                        Thread.sleep(5000)
                    }

                    fun request(
                        method: String,
                        path: String,
                        body: String? = null,
                    ): String {
                        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
                        connection.requestMethod = method
                        connection.connectTimeout = 15000
                        connection.readTimeout = 30000
                        connection.setRequestProperty("Authorization", "Basic $authorization")
                        if (body != null) {
                            connection.doOutput = true
                            connection.setRequestProperty("Content-Type", "application/json")
                            connection.outputStream.use { it.write(body.toByteArray()) }
                        }
                        return try {
                            assertEquals("$method $path", 200, connection.responseCode)
                            connection.inputStream.bufferedReader().use { it.readText() }
                        } finally {
                            connection.disconnect()
                        }
                    }
                    val created = JSONObject(request("POST", "/session", "{\"title\":\"Offline test\"}"))
                    val sessionId = created.getString("id")
                    assertEquals(sessionId, JSONObject(request("GET", "/session/$sessionId")).getString("id"))
                    assertEquals("true", request("DELETE", "/session/$sessionId").trim())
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
