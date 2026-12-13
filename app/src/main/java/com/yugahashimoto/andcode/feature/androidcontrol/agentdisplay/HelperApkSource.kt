package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** The helper APK, copied where the guest can see it, with its SHA-256 for the push-if-changed check. */
data class StagedHelper(
    val guestPath: String,
    val sha256: String,
)

/** Seam so the session can be tested without assets or a workspace. */
fun interface HelperApkSource {
    /** @throws IOException when the APK cannot be copied. */
    fun stage(): StagedHelper
}

/**
 * Copies the APK embedded in the app's assets to `<workspace>/.and-code/agent-display/helper.apk`,
 * which the guest sees as [AgentDisplayCommands.GUEST_STAGED_APK]. The guest's `adb` can only read
 * from there; the app's own asset directory is not visible to it.
 *
 * The guest can write the workspace, so it could plant a symlink at any of these names that the host
 * would follow out of the workspace. Links among the staging folders are refused, and the temporary
 * file is always made fresh: a link already at its name is removed, never written through.
 */
internal class AssetHelperApkSource(
    private val workspaceDir: File,
    private val openAsset: () -> InputStream,
) : HelperApkSource {
    override fun stage(): StagedHelper {
        val directory = File(workspaceDir, STAGED_DIRECTORY)
        val target = File(directory, STAGED_NAME)
        // Checked before creating anything too, so a linked `.and-code` cannot make mkdirs build
        // the missing child folder outside the workspace.
        refuseLinkedFolders(directory)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create $directory")
        refuseLinkedFolders(directory)
        val temporary = File(directory, "${target.name}.tmp")
        Files.deleteIfExists(temporary.toPath())
        val sha256 = copyAndHash(temporary)
        if (!temporary.renameTo(target)) throw IOException("cannot rename $temporary to $target")
        return StagedHelper(AgentDisplayCommands.GUEST_STAGED_APK, sha256)
    }

    /** Writes the asset to [destination] and returns its SHA-256 as lowercase hex, read in the same pass. */
    private fun copyAndHash(destination: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        openAsset().use { input ->
            Files.newOutputStream(destination.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                var read = input.read(buffer)
                while (read >= 0) {
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Throws when any folder between the workspace and [directory] is a symlink or something other
     * than a real folder. A folder that does not exist yet passes; mkdirs creates it afterwards.
     */
    private fun refuseLinkedFolders(directory: File) {
        var folder: File? = directory
        while (folder != null && folder != workspaceDir) {
            val path = folder.toPath()
            val linked = Files.isSymbolicLink(path)
            if (linked || (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))) {
                throw IOException("refusing to stage through ${folder.path}")
            }
            folder = folder.parentFile
        }
    }

    companion object {
        const val ASSET_PATH = "agent-display/helper.apk"
        const val STAGED_DIRECTORY = ".and-code/agent-display"
        const val STAGED_NAME = "helper.apk"
        private const val BUFFER_SIZE = 8 * 1024
    }
}
