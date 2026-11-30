package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers the catalogue validation that stops a chat restoring a model its runtime dropped. */
class ModelSelectionValidationTest {
    private val catalogue =
        ProviderCatalog(
            all =
                listOf(
                    OpenCodeProvider("open", models = mapOf("good" to OpenCodeModel("good"))),
                    OpenCodeProvider("empty", models = emptyMap()),
                ),
            connected = listOf("open", "empty"),
        )

    @Test
    fun `a model missing from a listed non-empty provider is detected`() {
        assertTrue(isModelMissingFromCatalogue(ModelSelection("open", "gone"), catalogue))
    }

    @Test
    fun `a listed model is not missing`() {
        assertFalse(isModelMissingFromCatalogue(ModelSelection("open", "good"), catalogue))
    }

    /**
     * An empty model map is not evidence that the selection is gone: a runtime can list a provider
     * before its models arrive, and clearing on that would wipe a valid selection mid-refresh.
     * An unknown provider is likewise unconfirmed, not missing.
     */
    @Test
    fun `an empty model map or an unlisted provider is unconfirmed`() {
        assertFalse(isModelMissingFromCatalogue(ModelSelection("empty", "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ModelSelection("unknown", "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ModelSelection(null, "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ModelSelection("open", null), catalogue))
    }

    @Test
    fun `a missing selection falls back to the saved preference when it is still listed`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertEquals(ModelSelection("open", "good"), corrected)
    }

    @Test
    fun `a missing selection falls back to no selection when the saved preference is invalid`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "also-gone",
                    ),
            )

        assertEquals(ModelSelection(null, null), corrected)
    }

    /** The picker only offers connected providers, so the fallback must not pick another. */
    @Test
    fun `a saved preference on a disconnected provider is not used`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue.copy(connected = emptyList()),
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertEquals(ModelSelection(null, null), corrected)
    }

    @Test
    fun `a valid selection is left untouched`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "good"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `a catalogue for another runtime is ignored`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-2",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `a catalogue that is still refreshing is ignored`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = true,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `a non opencode runtime is ignored`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = false,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `no catalogue means no decision`() {
        assertNull(
            selectionAfterCatalogueValidation(
                selection = ModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                isOpenCodeRuntime = true,
                catalogue = null,
            ),
        )
    }
}
