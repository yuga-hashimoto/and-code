package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The Files view's share, save and delete (#605) for an agent whose workspace is a real folder on
 * this device. Claude Code, Codex and Antigravity all read that folder through [deviceFiles], so the
 * actions are written once here instead of in each target.
 */
interface DeviceWorkspaceFileActions : OpenCodeBackend {
    val deviceFiles: ClaudeWorkspaceFiles

    override suspend fun localFile(
        directory: String,
        path: String,
    ): File? = withContext(Dispatchers.IO) { deviceFiles.localFile(directory, path) }

    override suspend fun localDirectory(directory: String): File? =
        withContext(Dispatchers.IO) { deviceFiles.localDirectory(directory) }

    override suspend fun deleteFile(
        directory: String,
        path: String,
    ) = withContext(Dispatchers.IO) { deviceFiles.delete(directory, path) }
}
