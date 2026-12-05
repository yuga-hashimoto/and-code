package com.yugahashimoto.andcode.feature.workspace

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

internal fun <T> Flow<T>.withDiscoveryLease(acquire: () -> (() -> Unit)?): Flow<T> =
    flow {
        val release = acquire()
        try {
            emitAll(this@withDiscoveryLease)
        } finally {
            release?.invoke()
        }
    }
