package com.yugahashimoto.andcode.data.settings

import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionEffortRepositoryTest {
    @Test
    fun `sessions survive reopening and clear independently even with separators in their ids`() {
        val preferences = InMemorySharedPreferences()
        val store = SessionEffortRepository(preferences)
        val high = SessionEffort("p", "m", "high")
        val automatic = high.copy(variant = null)
        store.save("a:b", "c", high)
        store.save("a", "b:c", automatic)
        store.save("a", "c", automatic)

        val reopened = SessionEffortRepository(preferences)
        assertEquals(high, reopened.load("a:b", "c"))
        assertEquals(automatic, reopened.load("a", "b:c"))
        reopened.clear("a", "c")
        assertNull(store.load("a", "c"))
        assertEquals(high, store.load("a:b", "c"))
    }

    @Test
    fun `a malformed saved selection is ignored`() {
        val preferences = InMemorySharedPreferences()
        val store = SessionEffortRepository(preferences)
        store.save("local", "s", SessionEffort("p", "m", "high"))
        preferences.edit().apply {
            preferences.all.keys.forEach { putString(it, "{") }
        }.apply()
        assertNull(store.load("local", "s"))
        assertNull(store.loadForModel("local", "s", "p", "m"))
    }

    @Test
    fun `per-model efforts survive model switches and clearActive, and are removed by clear`() {
        val preferences = InMemorySharedPreferences()
        val store = SessionEffortRepository(preferences)
        val modelA = SessionEffort("p:1", "m:a", "high")
        val modelB = SessionEffort("p:1", "m:b", "low")

        store.save("local", "s1", modelA)
        store.clearActive("local", "s1")
        assertNull(store.load("local", "s1"))
        assertEquals(modelA, store.loadForModel("local", "s1", "p:1", "m:a"))

        store.save("local", "s1", modelB)
        assertEquals(modelB, store.load("local", "s1"))
        assertEquals(modelA, store.loadForModel("local", "s1", "p:1", "m:a"))
        assertEquals(modelB, store.loadForModel("local", "s1", "p:1", "m:b"))

        store.clear("local", "s1")
        assertNull(store.load("local", "s1"))
        assertNull(store.loadForModel("local", "s1", "p:1", "m:a"))
        assertNull(store.loadForModel("local", "s1", "p:1", "m:b"))
    }

    @Test
    fun `a record saved before per-model keys keeps its model's effort after a switch`() {
        val preferences = InMemorySharedPreferences()
        val store = SessionEffortRepository(preferences)
        val legacy = SessionEffort("p", "m:a", "high")
        // The old format kept only the active key.
        preferences.edit().putString("5:locals1", Json.encodeToString(legacy)).apply()
        assertEquals(legacy, store.load("local", "s1"))

        store.clearActive("local", "s1")

        assertNull(store.load("local", "s1"))
        assertEquals(legacy, store.loadForModel("local", "s1", "p", "m:a"))

        // Replacing an old active record with another model's keeps it too.
        preferences.edit().putString("5:locals2", Json.encodeToString(legacy)).apply()
        store.save("local", "s2", SessionEffort("p", "m:b", "low"))
        assertEquals(legacy, store.loadForModel("local", "s2", "p", "m:a"))
    }
}
