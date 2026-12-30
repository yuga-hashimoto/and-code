package com.yugahashimoto.andcode.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatDisplayMathInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun simpleMathStaysNativeAndFractionUsesTheDistributionRenderer() {
        val tex = "\\frac{a}{b}"
        val source = "\\[\n$tex\n\\]"
        var copied: String? = null
        composeRule.setContent {
            val systemClipboard = LocalClipboardManager.current
            val clipboard =
                object : ClipboardManager by systemClipboard {
                    override fun setText(annotatedString: AnnotatedString) {
                        copied = annotatedString.text
                    }
                }
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TimelineEntryRow(TimelineEntry.Body("b1", "m1", ChatPart.Text("p1", "$$\nx^2\n$$\n$source")))
            }
        }
        composeRule.onNodeWithText("x2").assertIsDisplayed()
        if (BuildConfig.FLAVOR == "fdroid") {
            composeRule.onNodeWithText(source).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(tex).assertDoesNotExist()
        } else {
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(hasContentDescription(tex)).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription(tex).assertIsDisplayed().assertHasClickAction().performClick()
            composeRule.runOnIdle { assertEquals(source, copied) }
        }
    }

    @Test
    fun simultaneousFractionsUpdateWhenFontSizeChanges() {
        val formulas = (1..6).map { "\\frac{$it}{2}" }
        val source = formulas.joinToString("\n") { "$$ $it $$" }
        val fontSize = mutableIntStateOf(16)
        composeRule.setContent {
            AndCodeTheme(uiFontSize = fontSize.intValue) {
                TimelineEntryRow(TimelineEntry.Body("b1", "m1", ChatPart.Text("p1", source)))
            }
        }

        fun widths(): List<Int> =
            formulas.map { tex ->
                val matcher = if (BuildConfig.FLAVOR == "fdroid") hasText("$$ $tex $$") else hasContentDescription(tex)
                composeRule.waitUntil(5_000) { composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNode(matcher).fetchSemanticsNode().size.width
            }

        val normal = widths()
        composeRule.runOnIdle { fontSize.intValue = 20 }
        assertTrue(normal.zip(widths()).all { (before, after) -> after > before })
    }

    @Test
    fun invalidDisplayKeepsBothDelimitersAndTheFollowingText() {
        val source = "$$\n\\frac{a}{\n$$"
        composeRule.setContent {
            TimelineEntryRow(TimelineEntry.Body("b1", "m1", ChatPart.Text("p1", "$source\nAfter")))
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText(source)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(source).assertIsDisplayed()
        composeRule.onNodeWithText("After").assertIsDisplayed()
    }
}
