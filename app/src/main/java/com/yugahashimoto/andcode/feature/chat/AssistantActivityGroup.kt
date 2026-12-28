package com.yugahashimoto.andcode.feature.chat

/**
 * A single row of the chat timeline: a user bubble, assistant body text, or a collapsed run of
 * reasoning/tool/patch parts that the user can expand to inspect.
 *
 * Ids are namespaced by kind so they stay unique as `LazyColumn` keys across the whole transcript;
 * [groupConversationTimeline] additionally suffixes any id the transcript repeats, so a stored
 * transcript that contains the same id twice can never crash the list.
 */
sealed interface TimelineEntry {
    val id: String

    data class UserMessage(
        override val id: String,
        val message: ChatMessage,
    ) : TimelineEntry

    data class Body(
        override val id: String,
        val messageId: String,
        val part: ChatPart.Text,
        /** The text of this row: all of [part], or one of its [replySections]. */
        val section: String = part.text,
        /** Whether this row goes on with the reply of the row above. */
        val continued: Boolean = false,
    ) : TimelineEntry

    data class Image(
        override val id: String,
        val messageId: String,
        val part: ChatPart.Image,
    ) : TimelineEntry

    data class Error(
        override val id: String,
        val part: ChatPart.Error,
    ) : TimelineEntry

    /**
     * A collapsed run of reasoning and tool steps, or one call that changed files, which shows as a row
     * per file instead ([fileChanges] not empty) so the transcript says which files it touched (#1032).
     */
    data class Activity(
        override val id: String,
        val parts: List<ChatPart>,
        val fileChanges: List<FileChange> = emptyList(),
    ) : TimelineEntry

    /** An inline Claude Code `Task` / `Agent` subagent run surfaced directly in the chat timeline. */
    data class Subagent(
        override val id: String,
        val part: ChatPart.Tool,
        val meta: SubagentMeta.ClaudeRun,
    ) : TimelineEntry

    /**
     * The sub-agent runs of one turn, shown as one row when the turn has [SUBAGENT_GROUP_MIN] or more:
     * fifty cards inline pushed the conversation off the screen (#942).
     */
    data class SubagentGroup(
        override val id: String,
        val runs: List<Subagent>,
    ) : TimelineEntry {
        val running: Int get() = runs.count { it.meta.state == SubagentState.STARTED }
    }

    data class Todo(override val id: String, val todos: List<TodoItem>) : TimelineEntry

    /**
     * Trailing meta row for a finished assistant turn: the clock time the reply landed plus how
     * long the user waited for it, surfaced LINE-style beneath the answer.
     */
    data class Footer(
        override val id: String,
        val completedAt: Long,
        val durationMs: Long,
    ) : TimelineEntry
}

/**
 * Compose keys for the detail rows, one per part. A key follows the part's id, not its position, so
 * a row keeps its state when a part ahead of it appears (a blank reasoning part that starts
 * streaming text) (#670). The stream can repeat a part id, so a repeat gets its occurrence count.
 */
internal fun activityPartKeys(parts: List<ChatPart>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return parts.map { part ->
        val occurrence = occurrences[part.id] ?: 0
        occurrences[part.id] = occurrence + 1
        if (occurrence == 0) "activity-part:${part.id}" else "activity-part:${part.id}:$occurrence"
    }
}

/** Broad buckets used to summarise a run of tool calls in one line. */
enum class ToolCategory { COMMAND, READ, EDIT, SUBAGENT, OTHER }

/**
 * Counts per category plus the part that is currently in flight, if any.
 *
 * While a run is still executing we surface the running step by name instead of a count, so the
 * user can see what the agent is doing right now.
 */
data class ActivitySummary(
    val counts: Map<ToolCategory, Int>,
    val reasoningCount: Int,
    val running: ChatPart.Tool?,
    val hasError: Boolean,
) {
    val isEmpty: Boolean
        get() = counts.isEmpty() && reasoningCount == 0
}

