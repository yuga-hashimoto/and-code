package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import java.io.File
import java.io.IOException
import java.io.InputStream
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
 */
internal class AssetHelperApkSource(
    private val workspaceDir: File,
    private val openAsset: () -> InputStream,
) : HelperApkSource {
    override fun stage(): StagedHelper {
        val directory = File(workspaceDir, STAGED_DIRECTORY)
        val target = File(directory, STAGED_NAME)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create $directory")
        val temporary = File(directory, "${target.name}.tmp")
        val sha256 = copyAndHash(temporary)
        if (!temporary.renameTo(target)) throw IOException("cannot rename $temporary to $target")
        return StagedHelper(AgentDisplayCommands.GUEST_STAGED_APK, sha256)
    }

    /** Writes the asset to [destination] and returns its SHA-256 as lowercase hex, read in the same pass. */
    private fun copyAndHash(destination: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        openAsset().use { input ->
            destination.outputStream().use { output ->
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

    companion object {
        const val ASSET_PATH = "agent-display/helper.apk"
        const val STAGED_DIRECTORY = ".and-code/agent-display"
        const val STAGED_NAME = "helper.apk"
        private const val BUFFER_SIZE = 8 * 1024
    }
}
