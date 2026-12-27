package com.yugahashimoto.andcode.feature.androidcontrol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

/** Runs the reply part of the real MCP script, which agents talk to, on pictures in a temporary folder. */
class AndroidMcpScriptTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // Unit tests run from the module directory.
    private val script = File("src/main/assets/scripts/andcode-android-mcp.py")

    @Before
    fun needsTheScriptAndPython() {
        assertTrue("MCP script not found at ${script.absolutePath}", script.isFile)
        assumeTrue("python3 is not installed", runCatching { python("print(1)").trim() == "1" }.getOrDefault(false))
    }

    @Test
    fun `a screenshot comes with its path and the picture`() {
        val bytes = byteArrayOf(-1, -40, 0, 7)
        val picture = temporaryFolder.newFile("screen-1.jpg").apply { writeBytes(bytes) }

        val (path, image) = reply("android_adb_screenshot", picture)

        assertEquals(picture.path, pathIn(path))
        assertEquals("image", image.text("type"))
        assertEquals("image/jpeg", image.text("mimeType"))
        assertArrayEquals(bytes, Base64.getDecoder().decode(image.text("data")))
    }

    @Test
    fun `a picture that is too large, missing or of another kind leaves only its path`() {
        val large = temporaryFolder.newFile("screen-2.png").apply { writeBytes(ByteArray(1_500_001)) }
        val missing = File(temporaryFolder.root, "screen-3.jpg")
        val other = temporaryFolder.newFile("screen-4.webp")

        for (picture in listOf(large, missing, other)) {
            assertEquals(picture.path, pathIn(reply("android_adb_screenshot", picture).single()))
        }
    }

    @Test
    fun `another tool's reply stays text`() {
        val picture = temporaryFolder.newFile("screen-5.jpg")

        assertEquals("text", reply("android_device_info", picture).single().text("type"))
    }

    private fun reply(
        tool: String,
        picture: File,
    ): List<JsonObject> {
        val load = "import importlib.util as u, json, sys; s = u.spec_from_file_location('mcp', sys.argv[1]); m = u.module_from_spec(s)"
        val call = "s.loader.exec_module(m); print(json.dumps(m._content(sys.argv[2], json.dumps({'path': sys.argv[3]}))))"
        return Json.parseToJsonElement(python("$load; $call", script.path, tool, picture.path)).jsonArray.map { it.jsonObject }
    }

    /** `-B` keeps Python from leaving a compiled copy next to the script, among the app's assets. */
    private fun python(
        code: String,
        vararg arguments: String,
    ): String {
        val process = ProcessBuilder("python3", "-B", "-c", code, *arguments).redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().readText().also { assertEquals(it, 0, process.waitFor()) }
    }

    private fun pathIn(block: JsonObject) = Json.parseToJsonElement(block.text("text")).jsonObject.text("path")

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}