/**
 * Flattens the transcript into rows, collapsing consecutive reasoning/tool/patch parts into a
 * single [TimelineEntry.Activity] and keeping body text as its own entry so the narrative order of
 * the answer is preserved.
 *
 * Grouping spans messages on purpose. OpenCode opens a new assistant message per model step, so a
 * turn that calls tools arrives as several messages — `[read, read]`, then `[reasoning, text]`.
 * Grouping inside a single message would leave those as two separate rows even though nothing
 * separates them on screen, which is exactly what a collapsed run is meant to avoid. Only a user
 * message or non-blank body text ends a run.
 *
 * Blank text parts do not split a run: the stream emits an empty text part before the assistant
 * starts writing, and treating it as a separator would break every run into single-step groups.
 */
fun groupConversationTimeline(messages: List<ChatMessage>): List<TimelineEntry> {
    val entries = mutableListOf<TimelineEntry>()
    val pending = mutableListOf<ChatPart>()
    var lastUserAt: Long? = null
    var turnStartAt: Long? = null
    var turnCompletedAt: Long? = null
    var turnLastId: String? = null
    // Claude Code reuses tool_use call ids (toolu_…) across retries, so two distinct runs can both
    // begin with a part of the same id. Tag each group with how many runs have already started with
    // that first part id so LazyColumn keys stay unique — the first group keeps the bare id so a
    // growing run's identity stays stable while its steps stream in.
    val firstIdOccurrences = mutableMapOf<String, Int>()
    // Same id-reuse risk applies to todowrite calls: without disambiguating repeats, a dismissed
    // sticky todo bar could stay suppressed for what is actually a new todowrite update that
    // happened to reuse a prior call's id.
    val todoIdOccurrences = mutableMapOf<String, Int>()

    fun flush(fileChanges: List<FileChange> = emptyList()) {
        if (pending.isEmpty()) return
        val firstId = pending.first().id
        val occurrence = firstIdOccurrences[firstId] ?: 0
        firstIdOccurrences[firstId] = occurrence + 1
        val id = if (occurrence == 0) "activity:$firstId" else "activity:$firstId:$occurrence"
        entries += TimelineEntry.Activity(id, pending.toList(), fileChanges)
        pending.clear()
    }

    fun flushTurnFooter() {
        val completed = turnCompletedAt ?: return
        val lastId = turnLastId ?: return
        val start = lastUserAt ?: turnStartAt ?: completed
        entries +=
            TimelineEntry.Footer(
                id = "footer:$lastId",
                completedAt = completed,
                durationMs = (completed - start).coerceAtLeast(0L),
            )
        turnStartAt = null
        turnCompletedAt = null
        turnLastId = null
    }

    messages.forEach { message ->
        if (message.isUser) {
            flush()
            flushTurnFooter()
            lastUserAt = message.timestamp
            entries += TimelineEntry.UserMessage("user:${message.id}", message)
            return@forEach
        }
        if (turnStartAt == null) turnStartAt = message.timestamp
        turnLastId = message.id
        message.completedAt?.let { completed ->
            turnCompletedAt = maxOf(turnCompletedAt ?: 0L, completed)
        }
        message.parts.forEach { part ->
            // Blank reasoning carries nothing to expand: the server emits empty reasoning parts
            // (e.g. an initial streaming snapshot, or a reasoning_details-only part whose text
            // lives in state), and showing them produced "Thinking" cards that expanded to
            // nothing. Skip them so they never form an activity group or a detail row.
            if (part is ChatPart.Reasoning && part.text.isBlank()) return@forEach
            when {
                part is ChatPart.Tool && part.name == "todowrite" && part.todos.isNotEmpty() -> {
                    flush()
                    val occurrence = todoIdOccurrences[part.id] ?: 0
                    todoIdOccurrences[part.id] = occurrence + 1
                    val todoId = if (occurrence == 0) "todo:${part.id}" else "todo:${part.id}:$occurrence"
                    entries += TimelineEntry.Todo(todoId, part.todos)
                }
                part is ChatPart.Tool && part.subagent is SubagentMeta.ClaudeRun -> {
                    flush()
                    entries += TimelineEntry.Subagent("subagent:${part.id}", part, part.subagent)
                }
                // A call that wrote, edited or deleted files gets rows of its own, in order (#1032).
                part is ChatPart.Tool && part.fileChanges.isNotEmpty() -> {
                    flush()
                    pending += part
                    flush(part.fileChanges)
                }
                part is ChatPart.Image -> {
                    flush()
                    entries += TimelineEntry.Image("image:${part.id}", message.id, part)
                }
                part is ChatPart.Error -> {
                    flush()
                    // Footer must trail the error card the way it trails a body text entry.
                    entries += TimelineEntry.Error("error:${part.id}", part)
                    flushTurnFooter()
                }
                part !is ChatPart.Text -> pending += part
                part.text.isNotBlank() -> {
                    flush()
                    entries += bodyOrLeakNotice(message.id, part)
                }
                else -> Unit
            }
        }
    }
    flush()
    flushTurnFooter()
    return entries.withSubagentGroups().withUniqueIds()
}

