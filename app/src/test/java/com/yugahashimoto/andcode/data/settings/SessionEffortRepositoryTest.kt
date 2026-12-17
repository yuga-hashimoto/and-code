package com.yugahashimoto.andcode.data.settings

import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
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
        preferences.edit().putString(preferences.all.keys.single(), "{").apply()
        assertNull(store.load("local", "s"))
    }
}
