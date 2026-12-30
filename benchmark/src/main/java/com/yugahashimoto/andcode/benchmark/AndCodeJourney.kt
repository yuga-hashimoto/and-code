package com.yugahashimoto.andcode.benchmark

import android.widget.EditText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.regex.Pattern

private const val SERVER_PORT = 4096
private const val TIMEOUT_MS = 20_000L
private const val DIALOG_TIMEOUT_MS = 2_000L
private const val MAX_MCP_OFFERS = 10

// The UI is found by its English texts, which is what the managed device shows.
private const val ONBOARDING_TITLE = "Welcome to AndCode"
private const val STAR_PROMPT_LATER = "Maybe later"
private const val CHAT_WELCOME = "What should we work on?"
private const val MCP_OFFER_DECLINE = "Keep off"

internal val targetPackage: String
    get() =
        InstrumentationRegistry.getArguments().getString("targetAppId")
            ?: "com.yugahashimoto.andcode"

internal val uiDevice: UiDevice
    get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

/**
 * Just enough of an OpenCode server, on the device's loopback address, for the app to save a remote
 * connection and open the chat: it is healthy and has no sessions. Everything else is not found.
 * The chat is only reachable with a connection or an installed agent, and the second cannot be had
 * on an emulator in a test. The port is fixed, so that a saved connection stays valid between tests.
 */
internal fun fakeOpenCodeServer(): MockWebServer =
    MockWebServer().apply {
        dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.path?.substringBefore('?')) {
                        "/global/health" -> MockResponse().setBody("""{"healthy":true,"version":"1.0.0"}""")
                        "/session" -> MockResponse().setBody("[]")
                        else -> MockResponse().setResponseCode(404)
                    }
            }
        start(InetAddress.getByName("127.0.0.1"), SERVER_PORT)
    }

/**
 * Waits for [selector] and fails the run when it never shows, so no screen is skipped silently. The
 * failure carries the view hierarchy, to show what was there instead.
 */
internal fun UiDevice.require(selector: BySelector): UiObject2 =
    checkNotNull(wait(Until.findObject(selector), TIMEOUT_MS)) {
        "Not on screen after $TIMEOUT_MS ms: $selector\n${hierarchy()}"
    }

private fun UiDevice.hierarchy(): String = ByteArrayOutputStream().also(::dumpWindowHierarchy).toString()

/**
 * The app asks for this on every start until it has it, and the system dialog hides everything else.
 * Clearing the app's data takes it away again, so it is granted before each start.
 */
internal fun UiDevice.allowNotifications() {
    executeShellCommand("pm grant $targetPackage android.permission.POST_NOTIFICATIONS")
}

/** Clears the app's data, so that its next start is a first run. */
internal fun UiDevice.resetApp() {
    executeShellCommand("pm clear $targetPackage")
    allowNotifications()
}

/** Resets the app and sets it up outside of a measurement, so that its next start opens the chat. */
internal fun UiDevice.prepareSetUpApp() {
    resetApp()
    executeShellCommand("am start -W -n $targetPackage/com.yugahashimoto.andcode.MainActivity")
    completeSetup()
    openChat()
}

/**
 * Takes the first run of the app that was just started through the setup, by connecting to
 * [fakeOpenCodeServer]. Fails when the app is set up already.
 */
internal fun UiDevice.completeSetup() {
    require(By.text(STAR_PROMPT_LATER)).click()
    require(By.text(ONBOARDING_TITLE))
    connectToFakeServer()
}

/** Ends on the chat screen of an app that is set up. Fails when the app shows the setup instead. */
internal fun UiDevice.openChat() {
    require(anyOf(CHAT_WELCOME, MCP_OFFER_DECLINE))
    // The offers to turn on the built-in MCP servers come up over the chat, one after another, and
    // hide it while they are open.
    var offers = 0
    while (true) {
        val decline = wait(Until.findObject(By.text(MCP_OFFER_DECLINE)), DIALOG_TIMEOUT_MS) ?: break
        check(++offers <= MAX_MCP_OFFERS) { "The MCP offers do not end\n${hierarchy()}" }
        decline.click()
        waitForIdle()
    }
    require(By.text(CHAT_WELCOME))
}

private fun anyOf(vararg texts: String): BySelector = By.text(Pattern.compile(texts.joinToString("|", transform = Pattern::quote)))

private fun UiDevice.connectToFakeServer() {
    val remote = "Connect to a PC or Mac"
    require(By.text(remote)).click()
    // The button at the bottom takes over the words of the card: wait for its own to go.
    check(wait(Until.gone(By.text("Start setup on Android")), TIMEOUT_MS)) { "The remote option was not selected" }
    findObjects(By.text(remote)).maxBy { it.visibleBounds.bottom }.click()
    require(By.text("Connect to PC/Mac"))
    fill("Display name", "Baseline profile")
    fill("OpenCode server URL", "127.0.0.1:$SERVER_PORT")
    // On three-button navigation the button at the bottom sits behind the system bar. With the
    // keyboard up it is moved above it.
    require(fieldLabelled("OpenCode server URL")).click()
    waitForIdle()
    require(By.text("Test connection")).click()
    require(By.text("Save this connection")).click()
}

private fun UiDevice.fill(
    label: String,
    value: String,
) {
    val field = fieldLabelled(label)
    val target =
        findObject(field)
            ?: require(By.scrollable(true)).scrollUntil(Direction.DOWN, Until.findObject(field))
    checkNotNull(target) { "No field labelled $label" }.text = value
    waitForIdle()
}

// The label is part of the field it names, so this matches that one field and no other.
private fun fieldLabelled(label: String): BySelector = By.clazz(EditText::class.java).hasDescendant(By.text(label))
