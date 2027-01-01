package com.yugahashimoto.andcode.data.settings

/**
 * Backup models (#1081): an ordered list per runtime of the models a reply is sent to again when
 * the chosen model stops on a rate limit or quota error. Each entry is stored as
 * `runtimeId|providerId/modelId`, so one list holds every runtime and a model listed for one
 * runtime is never tried on another.
 */
data class BackupModel(
    val providerId: String,
    val modelId: String,
) {
    /** `providerId/modelId`, the key the chat's favourites and recents use for a model. */
    val key: String get() = "$providerId/$modelId"
}

fun backupModelKey(
    runtimeId: String,
    providerId: String,
    modelId: String,
): String = "$runtimeId$RUNTIME_SEPARATOR$providerId/$modelId"

/** Appends [key] when it is not in [keys], otherwise removes it; the order of the rest is kept. */
fun toggledBackupModels(
    keys: List<String>,
    key: String,
): List<String> = if (key in keys) keys - key else keys + key

/** The backup models listed for [runtimeId], in the order they are tried. */
fun backupModelsFor(
    runtimeId: String,
    keys: List<String>,
): List<BackupModel> =
    keys.mapNotNull { entry ->
        val runtime = entry.substringBefore(RUNTIME_SEPARATOR, missingDelimiterValue = "")
        val model = entry.substringAfter(RUNTIME_SEPARATOR, missingDelimiterValue = "")
        val providerId = model.substringBefore('/', missingDelimiterValue = "")
        val modelId = model.substringAfter('/', missingDelimiterValue = "")
        BackupModel(providerId, modelId).takeIf { runtime == runtimeId && providerId.isNotEmpty() && modelId.isNotEmpty() }
    }

/**
 * The first backup model for [runtimeId] that has not been tried for this request and that the
 * runtime still offers, or null when the list is used up. [tried] holds `providerId/modelId` keys.
 */
fun nextBackupModel(
    runtimeId: String,
    keys: List<String>,
    tried: Set<String>,
    isAvailable: (BackupModel) -> Boolean,
): BackupModel? = backupModelsFor(runtimeId, keys).firstOrNull { it.key !in tried && isAvailable(it) }

private const val RUNTIME_SEPARATOR = '|'