/**
 * A reply text as a body row, without tool-call markup the model leaked into it (#1028), or a notice
 * card when that markup was all it held, so the user sees why nothing ran instead of a wall of tags.
 */
private fun bodyOrLeakNotice(
    messageId: String,
    part: ChatPart.Text,
): TimelineEntry {
    val shown = part.text.withoutLeakedToolCalls()
    if (shown.isBlank()) return TimelineEntry.Error("error:${part.id}", ChatPart.Error(part.id, MALFORMED_TOOL_CALL_MESSAGE))
    return TimelineEntry.Body("body:${part.id}", messageId, if (shown === part.text) part else part.copy(text = shown))
}

/** A turn with this many sub-agent runs or more shows them as one [TimelineEntry.SubagentGroup] row. */
internal const val SUBAGENT_GROUP_MIN = 4

/**
 * Puts each turn's sub-agent runs into one [TimelineEntry.SubagentGroup] where the first of them was,
 * when the turn has at least [SUBAGENT_GROUP_MIN]. Everything else keeps its place.
 */
private fun List<TimelineEntry>.withSubagentGroups(): List<TimelineEntry> {
    val result = ArrayList<TimelineEntry>(size)
    var turnStart = 0

    fun flushTurn(end: Int) {
        val turn = subList(turnStart, end)
        val runs = turn.filterIsInstance<TimelineEntry.Subagent>()
        if (runs.size < SUBAGENT_GROUP_MIN) {
            result += turn
        } else {
            val first = turn.indexOfFirst { it is TimelineEntry.Subagent }
            turn.forEachIndexed { index, entry ->
                when {
                    index == first -> result += TimelineEntry.SubagentGroup("subagents:${runs.first().id}", runs)
                    entry !is TimelineEntry.Subagent -> result += entry
                }
            }
        }
        turnStart = end
    }
    forEachIndexed { index, entry -> if (entry is TimelineEntry.UserMessage) flushTurn(index) }
    flushTurn(size)
    return result
}

/**
 * Drops error rows that say what is already on screen (#946): an error the turn's own card shows again as
 * [shownError], and a copy of the error just above it, which a reload of the transcript can add to the
 * message that already carried it. Footers between them don't count as something in between.
 */
internal fun List<TimelineEntry>.withoutRepeatedErrors(shownError: String?): List<TimelineEntry> {
    val result = ArrayList<TimelineEntry>(size)
    forEach { entry ->
        val previous = result.lastOrNull { it !is TimelineEntry.Footer }
        val repeat = entry is TimelineEntry.Error && previous is TimelineEntry.Error && previous.part.message == entry.part.message
        if (!repeat) result += entry
    }
    if (shownError.isNullOrBlank()) return result
    val last = result.indexOfLast { it !is TimelineEntry.Footer }
    val lastEntry = result.getOrNull(last)
    if (lastEntry is TimelineEntry.Error && lastEntry.part.message == shownError) result.removeAt(last)
    return result
}

/**
 * Suffixes any id the transcript repeats so `LazyColumn` keys stay unique.
 *
 * The first occurrence keeps its bare id; each later one gains `:<occurrence>`, matching the
 * scheme the activity and todo groups already use. This repairs transcripts that already store
 * duplicate ids: a turn killed between persisting the user message and advancing the runtime's
 * step counter replays the same user-message id on the next send (see [TimelineEntry.UserMessage]),
 * and two rows sharing one key crashed the chat the moment it was opened. (Only an original id
 * that itself ends in `:<n>` and repeats could still collide — no runtime produces that shape.)
 */
