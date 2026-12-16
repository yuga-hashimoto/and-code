package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatImageLinksTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `table link and inline preview resolve the same guest image`() {
        val root = folder.newFolder("rootfs")
        val workspace = folder.newFolder("workspace")
        val image = File(root, "mnt/data/a + b.png").apply { parentFile.mkdirs() }
        image.writeText("image")
        val url = "sandbox:/mnt/data/a%20+%20b.png"
        val link = MarkdownLite.parseInline("[View]($url)").single() as MarkdownInline.Link
        val preview = MarkdownLite.parseInline("![Preview]($url)").single() as MarkdownInline.Image
        var opened: ChatImageSource? = null
        val annotation = linkAnnotation(link.url, Color.Blue) { opened = it }
        annotation.linkInteractionListener!!.onClick(annotation)
        assertEquals(ChatImageSource(preview.url, "image/png", image.name), opened)
        assertEquals(image, resolveImageFile(preview.url, workspace, listOf(root)))
    }

    @Test
    fun `sandbox workspace images are only mapped into the workspace`() {
        val url = "sandbox:/workspace/photos/a.JPG"
        assertEquals(listOf(File(folder.root, "photos/a.JPG")), imageFileCandidates(url, folder.root))
        assertEquals("image/jpeg", localImageLink(url)?.mime)
        assertEquals("image/webp", localImageLink("/workspace/a.webp")?.mime)
    }

    @Test
    fun `invalid sandbox references never fall back to host paths`() {
        listOf(
            "sandbox://example.org/mnt/data/a.png",
            "sandbox:relative.png",
            "sandbox:/mnt/data/%2e%2e/a.png",
            "sandbox:/workspace/bad%xx.png",
            "sandbox:/etc/a.png",
        ).forEach { url ->
            assertTrue(imageFileCandidates(url, folder.root, listOf(folder.root)).isEmpty())
            assertNull(localImageLink(url))
        }
    }

    @Test
    fun `web and non-image links retain safe URL handling`() {
        listOf("https://example.org/a.png", "sandbox:/mnt/data/a.txt", "file:///private/a.png").forEach { url ->
            assertTrue(linkAnnotation(url, Color.Blue) { error("unexpected viewer") } is LinkAnnotation.Url)
        }
    }
}
