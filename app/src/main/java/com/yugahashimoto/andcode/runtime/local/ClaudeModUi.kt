package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.ModStatusLine
import com.yugahashimoto.andcode.runtime.ModStatusSpan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The status line that Claude Code mods draw, read over the stream-json pipe (#896).
 *
 * The app attaches as the `mobile` surface and asks for the `AbovePrompt` component, which answers
 * with a tree of `Box` and `Text` elements. These control messages are internal to Claude Code, so
 * all of this is read-only and optional: anything the app does not know, an element or an error,
 * hides the line rather than drawing part of it.
 */
internal object ClaudeModUi {
    private const val SURFACE = "mobile"
    private const val CLIENT_ID = "andcode"
    private const val COMPONENT = "AbovePrompt"
    private const val INSTANCE_ID = "above-prompt"
    private const val COLUMNS = 50
    private const val ROWS = 30

    /** Every request id the app gives these messages starts with this, so their answers are told apart from the chat's. */
    const val REQUEST_ID_PREFIX = "andcode-ui-"
    private const val INITIALIZE_ID = "${REQUEST_ID_PREFIX}init"
    private const val ATTACH_ID = "${REQUEST_ID_PREFIX}attach"
    private const val RENDER_ID_PREFIX = "${REQUEST_ID_PREFIX}render-"
    private const val INVALIDATE = "ui_invalidate"

    private const val VIEWPORT = """"viewport":{"columns":$COLUMNS,"rows":$ROWS}"""

    /** What a chat's process is sent when it starts, before its first message: the handshake, then the surface. */
    val startLines: List<String> =
        listOf(
            """{"type":"control_request","request_id":"$INITIALIZE_ID","request":{"subtype":"initialize"}}""",
            """{"type":"control_request","request_id":"$ATTACH_ID","request":{"subtype":"ui_attach",""" +
                """"surface":"$SURFACE","client_id":"$CLIENT_ID",$VIEWPORT}}""",
        )

    /** Asks for the status line again; [count] keeps each request's id its own. */
    fun renderLine(count: Int): String =
        """{"type":"control_request","request_id":"$RENDER_ID_PREFIX$count","request":{"subtype":"ui_render",""" +
            """"surface":"$SURFACE","client_id":"$CLIENT_ID","component":"$COMPONENT","instance_id":"$INSTANCE_ID",""" +
            """"props":{},$VIEWPORT}}"""

    /** The answer to a request of Claude Code's that tells the app to draw again, so it does not wait for one. */
    fun acknowledgeLine(requestId: String): String =
        """{"type":"control_response","response":{"subtype":"success","request_id":${JsonPrimitive(requestId)},"response":{}}}"""

    sealed interface Line {
        /** Not one of these messages: the chat reads it as usual. */
        data object Other : Line

        /** An answer to one of the app's own requests that draws nothing, such as the handshake's. */
        data object Answered : Line

        /** The status line as drawn now; null when nothing is drawn or it cannot be shown. */
        data class Rendered(val status: ModStatusLine?) : Line

        /** Claude Code says the line changed. [requestId] is set when it waits for an answer. */
        data class Invalidated(val requestId: String?) : Line
    }

    /** Reads one line of the CLI's output. Only lines that mention these messages are parsed. */
    fun read(
        line: String,
        json: Json,
    ): Line {
        if (REQUEST_ID_PREFIX !in line && INVALIDATE !in line) return Line.Other
        val root = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return Line.Other
        val type = root.string("type")
        val request = root["request"] as? JsonObject
        return when {
            type == "control_response" -> readResponse(root["response"] as? JsonObject)
            type == "control_request" && request?.string("subtype") == INVALIDATE -> Line.Invalidated(root.string("request_id"))
            type == INVALIDATE || root.string("subtype") == INVALIDATE -> Line.Invalidated(null)
            else -> Line.Other
        }
    }

    private fun readResponse(response: JsonObject?): Line {
        val requestId = response?.string("request_id").orEmpty()
        return when {
            response == null || !requestId.startsWith(REQUEST_ID_PREFIX) -> Line.Other
            !requestId.startsWith(RENDER_ID_PREFIX) -> Line.Answered
            response.string("subtype") != "success" -> Line.Rendered(null)
            else -> Line.Rendered((response["response"] as? JsonObject)?.get("tree")?.let(::statusOf))
        }
    }

    /** The line a drawn tree stands for, or null when it is empty or holds an element the app does not know. */
    fun statusOf(tree: JsonElement): ModStatusLine? =
        runCatching { rowsOf(tree, Style()) }
            .getOrNull()
            ?.map { row -> row.filter { it.text.isNotEmpty() } }
            ?.filter { row -> row.any { it.text.isNotBlank() } }
            ?.takeIf { it.isNotEmpty() }
            ?.let(::ModStatusLine)

    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val dim: Boolean = false,
        val color: String? = null,
    )

    private class UnknownElement : IllegalArgumentException()

    private fun rowsOf(
        node: JsonElement,
        style: Style,
    ): List<List<ModStatusSpan>> {
        if (node is JsonPrimitive) return listOf(listOfNotNull(node.contentOrNull?.let { span(it, style) }))
        val element = node as? JsonObject ?: throw UnknownElement()
        val props = element["props"] as? JsonObject
        val children = (element["children"] as? JsonArray).orEmpty()
        return when (element.string("type")) {
            "Text" -> listOf(children.flatMap { child -> rowsOf(child, style.with(props)).flatten() })
            "Box" -> boxRows(children.map { rowsOf(it, style) }, props)
            // Stands for what the host draws there itself, which the app shows elsewhere.
            "engine", "Spacer" -> emptyList()
            else -> throw UnknownElement()
        }
    }

    private fun boxRows(
        children: List<List<List<ModStatusSpan>>>,
        props: JsonObject?,
    ): List<List<ModStatusSpan>> {
        val parts = children.filter { it.isNotEmpty() }
        if (props?.string("flexDirection")?.startsWith("column") == true) return parts.flatten()
        // A row: its parts side by side, as long as each is one row; anything taller stacks.
        if (parts.any { it.size > 1 }) return parts.flatten()
        val gap = " ".repeat((props?.int("columnGap") ?: props?.int("gap") ?: 0).coerceIn(0, 4))
        val row = mutableListOf<ModStatusSpan>()
        parts.forEach { part ->
            if (row.isNotEmpty() && gap.isNotEmpty()) row += ModStatusSpan(gap)
            row += part.single()
        }
        return if (row.isEmpty()) emptyList() else listOf(row)
    }

    private fun span(
        text: String,
        style: Style,
    ) = ModStatusSpan(text = text, bold = style.bold, italic = style.italic, dim = style.dim, color = style.color)

    private fun Style.with(props: JsonObject?): Style =
        if (props == null) {
            this
        } else {
            Style(
                bold = props.boolean("bold") ?: bold,
                italic = props.boolean("italic") ?: italic,
                dim = props.boolean("dimColor") ?: dim,
                color = props.string("color") ?: color,
            )
        }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}

