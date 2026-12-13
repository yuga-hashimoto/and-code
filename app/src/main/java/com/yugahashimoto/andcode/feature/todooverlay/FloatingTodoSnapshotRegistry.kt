package com.yugahashimoto.andcode.feature.todooverlay

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Holds every chat's latest floating-todo snapshot under the key that chat published with. Chats
 * publish from different threads, so the map is only ever replaced through [MutableStateFlow.update].
 */
internal class FloatingTodoSnapshotRegistry {
    private data class Entry(val sequence: Long, val snapshot: FloatingTodoChatSnapshot)

    private val nextSequence = AtomicLong()
    private val entries = MutableStateFlow<Map<String, Entry>>(emptyMap())

    val current: Flow<FloatingTodoChatSnapshot?> =
        entries
            .map { byKey -> byKey.values.filter { it.snapshot.isRunning }.maxByOrNull { it.sequence }?.snapshot }
            .distinctUntilChanged()

    fun publish(
        key: String,
        snapshot: FloatingTodoChatSnapshot,
    ) {
        val entry = Entry(nextSequence.incrementAndGet(), snapshot)
        entries.update { it + (key to entry) }
    }

    fun clear(key: String) {
        entries.update { it - key }
    }

    fun dismiss(entryId: String) {
        entries.update { byKey ->
            byKey.mapValues { (_, entry) ->
                if (entry.snapshot.entryId == entryId) {
                    entry.copy(snapshot = entry.snapshot.copy(dismissedTodoBarId = entryId))
                } else {
                    entry
                }
            }
        }
    }
}
