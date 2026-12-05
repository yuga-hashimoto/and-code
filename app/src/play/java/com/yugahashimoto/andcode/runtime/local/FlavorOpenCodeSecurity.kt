package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import java.io.File

internal fun flavorOpenCodeSecurity(
    context: Context,
    abi: String,
): LocalOpenCodeSecurity? {
    val manifest = LocalRuntimeManifestReader(context).read()
    if (manifest.openCodeSource != LocalRuntimeManifest.BUNDLED_TLS_SOURCE || abi !in manifest.architectures) return null
    val store = PlayLoopbackIdentityStore(context.noBackupFilesDir)
    val digest = requireNotNull(manifest.architecture(abi).openCodeExecutableSha256)
    return PlayOpenCodeSecurity(store, digest)
}

internal class PlayOpenCodeSecurity(
    private val store: PlayLoopbackIdentityStore,
    executableDigest: String,
) : LocalOpenCodeSecurity {
    private val launch = PlayOpenCodeLaunch(store, executableDigest)
    private var cached: Pair<Int, PlayLoopbackTls>? = null

    override fun prepare(
        rootfs: File,
        port: Int,
    ): LocalOpenCodeSecurity.Launch {
        val result = launch.prepare(rootfs, port)
        synchronized(this) { cached = port to result.transport }
        return LocalOpenCodeSecurity.Launch(result.prootArguments, result.environment) {
            result.transport.respondsToUnauthenticatedHealthProbe(PROBE_TIMEOUT_MILLIS)
        }
    }

    override fun ready(port: Int): Boolean =
        runCatching { transport(port)?.respondsToUnauthenticatedHealthProbe(PROBE_TIMEOUT_MILLIS) == true }.getOrDefault(false)

    override fun endpoint(port: Int): LocalOpenCodeSecurity.Endpoint {
        val transport = requireNotNull(transport(port)) { "Play OpenCode TLS identity is not installed" }
        return LocalOpenCodeSecurity.Endpoint(transport.baseUrl.toString(), transport.client)
    }

    @Synchronized
    private fun transport(port: Int): PlayLoopbackTls? {
        cached?.takeIf { it.first == port }?.let { return it.second }
        return store.load()?.let { identity ->
            PlayLoopbackTls(identity.certificate, port).also { cached = port to it }
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MILLIS = 1000L
    }
}
