package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeModelLimit
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderCatalogDetailsTest {
    private val levels = mapOf("low" to JsonObject(emptyMap()), "high" to JsonObject(emptyMap()))
    private val detailed = OpenCodeModel(id = "m", providerId = "p", limit = OpenCodeModelLimit(context = 1000), variants = levels)
    private val bare = OpenCodeModel(id = "m", providerId = "p")

    private fun catalog(vararg models: OpenCodeModel) =
        ProviderCatalog(all = listOf(OpenCodeProvider(id = "p", models = models.associateBy { it.id })), connected = listOf("p"))

    @Test
    fun `a model that comes back bare keeps the levels and limits it had`() {
        val merged = catalog(bare).keepingModelDetailsFrom(catalog(detailed))
        assertEquals(detailed, merged.all.single().models["m"])
    }

    @Test
    fun `a full answer replaces what was known`() {
        val fresh = detailed.copy(variants = mapOf("max" to JsonObject(emptyMap())))
        val merged = catalog(fresh).keepingModelDetailsFrom(catalog(detailed))
        assertEquals(fresh, merged.all.single().models["m"])
    }

    @Test
    fun `models and providers the previous catalogue did not know are left as they came`() {
        val other = OpenCodeModel(id = "n", providerId = "p")
        val merged = catalog(bare, other).keepingModelDetailsFrom(ProviderCatalog())
        assertEquals(catalog(bare, other), merged)
        val withNew = catalog(bare, other).keepingModelDetailsFrom(catalog(detailed))
        assertEquals(other, withNew.all.single().models["n"])
    }
}
