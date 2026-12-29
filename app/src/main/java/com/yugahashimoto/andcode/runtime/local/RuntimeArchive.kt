package com.yugahashimoto.andcode.runtime.local

import android.system.Os
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

object RuntimeArchive {
    /** Extracts the data member of a Debian .deb without invoking a guest package manager. */
    fun extractDebianPackage(
        input: InputStream,
        destination: File,
    ) {
        ArArchiveInputStream(BufferedInputStream(input)).use { ar ->
            var entry = ar.nextArEntry
            while (entry != null) {
                if (entry.name == "data.tar.xz") {
                    XZCompressorInputStream(BufferedInputStream(ar)).use { xz ->
                        extractTar(xz, destination)
                    }
                    return
                }
                entry = ar.nextArEntry
            }
        }
        error("Debian package does not contain data.tar.xz")
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(
        file: File,
        expected: String,
    ) {
        val actual = sha256(file)
        require(actual.equals(expected, ignoreCase = true)) {
            "SHA-256 mismatch for ${file.name}: expected $expected, got $actual"
        }
    }

    fun extractTarGz(
        input: InputStream,
        destination: File,
    ) {
        GzipCompressorInputStream(input.buffered()).use { gzip ->
            extractTar(gzip, destination)
        }
    }

    /** Extracts files and folders. Zip has no portable permissions, so the caller sets what must be executable. */
    fun extractZip(
        input: InputStream,
        destination: File,
    ) {
        destination.mkdirs()
        val canonicalRoot = destination.canonicalFile
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                extractZipEntry(zip, entry, canonicalRoot)
                entry = zip.nextEntry
            }
        }
    }

    private fun extractZipEntry(
        zip: ZipInputStream,
        entry: ZipEntry,
        root: File,
    ) {
        val target = placeOf(entry.name, root, canBeRoot = entry.isDirectory)
        if (entry.isDirectory) {
            target.mkdirs()
            return
        }
        target.parentFile?.mkdirs()
        // A link can already be here, and writing would go through it.
        target.delete()
        target.outputStream().buffered().use { output -> zip.copyTo(output) }
    }

    /**
     * The file with one of [names] in an archive that was unpacked in [folder]. Links that lead out of [folder] are passed over,
     * and so are all links to folders, because they can go round in circles.
     */
    fun find(
        folder: File,
        vararg names: String,
    ): File? {
        val inside = folder.canonicalPath + File.separator
        return folder.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            .firstOrNull { it.isFile && it.name in names && it.canonicalPath.startsWith(inside) }
    }

    private fun extractTar(
        input: InputStream,
        destination: File,
    ) {
        destination.mkdirs()
        val canonicalRoot = destination.canonicalFile
        val links = linkedMapOf<File, String>()
        TarArchiveInputStream(input).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                val target = placeOf(entry.name, canonicalRoot, canBeRoot = entry.isDirectory)
                when {
                    entry.isDirectory -> target.mkdirs()
                    entry.isSymbolicLink -> {
                        target.parentFile?.mkdirs()
                        target.delete()
                        links[target] = entry.linkName
                    }
                    entry.isLink -> {
                        val source = File(destination, entry.linkName).canonicalFile
                        require(source.path.startsWith(canonicalRoot.path + File.separator)) {
                            "Archive hard link escapes destination: ${entry.linkName}"
                        }
                        target.parentFile?.mkdirs()
                        target.delete()
                        // App-private filesystems frequently reject hardlinks even though
                        // ordinary file creation is allowed. A byte-for-byte copy preserves
                        // the rootfs semantics and keeps OCI/Debian layers installable.
                        runCatching { Os.link(source.absolutePath, target.absolutePath) }
                            .onFailure {
                                source.inputStream().buffered().use { input ->
                                    target.outputStream().buffered().use { output -> input.copyTo(output) }
                                }
                            }
                    }
                    entry.isFile -> {
                        target.parentFile?.mkdirs()
                        // An earlier archive may have left a link here, and writing would go through it.
                        target.delete()
                        target.outputStream().buffered().use { output -> tar.copyTo(output) }
                        val executable = entry.mode and 0b001_001_001 != 0
                        target.setReadable(true, false)
                        target.setWritable(true, true)
                        if (executable) target.setExecutable(true, false)
                    }
                }
                entry = tar.nextEntry
            }
        }
        // Links are made last, so that nothing in the archive is written through one of them. Each keeps its text from the
        // archive, also when it is absolute: it is meant for the guest, where the rootfs is "/", and Debian's
        // update-alternatives takes a link that reads differently for one the user has changed.
        links.forEach { (target, text) ->
            // A link that was made just now can stand where this one's folder was.
            require(target.parentFile?.canonicalFile == target.parentFile) { "Archive link is behind another link: ${target.name}" }
            val link = target.toPath()
            // A later entry of the same name has taken its place.
            if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, Paths.get(text))
        }
    }

    /**
     * Where the archive entry [name] belongs below [root]. Links in the folders above it are followed, but not a link in its
     * own place. That one is replaced: resolving it as well would replace the file it points to, by a link to itself if the
     * entry is the same link again. Only a folder [canBeRoot].
     */
    private fun placeOf(
        name: String,
        root: File,
        canBeRoot: Boolean,
    ): File {
        val named = File(root, name).normalize()
        if (canBeRoot && named == root) return root
        val folder = named.parentFile?.canonicalPath
        require(folder != null && (folder == root.path || folder.startsWith(root.path + File.separator))) {
            "Archive entry escapes destination: $name"
        }
        return File(folder, named.name)
    }
}