private fun List<TimelineEntry>.withUniqueIds(): List<TimelineEntry> {
    val seen = mutableMapOf<String, Int>()
    return map { entry ->
        val occurrence = seen[entry.id] ?: 0
        seen[entry.id] = occurrence + 1
        if (occurrence == 0) entry else entry.repeated(occurrence)
    }
}

private fun TimelineEntry.repeated(occurrence: Int): TimelineEntry =
    when (this) {
        is TimelineEntry.UserMessage -> copy(id = "$id:$occurrence")
        is TimelineEntry.Body -> copy(id = "$id:$occurrence")
        is TimelineEntry.Image -> copy(id = "$id:$occurrence")
        is TimelineEntry.Error -> copy(id = "$id:$occurrence")
        is TimelineEntry.Activity -> copy(id = "$id:$occurrence")
        is TimelineEntry.Subagent -> copy(id = "$id:$occurrence")
        is TimelineEntry.SubagentGroup -> copy(id = "$id:$occurrence")
        is TimelineEntry.Todo -> copy(id = "$id:$occurrence")
        is TimelineEntry.Footer -> copy(id = "$id:$occurrence")
    }

/**
 * Re-resolves an activity group by id against the current messages.
 *
 * The detail sheet holds only the group id rather than a captured list, so a run that is still
 * executing keeps streaming new steps into the open sheet. Group ids are the id of the run's first
 * part, so they stay stable as the run grows — see [groupConversationTimeline].
 */
fun findActivityParts(
    messages: List<ChatMessage>,
    groupId: String,
): List<ChatPart> =
    groupConversationTimeline(messages)
        .filterIsInstance<TimelineEntry.Activity>()
        .firstOrNull { it.id == groupId }
        ?.parts
        .orEmpty()

/**
 * The most recent `todowrite` entry in the transcript, which both todo surfaces key off. It has the id
 * [groupConversationTimeline] gives it, found with one pass over the parts rather than by grouping the
 * whole chat, so the sticky bar can read it from a long chat that shows only its latest turns (#830).
 */
fun latestTodoEntry(messages: List<ChatMessage>): TimelineEntry.Todo? {
    val writes =
        messages
            .asSequence()
            .filterNot { it.isUser }
            .flatMap { it.parts.asSequence() }
            .filterIsInstance<ChatPart.Tool>()
            .filter { it.name == "todowrite" && it.todos.isNotEmpty() }
            .toList()
    val last = writes.lastOrNull() ?: return null
    val occurrence = writes.count { it.id == last.id } - 1
    val id = if (occurrence == 0) "todo:${last.id}" else "todo:${last.id}:$occurrence"
    return TimelineEntry.Todo(id, last.todos)
}

fun summarizeActivity(parts: List<ChatPart>): ActivitySummary {
    val counts = mutableMapOf<ToolCategory, Int>()
    var reasoning = 0
    var running: ChatPart.Tool? = null
    var hasError = false

    parts.forEach { part ->
        when (part) {
            is ChatPart.Reasoning -> if (part.text.isNotBlank()) reasoning++
            is ChatPart.Patch -> counts.increment(ToolCategory.EDIT)
            is ChatPart.Tool -> {
                counts.increment(part.name.toToolCategory())
                if (part.status == ToolStatus.ERROR) hasError = true
                if (running == null && (part.status == ToolStatus.RUNNING || part.status == ToolStatus.PENDING)) {
                    running = part
                }
            }
            is ChatPart.Text -> Unit
            is ChatPart.Image -> Unit
            is ChatPart.Error -> Unit
        }
    }
    return ActivitySummary(counts = counts, reasoningCount = reasoning, running = running, hasError = hasError)
}

fun String.toToolCategory(): ToolCategory =
    when (lowercase()) {
        "bash", "shell" -> ToolCategory.COMMAND
        "read", "glob", "grep", "list", "webfetch" -> ToolCategory.READ
        "edit", "write", "patch", "multiedit" -> ToolCategory.EDIT
        "task", "agent", "subagentactivity", "collabagenttoolcall", "invoke_subagent" -> ToolCategory.SUBAGENT
        else -> ToolCategory.OTHER
    }

private fun MutableMap<ToolCategory, Int>.increment(category: ToolCategory) {
    this[category] = (this[category] ?: 0) + 1
}
