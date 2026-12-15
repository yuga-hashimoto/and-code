package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollStateTest {
    @Test
    fun `empty list is considered at bottom with no overflow`() {
        val viewport =
            ChatListViewport(
                totalItemsCount = 0,
                lastVisibleItemIndex = null,
                lastVisibleItemBottomPx = null,
                viewportEndOffsetPx = 600,
                afterContentPaddingPx = 32,
            )

        assertTrue(viewport.isAtBottom())
        assertEquals(0, viewport.bottomOverflowPx())
    }

    @Test
    fun `single user bubble fully above composer is at bottom`() {
        val viewport =
            ChatListViewport(
                totalItemsCount = 1,
                lastVisibleItemIndex = 0,
                lastVisibleItemBottomPx = 240,
                viewportEndOffsetPx = 600,
                afterContentPaddingPx = 32,
            )

        assertTrue(viewport.isAtBottom())
        assertEquals(0, viewport.bottomOverflowPx())
    }

    @Test
    fun `single user bubble clipped under composer is not at bottom and reports overflow`() {
        // contentBottomPx = 432 - 32 = 400; bubble extends to 520 px -> 120 px clipped under composer.
        val viewport =
            ChatListViewport(
                totalItemsCount = 1,
                lastVisibleItemIndex = 0,
                lastVisibleItemBottomPx = 520,
                viewportEndOffsetPx = 432,
                afterContentPaddingPx = 32,
            )

        assertFalse(viewport.isAtBottom())
        assertEquals(120, viewport.bottomOverflowPx())
    }

    @Test
    fun `list scrolled above earlier items is not at bottom`() {
        val viewport =
            ChatListViewport(
                totalItemsCount = 5,
                lastVisibleItemIndex = 2,
                lastVisibleItemBottomPx = 400,
                viewportEndOffsetPx = 432,
                afterContentPaddingPx = 32,
            )

        assertFalse(viewport.isAtBottom())
        assertEquals(0, viewport.bottomOverflowPx())
    }

    @Test
    fun `last item within bottom tolerance counts as at bottom`() {
        val viewport =
            ChatListViewport(
                totalItemsCount = 3,
                lastVisibleItemIndex = 2,
                lastVisibleItemBottomPx = 403,
                viewportEndOffsetPx = 432,
                afterContentPaddingPx = 32,
            )

        assertTrue(viewport.isAtBottom(tolerancePx = 4))
    }

    @Test
    fun `opening keyboard shrinks viewport and keeps anchored chat pinned without animation lag`() {
        val initial =
            ChatScrollAnchor()
                .onLayoutChanged(viewportHeightPx = 1600, totalItemsCount = 1, isAtBottom = true)
                .anchor

        // On the frame the keyboard opens, viewport shrinks and isAtBottom flips to false before
        // any scroll runs, while the user is not dragging the list.
        val afterScrollCheck = initial.onUserScrollChanged(isUserScrolling = false, isAtBottom = false)
        assertTrue(afterScrollCheck.stickToBottom)

        val decision =
            afterScrollCheck.onLayoutChanged(
                viewportHeightPx = 700,
                totalItemsCount = 1,
                isAtBottom = false,
            )

        assertTrue(decision.shouldScroll)
        assertFalse(decision.animate)
        assertEquals(700, decision.anchor.lastViewportHeightPx)
    }

    @Test
    fun `manual upward scroll detaches anchor so keyboard open does not yank user to bottom`() {
        val initial =
            ChatScrollAnchor()
                .onLayoutChanged(viewportHeightPx = 1600, totalItemsCount = 10, isAtBottom = true)
                .anchor

        val detached = initial.onUserScrollChanged(isUserScrolling = true, isAtBottom = false)
        assertFalse(detached.stickToBottom)

        val decision =
            detached.onLayoutChanged(
                viewportHeightPx = 700,
                totalItemsCount = 10,
                isAtBottom = false,
            )

        assertFalse(decision.shouldScroll)
        assertFalse(decision.anchor.stickToBottom)
    }

    @Test
    fun `scrolling back to bottom re-attaches anchor`() {
        val detached =
            ChatScrollAnchor(stickToBottom = false, lastViewportHeightPx = 1600, lastTotalItemsCount = 10)

        val reattached = detached.onUserScrollChanged(isUserScrolling = true, isAtBottom = true)
        assertTrue(reattached.stickToBottom)
    }

    @Test
    fun `new message arriving while anchored requests animated scroll`() {
        val anchored =
            ChatScrollAnchor(stickToBottom = true, lastViewportHeightPx = 700, lastTotalItemsCount = 1)

        val decision =
            anchored.onLayoutChanged(
                viewportHeightPx = 700,
                totalItemsCount = 2,
                isAtBottom = false,
            )

        assertTrue(decision.shouldScroll)
        assertTrue(decision.animate)
        assertEquals(2, decision.anchor.lastTotalItemsCount)
    }

    @Test
    fun `opening chat with already clipped first bubble scrolls to bring it above composer`() {
        val decision =
            ChatScrollAnchor().onLayoutChanged(
                viewportHeightPx = 400,
                totalItemsCount = 1,
                isAtBottom = false,
            )

        assertTrue(decision.shouldScroll)
        assertTrue(decision.animate)
    }

    @Test
    fun `growth in the same item corrects immediately even after completion`() {
        val anchor = ChatScrollAnchor(lastViewportHeightPx = 700, lastTotalItemsCount = 2)
        for (running in listOf(true, false)) {
            val decision = anchor.onLayoutChanged(700, 2, isAtBottom = false, isRunning = running)
            assertTrue(decision.shouldScroll)
            assertFalse(decision.animate)
        }
    }

    @Test
    fun `streaming inserts follow immediately unless detached`() {
        val anchor = ChatScrollAnchor(lastViewportHeightPx = 700, lastTotalItemsCount = 2)
        val decision = anchor.onLayoutChanged(700, 3, isAtBottom = false, isRunning = true)
        assertTrue(decision.shouldScroll)
        assertFalse(decision.animate)
        val detached = anchor.onUserScrollChanged(isUserScrolling = true, isAtBottom = false)
        assertFalse(detached.onLayoutChanged(700, 3, false, true).shouldScroll)
    }
}
