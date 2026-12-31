package com.yugahashimoto.andcode.benchmark

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class BaselineProfileGenerator {
    @get:Rule(order = 0)
    val server = fakeOpenCodeServer()

    @get:Rule(order = 1)
    val rule = BaselineProfileRule()

    /** A cold start of an app that is already set up. Only this goes into the start-up profile. */
    @Test
    fun startup() {
        uiDevice.prepareSetUpApp()

        rule.collect(packageName = targetPackage, includeInStartupProfile = true) {
            device.allowNotifications()
            pressHome()
            startActivityAndWait()
            device.openChat()
        }
    }

    /** The first run through the setup, then the drawer and the settings. */
    @Test
    fun firstRunAndNavigation() {
        uiDevice.resetApp()
        // The app's data stays between the repetitions, so only the first one sees the setup.
        var firstRun = true

        rule.collect(packageName = targetPackage) {
            device.allowNotifications()
            pressHome()
            startActivityAndWait()
            if (firstRun) device.completeSetup()
            firstRun = false
            device.openChat()
            device.require(By.desc("Menu")).click()
            device.require(By.text("Settings")).click()
            device.require(By.text("Digital assistant"))
        }
    }
}
