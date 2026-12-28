package com.yugahashimoto.andcode.feature.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileChangesTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    @Test
    fun `a write counts the lines it wrote`() {
        val changes = fileChangesOf("write", json("""{"filePath": "/w/src/index.html", "content": "a\nb\nc\n"}"""))
        assertEquals(listOf(FileChange("/w/src/index.html", FileOp.WROTE, added = 3)), changes)
        assertEquals("index.html", changes.single().name)
    }

    @Test
    fun `an edit leaves out the lines it repeats around the change`() {
        val input = json("""{"file_path": "a.kt", "old_string": "keep\nold\nkeep2", "new_string": "keep\nnew\nnewer\nkeep2"}""")
        assertEquals(listOf(FileChange("a.kt", FileOp.EDITED, added = 2, removed = 1)), fileChangesOf("Edit", input))
    }

    @Test
    fun `an edit prefers the counts OpenCode reports`() {
        val input = json("""{"filePath": "a.kt", "oldString": "x", "newString": "y"}""")
        val metadata = json("""{"filediff": {"additions": 5, "deletions": 2}}""")
        assertEquals(FileChange("a.kt", FileOp.EDITED, 5, 2), fileChangesOf("edit", input, metadata).single())
    }

    @Test
    fun `replacing every match shows no counts`() {
        val input = json("""{"filePath": "a.kt", "oldString": "x", "newString": "y", "replaceAll": true}""")
        assertEquals(FileChange("a.kt", FileOp.EDITED), fileChangesOf("edit", input).single())
    }

    @Test
    fun `a multi edit adds up its edits`() {
        val input =
            json(
                """{"file_path": "a.kt", "edits": [{"old_string": "a", "new_string": "b"}, {"old_string": "c\nd", "new_string": ""}]}""",
            )
        assertEquals(FileChange("a.kt", FileOp.EDITED, added = 1, removed = 3), fileChangesOf("MultiEdit", input).single())
    }

    @Test
    fun `a patch text gives a row per file`() {
        val patch =
            listOf(
                "*** Begin Patch",
                "*** Add File: new.txt",
                "+one",
                "+two",
                "*** Update File: src/app.js",
                "@@",
                " keep",
                "-old",
                "+new",
                "*** Delete File: gone.txt",
                "*** End Patch",
            ).joinToString("\n")
        assertEquals(
            listOf(
                FileChange("new.txt", FileOp.WROTE, added = 2),
                FileChange("src/app.js", FileOp.EDITED, added = 1, removed = 1),
                FileChange("gone.txt", FileOp.DELETED),
            ),
            patchTextChanges(patch),
        )
    }

    @Test
    fun `Codex file changes give a row per file`() {
        val input =
            json(
                """[
                  {"path": "a.txt", "kind": {"type": "add"}, "diff": "x\ny"},
                  {"path": "b.txt", "kind": {"type": "update"}, "diff": "--- a/b.txt\n+++ b/b.txt\n@@ -1 +1,2 @@\n-x\n+y\n+z"},
                  {"path": "c.txt", "kind": {"type": "delete"}, "diff": "q"}
                ]""",
            )
        assertEquals(
            listOf(
                FileChange("a.txt", FileOp.WROTE, added = 2),
                FileChange("b.txt", FileOp.EDITED, added = 2, removed = 1),
                FileChange("c.txt", FileOp.DELETED),
            ),
            fileChangesOf("patch", input),
        )
    }

    @Test
    fun `a changed line that starts like a diff header still counts`() {
        assertEquals(2 to 1, unifiedDiffCounts("--- a/x.c\n+++ b/x.c\n@@ -1 +1,2 @@\n---i;\n+++i;\n+j;"))
    }

    @Test
    fun `a new file counts every line of its content`() {
        val input = json("""[{"path": "fixture.patch", "kind": {"type": "add"}, "diff": "@@ example\n+first\n+second\n"}]""")
        assertEquals(FileChange("fixture.patch", FileOp.WROTE, added = 3), fileChangesOf("patch", input).single())
    }

    @Test
    fun `other tools change no files`() {
        assertTrue(fileChangesOf("read", json("""{"filePath": "a.kt"}""")).isEmpty())
        assertTrue(fileChangesOf("write", json("""{"content": "x"}""")).isEmpty())
    }

    @Test
    fun `a call that changed files gets its own timeline row between the others`() {
        val edit =
            ChatPart.Tool(
                id = "t2",
                name = "edit",
                status = ToolStatus.COMPLETED,
                fileChanges = listOf(FileChange("a.kt", FileOp.EDITED, 1, 1)),
            )
        val message =
            ChatMessage(
                id = "m1",
                isUser = false,
                parts =
                    listOf(
                        ChatPart.Tool(id = "t1", name = "read", status = ToolStatus.COMPLETED),
                        edit,
                        ChatPart.Tool(id = "t3", name = "bash", status = ToolStatus.COMPLETED),
                    ),
            )
        val entries = groupConversationTimeline(listOf(message)).map { it as TimelineEntry.Activity }
        assertEquals(listOf(listOf("t1"), listOf("t2"), listOf("t3")), entries.map { group -> group.parts.map { it.id } })
        assertEquals(listOf(emptyList(), edit.fileChanges, emptyList()), entries.map { it.fileChanges })
        assertEquals(listOf(edit), findActivityParts(listOf(message), entries[1].id))
    }
}
