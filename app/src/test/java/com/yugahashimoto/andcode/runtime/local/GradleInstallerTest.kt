package com.yugahashimoto.andcode.runtime.local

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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GradleInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var server: MockWebServer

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

            val archive = installer.download()
            installer.unpackInto(rootfs, archive)

            assertInstalled(rootfs)
            assertFalse(archive.exists())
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

            assertEquals(cached, installer(bytes).download())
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

            val failure = runCatching { installer.unpackInto(rootfs, installer.download()) }.exceptionOrNull()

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

            val archive = installer.download()
            val failure = runCatching { installer.unpackInto(rootfs, archive) }.exceptionOrNull()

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