/**
 * Keeps each chat's mod status line from its Claude Code process (#896). [start] is called only when the
 * user turned the line on; the rest does nothing for a process that was never attached.
 */
internal class ClaudeModStatusTracker(
    private val json: Json,
) {
    private val mutableLines = MutableStateFlow<Map<String, ModStatusLine>>(emptyMap())

    /** The line each chat's mods draw now, by chat id. A chat whose mods draw nothing has none. */
    val lines: StateFlow<Map<String, ModStatusLine>> = mutableLines.asStateFlow()

    private val renders = AtomicInteger()
    private val attached = Collections.newSetFromMap(WeakHashMap<Process, Boolean>())

    /** Attaches a chat's new process as a surface and asks for its line. */
    fun start(process: Process) {
        synchronized(attached) { attached += process }
        ClaudeModUi.startLines.forEach { write(process, it) }
        render(process)
    }

    /**
     * Reads one line of the CLI's output; true when it was one of these messages, which the chat then leaves alone.
     * A drawn line is kept only while [owns] says the process is still the chat's, checked under [lock], which
     * is also held when the chat's process ends and its line is cleared.
     */
    fun handle(
        sessionId: String,
        process: Process,
        line: String,
        lock: Any,
        owns: () -> Boolean,
    ): Boolean =
        when (val read = ClaudeModUi.read(line, json)) {
            ClaudeModUi.Line.Other -> false
            ClaudeModUi.Line.Answered -> true
            is ClaudeModUi.Line.Rendered -> {
                synchronized(lock) { if (owns()) update(sessionId, read.status) }
                true
            }
            is ClaudeModUi.Line.Invalidated -> {
                read.requestId?.let { write(process, ClaudeModUi.acknowledgeLine(it)) }
                render(process)
                true
            }
        }

    /** A finished turn is when most lines change, so it asks again even without being told. */
    fun turnFinished(process: Process) = render(process)

    /** Drops a chat's line, as its process ends. */
    fun clear(sessionId: String) = update(sessionId, null)

    private fun render(process: Process) {
        if (synchronized(attached) { process !in attached }) return
        write(process, ClaudeModUi.renderLine(renders.incrementAndGet()))
    }

    private fun update(
        sessionId: String,
        status: ModStatusLine?,
    ) = mutableLines.update { lines -> if (status == null) lines - sessionId else lines + (sessionId to status) }

    private fun write(
        process: Process,
        line: String,
    ) {
        runCatching {
            if (!process.isAlive) return
            writeLine(process, line)
        }
    }
}

/** Writes one line to a CLI's stdin. The chat's messages go through here too, so two writers never mix their lines. */
internal fun writeLine(
    process: Process,
    line: String,
) {
    val output = process.outputStream
    synchronized(output) {
        output.write((line + "\n").toByteArray())
        output.flush()
    }
}
