package com.yugahashimoto.andcode.runtime.local

import okhttp3.OkHttpClient
import java.io.File

/** One policy for startup, readiness, and API calls. Null means the legacy transport. */
interface LocalOpenCodeSecurity {
    data class Endpoint(
        val baseUrl: String,
        val client: OkHttpClient,
    )

    data class Launch(
        val prootArguments: List<String>,
        val environment: Map<String, String>,
        val ready: () -> Boolean,
    )

    fun prepare(
        rootfs: File,
        port: Int,
    ): Launch

    fun ready(port: Int): Boolean

    fun endpoint(port: Int): Endpoint
}
