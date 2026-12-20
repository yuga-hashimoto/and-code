package com.yugahashimoto.andcode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class RemovalKind { DELETE, ARCHIVE }

/** Null when the removal took effect on at least one runtime, otherwise why it did not. */
internal fun removalFailure(
    kind: RemovalKind,
    results: List<Result<Boolean>>,
): Throwable? {
    if (results.isEmpty()) return null
    val succeeded =
        when (kind) {
            RemovalKind.DELETE -> results.any { it.getOrNull() == true }
            RemovalKind.ARCHIVE -> results.any { it.isSuccess }
        }
    if (succeeded) return null
    return results.firstNotNullOfOrNull { it.exceptionOrNull() }
        ?: IllegalStateException("session removal failed")
}

/**
 * Hides a chat as soon as its delete/archive is requested and only commits after the undo offer
 * ends. A still-running offer is ended by the caller dismissing the previous snackbar, so the older
 * removal commits immediately; two offers never overlap.
 *
 * If the owning scope is cancelled inside the undo window the commit never runs - the safe failure
 * for a torn-down composition is that the chat simply reappears.
 */
internal class DrawerRemovals(
    private val scope: CoroutineScope,
    private val offerUndo: suspend (RemovalKind) -> Boolean,
    private val commit: suspend (String, RemovalKind) -> Unit,
    private val onCommitFailed: (String, RemovalKind, Throwable) -> Unit = { _, _, _ -> },
) {
    private val mutablePending = MutableStateFlow<Set<String>>(emptySet())
    val pending: StateFlow<Set<String>> = mutablePending.asStateFlow()

    fun remove(
        id: String,
        kind: RemovalKind,
    ) {
        if (id in mutablePending.value) return
        mutablePending.update { it + id }

        scope.launch {
            try {
                if (offerUndo(kind)) return@launch
                commit(id, kind)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                onCommitFailed(id, kind, failure)
            } finally {
                // Also runs when the commit fails or is cancelled: the row is allowed back.
                mutablePending.update { it - id }
            }
        }
    }
}

/**
 * The targets a chat should be deleted on: only its owner when the drawer's catalogue knows it,
 * otherwise every target, as before. Asking every runtime is not free: the on-device OpenCode
 * runtime starts a short-lived HTTP server for each delete its ACP server cannot handle, even for a
 * chat that belongs to Claude Code or Codex (issue #811).
 */
internal fun <T> deletionTargets(
    sessionId: String,
    owners: Map<String, String>,
    targets: List<T>,
    targetId: (T) -> String,
): List<T> {
    val owner = owners[sessionId] ?: return targets
    return targets.filter { targetId(it) == owner }.ifEmpty { targets }
}

/**
 * Runs [action] on each session's owning target and returns the ids for which it succeeded.
 *
 * Runtimes work in parallel, but each one handles its chats one at a time, so a batch on the
 * on-device OpenCode runtime never starts several fallback servers at once (issue #811) and
 * archiving never wakes unrelated runtimes for another runtime's chat ID. A failure leaves that
 * chat out of the result instead of failing the batch.
 */
internal suspend fun <T> runOnOwners(
    sessionIds: Collection<String>,
    owners: Map<String, String>,
    targets: List<T>,
    targetId: (T) -> String,
    action: suspend (T, String) -> Boolean,
): Set<String> =
    coroutineScope {
        val plan = sessionIds.distinct().flatMap { id -> deletionTargets(id, owners, targets, targetId).map { it to id } }
        plan
            .groupBy({ it.first }, { it.second })
            .map { (target, ids) ->
                async {
                    ids.filter { id ->
                        try {
                            action(target, id)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
            }.awaitAll()
            .flatten()
            .toSet()
    }

/**
 * Deletes [sessionIds] on their owning targets and returns the ids that were deleted.
 *
 * Across batches and single deletes, the on-device OpenCode runtime also takes its fallback
 * deletes one at a time (issue #811).
 */
internal suspend fun <T> deleteOnOwners(
    sessionIds: Collection<String>,
    owners: Map<String, String>,
    targets: List<T>,
    targetId: (T) -> String,
    delete: suspend (T, String) -> Boolean,
): Set<String> = runOnOwners(sessionIds, owners, targets, targetId, delete)
