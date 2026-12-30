package com.yugahashimoto.andcode.benchmark

import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class StartupProfileGenerator {
    @get:Rule(order = 0)
    val server = fakeOpenCodeServer()

    @get:Rule(order = 1)
    val rule = MacrobenchmarkRule()

    @Test
    fun startupAndChatNavigation() {
        uiDevice.prepareSetUpApp()

        rule.measureRepeated(
            packageName = targetPackage,
            metrics = listOf(StartupTimingMetric()),
            iterations = 5,
            startupMode = StartupMode.COLD,
        ) {
            device.allowNotifications()
            pressHome()
            startActivityAndWait()
            device.openChat()
        }
    }
}
