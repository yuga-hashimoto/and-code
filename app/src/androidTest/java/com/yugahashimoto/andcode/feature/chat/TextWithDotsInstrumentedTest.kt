package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextWithDotsInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun onlyTheDotsThatAreNotDueAreMissing() {
        val style = TextStyle(fontSize = 40.sp)
        var dots by mutableIntStateOf(1)
        composeRule.setContent {
            Column {
                TextWithDots(label = "Working", dotCount = { dots }, end = "  0:12", style = style, color = Color.Black)
                Text("Working...  0:12", style = style, color = Color.Black)
            }
        }

        val columns =
            (1..3).map {
                dots = it
                composeRule.waitForIdle()
                differentColumns()
            }

        assertEquals("three dots look like the plain text", emptyList<Int>(), columns[2])
        assertTrue("one dot misses more than two do: $columns", columns[0].size > columns[1].size && columns[1].isNotEmpty())
        assertTrue("the same dot is missing first and last: $columns", columns[0].containsAll(columns[1]))
        assertEquals("the end of the text moved: $columns", columns[1].last(), columns[0].last())
    }

    /** The columns of pixels in which the text with animated dots differs from the plain text under it. */
    private fun differentColumns(): List<Int> {
        val (animated, plain) =
            (0..1).map { composeRule.onAllNodesWithText("Working...  0:12")[it].captureToImage().toPixelMap() }
        return (0 until plain.width).filter { x -> (0 until plain.height).any { y -> animated[x, y] != plain[x, y] } }
    }
}
