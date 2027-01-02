package com.yugahashimoto.andcode.core

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityLaunchTest {
    @Test
    fun `launchSafely reports a successful launch`() {
        val inputs = mutableListOf<String>()
        val launcher = FakeLauncher { input -> inputs += input }

        assertTrue(launcher.launchSafely("open"))
        assertEquals(listOf("open"), inputs)
    }

    @Test
    fun `launchSafely returns false when no activity handles the intent`() {
        val launcher = FakeLauncher { throw ActivityNotFoundException("no app") }

        assertFalse(launcher.launchSafely("open"))
    }

    @Test
    fun `launchSafely lets other failures propagate`() {
        val launcher = FakeLauncher { throw IllegalStateException("boom") }

        val error =
            assertThrows(IllegalStateException::class.java) {
                launcher.launchSafely("open")
            }
        assertEquals("boom", error.message)
    }

    private class FakeLauncher(
        private val onLaunch: (String) -> Unit,
    ) : ActivityResultLauncher<String>() {
        override fun launch(
            input: String,
            options: ActivityOptionsCompat?,
        ) {
            if (options == null) onLaunch(input) else error("unexpected options")
        }

        override fun unregister() = Unit

        override val contract: ActivityResultContract<String, *> = EmptyContract

        private companion object {
            val EmptyContract =
                object : ActivityResultContract<String, Unit>() {
                    override fun createIntent(
                        context: Context,
                        input: String,
                    ): Intent = Intent()

                    override fun parseResult(
                        resultCode: Int,
                        intent: Intent?,
                    ): Unit = Unit
                }
        }
    }
}
