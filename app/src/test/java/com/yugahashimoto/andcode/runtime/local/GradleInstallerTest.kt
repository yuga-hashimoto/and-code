package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GradleInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val archive get() = File(folder.root, "cache/gradle-1.0-bin.zip")

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `installs an executable Gradle linked from usr local bin and removes the archive`() =
        runTest {
            val bytes = distribution()
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            val rootfs = folder.newFolder("rootfs")
            val installer = installer(bytes)

            installer.installInto(rootfs)

            assertInstalled(rootfs)
            assertFalse(archive.exists())
        }

    @Test
    fun `an overlapping install does not take the archive away`() =
        runBlocking {
            val bytes = distribution()
            repeat(2) { server.enqueue(MockResponse().setBody(Buffer().write(bytes))) }
            val addingTools = folder.newFolder("adding-tools")
            val rebuild = folder.newFolder("rebuild")
            val hasArchive = CountDownLatch(1)
            val rebuildDone = CountDownLatch(1)

            val first =
                async(Dispatchers.IO) {
                    val installer = installer(bytes)
                    installer.withArchive { archive ->
                        hasArchive.countDown()
                        // The time the packages take. The other install must not finish in it.
                        val overtaken = rebuildDone.await(1, TimeUnit.SECONDS)
                        installer.unpackInto(addingTools, archive)
                        overtaken
                    }
                }
            assertTrue(hasArchive.await(10, TimeUnit.SECONDS))
            val second =
                async(Dispatchers.IO) {
                    installer(bytes).installInto(rebuild)
                    rebuildDone.countDown()
                }

            assertFalse(first.await())
            second.await()
            assertInstalled(addingTools)
            assertInstalled(rebuild)
            assertFalse(archive.exists())
        }

    @Test
    fun `a failed install keeps the archive for the next try`() =
        runTest {
            val bytes = distribution()
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            val rootfs = folder.newFolder("rootfs")
            val installer = installer(bytes)

            val failure = runCatching { installer.withArchive { error("Debian failed") } }.exceptionOrNull()

            assertEquals("Debian failed", failure?.message)
            assertTrue(archive.isFile)
            installer.installInto(rootfs)
            assertInstalled(rootfs)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a second run replaces the installed Gradle`() =
        runTest {
            val bytes = distribution()
            repeat(2) { server.enqueue(MockResponse().setBody(Buffer().write(bytes))) }
            val rootfs = folder.newFolder("rootfs")
            val installer = installer(bytes)

            installer.installInto(rootfs)
            val leftOver = File(rootfs, "opt/gradle-1.0/old.txt").apply { writeText("old") }
            File(rootfs, "opt/gradle-1.0/lib/gradle.jar").writeText("changed")
            installer.installInto(rootfs)

            assertInstalled(rootfs)
            assertFalse(leftOver.exists())
            assertEquals("jar", File(rootfs, "opt/gradle-1.0/lib/gradle.jar").readText())
        }

    @Test
    fun `a verified archive in the cache is used without a request`() =
        runTest {
            val bytes = distribution()
            val cached = File(folder.newFolder("cache"), "gradle-1.0-bin.zip").apply { writeBytes(bytes) }

            installer(bytes).withArchive { assertEquals(cached, it) }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `extracting a zip replaces a link and leaves the file behind it unchanged`() {
        val outside = folder.newFile("outside").apply { writeText("untouched") }
        val destination = folder.newFolder("destination")
        val target = File(destination, "gradle-1.0/bin/gradle").apply { parentFile?.mkdirs() }
        Files.createSymbolicLink(target.toPath(), outside.toPath())

        RuntimeArchive.extractZip(distribution().inputStream(), destination)

        assertFalse(Files.isSymbolicLink(target.toPath()))
        assertEquals("#!/bin/sh\n", target.readText())
        assertEquals("untouched", outside.readText())
    }

    @Test
    fun `a wrong checksum installs nothing`() =
        runTest {
            val bytes = distribution()
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            val rootfs = folder.newFolder("rootfs")
            val installer = installer(bytes, sha256 = "0".repeat(64))

            val failure = runCatching { installer.installInto(rootfs) }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException)
            assertTrue(rootfs.list().orEmpty().isEmpty())
        }

    @Test
    fun `an entry that leaves the target folder is rejected`() =
        runTest {
            val bytes = distribution("../../escaped" to "no")
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            val rootfs = folder.newFolder("rootfs")
            val installer = installer(bytes)

            val failure = runCatching { installer.installInto(rootfs) }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException)
            assertFalse(File(rootfs, "escaped").exists())
            assertTrue(File(rootfs, "opt").list().orEmpty().isEmpty())
            assertFalse(File(rootfs, "usr/local/bin/gradle").exists())
        }

    private fun assertInstalled(rootfs: File) {
        val launcher = File(rootfs, "opt/gradle-1.0/bin/gradle")
        val link = File(rootfs, "usr/local/bin/gradle")
        assertTrue(launcher.canExecute())
        assertFalse(Files.readSymbolicLink(link.toPath()).isAbsolute)
        assertEquals(launcher.canonicalPath, link.canonicalPath)
        assertEquals(listOf("gradle-1.0"), File(rootfs, "opt").list().orEmpty().toList())
    }

    private fun installer(
        bytes: ByteArray,
        sha256: String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
    ) = GradleInstaller(
        folder.root,
        VerifiedRuntimeDownloader(OkHttpClient()),
        GradleAsset(
            version = "1.0",
            url = server.url("/gradle-1.0-bin.zip").toString(),
            sha256 = sha256,
            sizeBytes = bytes.size.toLong(),
        ),
    )

    private fun distribution(vararg extra: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            val entries =
                listOf(
                    "gradle-1.0/" to "",
                    "gradle-1.0/bin/" to "",
                    "gradle-1.0/bin/gradle" to "#!/bin/sh\n",
                    "gradle-1.0/lib/" to "",
                    "gradle-1.0/lib/gradle.jar" to "jar",
                ) + extra
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
