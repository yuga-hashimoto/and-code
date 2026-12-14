package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.QuestionPrompt
import org.junit.Assert.assertEquals
import org.junit.Test

class AsyncReplyTest {
    @Test
    fun `answers retain their order and quote every line without replacing existing drafts`() {
        val prompts = listOf(QuestionPrompt("/format\nChoose"), QuestionPrompt("Note?"))
        val reply = asyncReply(prompts, listOf("Table", "  custom  "))
        assertEquals("draft\n\n> /format\n> Choose\nTable\n\n> Note?\ncustom", withStarter("draft", reply))
    }
}
