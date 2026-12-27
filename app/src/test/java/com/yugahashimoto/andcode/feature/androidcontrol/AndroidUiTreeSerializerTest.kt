package com.yugahashimoto.andcode.feature.androidcontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUiTreeSerializerTest {
    private fun node(
        packageName: String? = "com.example.app",
        className: String? = "android.widget.TextView",
        text: String? = null,
        desc: String? = null,
        id: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        isPassword: Boolean = false,
        children: List<UiNodeSnapshot> = emptyList(),
    ) = UiNodeSnapshot(
        className = className,
        packageName = packageName,
        text = text,
        contentDescription = desc,
        resourceId = id,
        left = 10,
        top = 20,
        right = 110,
        bottom = 60,
        clickable = clickable,
        editable = editable,
        scrollable = false,
        checked = false,
        focused = false,
        isPassword = isPassword,
        children = children,
    )

    @Test
    fun `password fields are redacted and normal nodes include bounds and center`() {
        val root =
            node(
                className = "android.widget.LinearLayout",
                children =
                    listOf(
                        node(text = "Sign in", clickable = true, id = "com.example.app:id/btn_login"),
                        node(text = "super-secret-password", desc = "secret-desc", editable = true, isPassword = true),
                        node(packageName = "com.x8bit.bitwarden", text = "Autofill Vault", clickable = true),
                    ),
            )

        val json = AndroidUiTreeSerializer.serialize(root)
        assertEquals("com.example.app", json.getString("packageName"))
        assertEquals(2, json.getInt("count"))
        assertFalse(json.getBoolean("truncated"))
        assertFalse(json.toString().contains("super-secret-password"))
        assertFalse(json.toString().contains("secret-desc"))
        assertFalse(json.toString().contains("Autofill Vault"))

        val elements = json.getJSONArray("elements")
        assertEquals("Sign in", elements.getJSONObject(0).getString("text"))
        assertEquals(60, elements.getJSONObject(0).getJSONArray("center").getInt(0))
        assertEquals(40, elements.getJSONObject(0).getJSONArray("center").getInt(1))

        assertEquals(AndroidUiTreeSerializer.REDACTED_TEXT, elements.getJSONObject(1).getString("text"))
        assertTrue(elements.getJSONObject(1).getBoolean("password"))
    }

    @Test
    fun `sensitive packages like password managers are blocked`() {
        val blocked = node(packageName = "com.x8bit.bitwarden", text = "Vault")
        assertThrows(IllegalArgumentException::class.java) {
            AndroidUiTreeSerializer.serialize(blocked)
        }
        assertTrue(AndroidUiTreeSerializer.isPackageBlocked("com.onepassword.android"))
        assertFalse(AndroidUiTreeSerializer.isPackageBlocked("com.example.app"))
    }

    @Test
    fun `andcode self package is only blocked when privileged modes are active`() {
        val previous = AndroidUiTreeSerializer.isSelfPackageBlocked()
        try {
            AndroidUiTreeSerializer.setBlockSelfPackage(false)
            assertFalse(AndroidUiTreeSerializer.isPackageBlocked("com.yugahashimoto.andcode"))
            assertFalse(AndroidUiTreeSerializer.isPackageBlocked("com.yugahashimoto.andcode.debug"))

            AndroidUiTreeSerializer.setBlockSelfPackage(true)
            assertTrue(AndroidUiTreeSerializer.isPackageBlocked("com.yugahashimoto.andcode"))
            assertTrue(AndroidUiTreeSerializer.isPackageBlocked("com.yugahashimoto.andcode.debug"))
            assertThrows(IllegalArgumentException::class.java) {
                AndroidUiTreeSerializer.serialize(node(packageName = "com.yugahashimoto.andcode", text = "Settings"))
            }
        } finally {
            AndroidUiTreeSerializer.setBlockSelfPackage(previous)
        }
    }
}
