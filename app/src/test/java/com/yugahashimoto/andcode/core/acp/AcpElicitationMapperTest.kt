package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpElicitationMapperTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses single-select elicitation with other field and maps answers back to const or other`() {
        val params =
            json.parseToJsonElement(
                """
                {
                  "sessionId": "acp-1",
                  "mode": "form",
                  "message": "The agent has a question.",
                  "requestedSchema": {
                    "type": "object",
                    "properties": {
                      "q1": {
                        "type": "string",
                        "title": "Pick one",
                        "oneOf": [
                          {"const": "1", "title": "Option A"},
                          {"const": "2", "title": "Option B"}
                        ]
                      },
                      "q1_other": {
                        "type": "string",
                        "title": "Other"
                      }
                    }
                  }
                }
                """.trimIndent(),
            ).jsonObject

        val parsed = requireNotNull(AcpElicitationMapper.parseElicitation(JsonPrimitive("req-1"), params, "app-1"))
        assertEquals("s:req-1", parsed.questionRequest.id)
        assertEquals("app-1", parsed.questionRequest.sessionId)
        assertEquals(1, parsed.questionRequest.questions.size)

        val prompt = parsed.questionRequest.questions.single()
        assertEquals("Pick one", prompt.question)
        assertEquals(listOf("Option A", "Option B"), prompt.options.map { it.label })
        assertFalse(prompt.multiple)
        assertTrue(prompt.custom)

        val otherField = "q1_other"
        val selectedContent = AcpElicitationMapper.buildResponseContent(parsed.fields, listOf(listOf("Option B")))
        assertEquals("2", selectedContent["q1"]?.jsonPrimitive?.content)
        assertNull(selectedContent[otherField])

        val customContent = AcpElicitationMapper.buildResponseContent(parsed.fields, listOf(listOf("Custom choice")))
        assertNull(customContent["q1"])
        assertEquals("Custom choice", customContent[otherField]?.jsonPrimitive?.content)
    }

    @Test
    fun `parses multi-select elicitation and maps both listed and custom answers`() {
        val params =
            json.parseToJsonElement(
                """
                {
                  "sessionId": "acp-2",
                  "mode": "form",
                  "requestedSchema": {
                    "type": "object",
                    "properties": {
                      "q1": {
                        "type": "array",
                        "title": "Pick colors",
                        "items": {
                          "anyOf": [
                            {"const": "1", "title": "Red"},
                            {"const": "2", "title": "Blue"}
                          ]
                        }
                      },
                      "q1_other": {
                        "type": "string",
                        "title": "Other"
                      }
                    }
                  }
                }
                """.trimIndent(),
            ).jsonObject

        val parsed = requireNotNull(AcpElicitationMapper.parseElicitation(JsonPrimitive(7), params))
        assertTrue(parsed.questionRequest.questions.single().multiple)

        val content = AcpElicitationMapper.buildResponseContent(parsed.fields, listOf(listOf("Red", "Blue", "Green")))
        assertEquals(listOf("1", "2"), content["q1"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals("Green", content["q1_other"]?.jsonPrimitive?.content)
    }

    @Test
    fun `selects matching ACP permission optionId for each response and remember flag`() {
        val alwaysOptionId = "always"
        val options =
            listOf(
                AcpPermissionOption("allow", "Allow", "allow_once"),
                AcpPermissionOption(alwaysOptionId, "Always", "allow_always"),
                AcpPermissionOption("deny", "Deny", "reject_once"),
            )

        assertEquals("allow", AcpElicitationMapper.selectPermissionOptionId(options, PermissionResponse.ONCE, false))
        assertEquals(alwaysOptionId, AcpElicitationMapper.selectPermissionOptionId(options, PermissionResponse.ONCE, true))
        assertEquals(alwaysOptionId, AcpElicitationMapper.selectPermissionOptionId(options, PermissionResponse.ALWAYS, false))
        assertEquals("deny", AcpElicitationMapper.selectPermissionOptionId(options, PermissionResponse.REJECT, false))
        assertNull(AcpElicitationMapper.selectPermissionOptionId(emptyList(), PermissionResponse.ONCE, false))
    }
}
