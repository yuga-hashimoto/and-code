package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** A chat renamed with `thread/name/set` keeps the user's title instead of the first message (#1074). */
class CodexThreadTitleTest {
    @Test
    fun `a renamed thread shows its name rather than the preview`() {
        val thread =
            buildJsonObject {
                put("id", JsonPrimitive("thr_1"))
                put("name", JsonPrimitive("Release checklist"))
                put("preview", JsonPrimitive("can you help me plan the release"))
            }

        assertEquals("Release checklist", codexThreadTitle(thread))
    }

    @Test
    fun `a thread without a name falls back to the preview, then the nickname`() {
        val withPreview =
            buildJsonObject {
                put("name", JsonPrimitive(" "))
                put("preview", JsonPrimitive("first message"))
                put("agentNickname", JsonPrimitive("Helper"))
            }
        val withNickname = buildJsonObject { put("agentNickname", JsonPrimitive("Helper")) }

        assertEquals("first message", codexThreadTitle(withPreview))
        assertEquals("Helper", codexThreadTitle(withNickname))
    }

    @Test
    fun `a thread with nothing to show is called Codex`() {
        assertEquals("Codex", codexThreadTitle(buildJsonObject { put("id", JsonPrimitive("thr_2")) }))
    }
}
