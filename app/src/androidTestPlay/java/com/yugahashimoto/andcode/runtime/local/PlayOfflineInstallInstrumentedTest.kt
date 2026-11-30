package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
                val runtime = LocalRuntimeInstaller(context, directory, abi).install(setOf(LocalAgent.OPEN_CODE))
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
                val useTcpReadiness = InstrumentationRegistry.getArguments().getString("playReadiness") == "tcp"
                val portProbe: (Int) -> Boolean = { candidate ->
                    runCatching { Socket("127.0.0.1", candidate).use { } }.isSuccess
                }
                val launcher =
                    if (useTcpReadiness) {
                        LocalRuntimeProcessLauncher(directory, portProbe = portProbe, startupHealthProbe = null)
                    } else {
                        LocalRuntimeProcessLauncher(directory, portProbe = portProbe)
                    }
                try {
                    val server = launcher.start(isolatedRuntime)
                    // Use the same OkHttp settings as the app. A socket accepting connections
                    // alone does not prove that OpenCode can answer application requests.
                    var safeRequestHeaders = "not sent"
                    val client =
                        OpenCodeApiClient.defaultHttpClient().newBuilder().addNetworkInterceptor { chain ->
                            val headers = chain.request().headers
                            safeRequestHeaders =
                                listOf("Host", "Connection", "Accept-Encoding", "User-Agent")
                                    .joinToString { key -> "$key=${headers[key]}" }
                            chain.proceed(chain.request())
                        }.build()

                    fun request(
                        method: String,
                        path: String,
                        body: String? = null,
                    ): String {
                        val requestBody = body?.toRequestBody("application/json".toMediaType())
                        val request =
                            Request.Builder().url("http://127.0.0.1:$port$path")
                                .header("Authorization", "Basic $authorization")
                                .method(method, requestBody).build()
                        return client.newCall(request).execute().use { response ->
                            assertEquals("$method $path", 200, response.code)
                            response.body?.string().orEmpty()
                        }
                    }
                    repeat(6) { iteration ->
                        val health =
                            try {
                                request("GET", "/global/health")
                            } catch (error: java.io.IOException) {
                                // Report only status lines and exception types; never log auth data.
                                val probes =
                                    listOf("HTTP/1.0", "HTTP/1.1", "HTTP/1.1+gzip").map { variant ->
                                        val result =
                                            runCatching {
                                                Socket("127.0.0.1", port).use { socket ->
                                                    socket.soTimeout = 5000
                                                    val version = variant.substringBefore('+')
                                                    val gzip = if (variant.endsWith("+gzip")) "Accept-Encoding: gzip\r\n" else ""
                                                    val headers =
                                                        "GET /global/health $version\r\n" +
                                                            "Host: 127.0.0.1:$port\r\n" +
                                                            "Authorization: Basic $authorization\r\n" +
                                                            "Connection: close\r\n" + gzip + "\r\n"
                                                    socket.getOutputStream().write(headers.toByteArray())
                                                    socket.getInputStream().bufferedReader().readLine() ?: "empty response"
                                                }
                                            }.getOrElse { it.javaClass.simpleName }
                                        "$variant=$result"
                                    }
                                val retry =
                                    runCatching {
                                        val retryClient =
                                            OpenCodeApiClient.defaultHttpClient().newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
                                        val retryRequest =
                                            Request.Builder().url("http://127.0.0.1:$port/global/health")
                                                .header("Authorization", "Basic $authorization").build()
                                        retryClient.newCall(retryRequest).execute().use { it.code.toString() }
                                    }.getOrElse { it.javaClass.simpleName }
                                error.addSuppressed(
                                    IllegalStateException(
                                        "Health #${iteration + 1}; raw probes: ${probes.joinToString()}; " +
                                            "fresh OkHttp: $retry; headers: $safeRequestHeaders; server alive: ${server.isAlive}",
                                    ),
                                )
                                throw error
                            }
                        assertTrue(health.contains("\"healthy\":true"))
                        assertTrue("OpenCode server exited during health checks", server.isAlive)
                        Thread.sleep(5000)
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
