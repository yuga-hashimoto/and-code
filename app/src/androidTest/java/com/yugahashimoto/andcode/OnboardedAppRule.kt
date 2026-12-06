package com.yugahashimoto.andcode

import androidx.test.platform.app.InstrumentationRegistry
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.settings.BuiltInMcpOptInCatalog
import org.junit.rules.ExternalResource

/**
 * Puts the app in the state of someone who has finished setup, so [MainActivity] opens on the chat
 * screen instead of onboarding: a saved remote connection, onboarding marked complete and the
 * GitHub star prompt already handled. A fresh install on a test device has none of that, and the
 * star prompt would sit over the screen. The connection points at a closed local port; the tests
 * that use this rule only need the chat screen, not a server. Everything is put back afterwards.
 *
 * Order it outside the compose rule (`@get:Rule(order = 0)`), so the state is in place before the
 * activity starts.
 */
class OnboardedAppRule : ExternalResource() {
    private val app: AndCodeApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AndCodeApplication
    private var hadConnection = false
    private var onboardingCompleted = false
    private var starPromptShown = false
    private var promptedMcpOptInIds: Set<String> = emptySet()

    override fun before() {
        val settings = app.settings
        hadConnection = settings.connections().any { it.id == CONNECTION_ID }
        onboardingCompleted = settings.onboardingCompleted
        starPromptShown = settings.githubStarPromptShown
        promptedMcpOptInIds = settings.promptedMcpOptInIds
        settings.upsertConnection(ConnectionProfile(id = CONNECTION_ID, name = "Instrumented test", baseUrl = "http://127.0.0.1:9"))
        settings.onboardingCompleted = true
        settings.githubStarPromptShown = true
        BuiltInMcpOptInCatalog.entries.forEach { app.preferences.markMcpOptInPrompted(it.id) }
    }

    override fun after() {
        val settings = app.settings
        if (!hadConnection) settings.deleteConnection(CONNECTION_ID)
        settings.onboardingCompleted = onboardingCompleted
        settings.githubStarPromptShown = starPromptShown
        app.preferences.setPromptedMcpOptInIds(promptedMcpOptInIds)
    }

    private companion object {
        const val CONNECTION_ID = "instrumented-test-connection"
    }
}
