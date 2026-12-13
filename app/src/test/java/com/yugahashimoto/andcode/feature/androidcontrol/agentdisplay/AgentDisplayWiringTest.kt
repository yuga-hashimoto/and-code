package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class AgentDisplayWiringTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `default size is the phone's size in portrait at half the density`() {
        assertEquals(AgentDisplaySize(1080, 2400, 210), defaultAgentDisplaySize(1080, 2400, 420))
        assertEquals(AgentDisplaySize(1080, 2400, 210), defaultAgentDisplaySize(2400, 1080, 420))
    }

    @Test
    fun `default size stays inside what the helper accepts`() {
        assertEquals(AgentDisplaySize(200, 4096, 72), defaultAgentDisplaySize(50, 9000, 100))
        assertEquals(AgentDisplaySize(4096, 4096, 640), defaultAgentDisplaySize(5000, 5000, 2000))
    }

    @Test
    fun `the setting is unavailable for the first reason that applies`() {
        assertEquals(AgentDisplayUnavailable.ANDROID_CONTROL_OFF, agentDisplayUnavailableReason(false, 29, false))
        assertEquals(AgentDisplayUnavailable.ANDROID_TOO_OLD, agentDisplayUnavailableReason(true, 29, false))
        assertEquals(AgentDisplayUnavailable.ADB_NOT_CONNECTED, agentDisplayUnavailableReason(true, 30, false))
        assertNull(agentDisplayUnavailableReason(true, 30, true))
        assertNull(agentDisplayUnavailableReason(true, 35, true))
    }

    @Test
    fun `staging copies the asset into the workspace and reports its hash`() {
        val bytes = ByteArray(20_000) { (it % 251).toByte() }
        val source = AssetHelperApkSource(folder.root) { ByteArrayInputStream(bytes) }

        val staged = source.stage()

        val copy = File(folder.root, ".and-code/agent-display/helper.apk")
        assertTrue(copy.readBytes().contentEquals(bytes))
        assertEquals(AgentDisplayCommands.GUEST_STAGED_APK, staged.guestPath)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, staged.sha256)
        assertTrue(File(folder.root, ".and-code/agent-display").list()!!.toList() == listOf("helper.apk"))
    }

    @Test
    fun `staging again replaces the copy`() {
        AssetHelperApkSource(folder.root) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }.stage()
        AssetHelperApkSource(folder.root) { ByteArrayInputStream(byteArrayOf(9)) }.stage()

        assertEquals(listOf<Byte>(9), File(folder.root, ".and-code/agent-display/helper.apk").readBytes().toList())
    }

    @Test
    fun `a link planted at the temporary name is replaced, not written through`() {
        val outside = folder.newFile("private.txt").apply { writeText("keep") }
        val directory = File(folder.root, "workspace/.and-code/agent-display").apply { mkdirs() }
        Files.createSymbolicLink(File(directory, "helper.apk.tmp").toPath(), outside.toPath())

        AssetHelperApkSource(File(folder.root, "workspace")) { ByteArrayInputStream(byteArrayOf(7)) }.stage()

        assertEquals("keep", outside.readText())
        assertEquals(listOf<Byte>(7), File(directory, "helper.apk").readBytes().toList())
        assertFalse(File(directory, "helper.apk.tmp").exists())
    }

    @Test
    fun `a linked staging folder is refused`() {
        val outside = folder.newFolder("outside")
        val workspace = File(folder.root, "workspace/.and-code").apply { mkdirs() }
        Files.createSymbolicLink(File(workspace, "agent-display").toPath(), outside.toPath())

        assertThrows(IOException::class.java) {
            AssetHelperApkSource(File(folder.root, "workspace")) { ByteArrayInputStream(byteArrayOf(7)) }.stage()
        }
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test
    fun `a linked parent folder is refused before anything is created through it`() {
        val outside = folder.newFolder("outside-parent")
        val workspace = File(folder.root, "workspace").apply { mkdirs() }
        Files.createSymbolicLink(File(workspace, ".and-code").toPath(), outside.toPath())

        assertThrows(IOException::class.java) {
            AssetHelperApkSource(workspace) { ByteArrayInputStream(byteArrayOf(7)) }.stage()
        }
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test
    fun `status json names the state and carries the display id or the reason`() {
        val off = AgentDisplayStatus(enabled = false, state = AgentDisplayState.Off).toJson()
        assertEquals("off", off.getString("state"))
        assertEquals(false, off.getBoolean("enabled"))
        assertTrue(off.isNull("displayId"))
        assertTrue(off.isNull("reason"))

        assertEquals("starting", AgentDisplayStatus(true, AgentDisplayState.Starting).toJson().getString("state"))

        val ready = AgentDisplayStatus(true, AgentDisplayState.Ready(7)).toJson()
        assertEquals("ready", ready.getString("state"))
        assertEquals(7, ready.getInt("displayId"))
        assertTrue(ready.isNull("reason"))

        val lost: JSONObject = AgentDisplayStatus(true, AgentDisplayState.Lost("Wireless Debugging disconnected")).toJson()
        assertEquals("lost", lost.getString("state"))
        assertEquals("Wireless Debugging disconnected", lost.getString("reason"))
        assertTrue(lost.isNull("displayId"))
    }
}
