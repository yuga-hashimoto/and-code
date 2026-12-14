package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest

// Quote the prompt as context, including when a title begins with a slash command.
internal fun asyncReply(
    prompts: List<QuestionPrompt>,
    answers: List<String>,
): String =
    prompts.indices.joinToString("\n\n") { index ->
        prompts[index].question.prependIndent("> ") + "\n" + answers[index].trim()
    }

/** A shortcut for composing an ordinary message. This never opens a blocking question RPC. */
@Composable
internal fun AsyncQuestionCard(
    sessionId: String,
    part: ChatPart.Text,
    connected: Boolean,
    onSend: (String) -> Boolean,
) {
    val prompts = part.asyncQuestions
    var collapsed by rememberSaveable(sessionId, part.id, prompts) { mutableStateOf(false) }
    var answers by rememberSaveable(sessionId, part.id, prompts) { mutableStateOf(Array(prompts.size) { "" }) }
    if (collapsed) {
        TextButton(onClick = { collapsed = false }) {
            Text(prompts.first().question)
        }
        return
    }

    val question =
        PendingQuestionUi(
            request = QuestionRequest(part.id, sessionId, prompts),
            selectedAnswers = answers.map { listOf(it) },
        )
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            prompts.indices.forEach { index ->
                QuestionField(question, index) { _, position, value ->
                    answers = answers.copyOf().also { it[position] = value }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { collapsed = true }) {
                    Text(stringResource(R.string.collapse))
                }
                Button(
                    enabled = connected && question.canSubmit,
                    onClick = {
                        if (!collapsed && connected && question.canSubmit) {
                            collapsed = onSend(asyncReply(prompts, answers.toList()))
                        }
                    },
                ) {
                    Text(stringResource(R.string.send_description))
                }
            }
        }
    }
}
