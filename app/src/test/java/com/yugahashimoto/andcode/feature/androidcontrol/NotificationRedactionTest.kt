package com.yugahashimoto.andcode.feature.androidcontrol

import com.yugahashimoto.andcode.feature.androidcontrol.NotificationRedaction.HIDDEN_CODE
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationRedactionTest {
    private fun mask(text: String) = NotificationRedaction.maskOneTimeCodes(text)

    @Test
    fun `one time codes are hidden`() {
        assertEquals("Your code is $HIDDEN_CODE", mask("Your code is 123456"))
        assertEquals("G-$HIDDEN_CODE is your Google verification code.", mask("G-482913 is your Google verification code."))
        assertEquals("認証コード: $HIDDEN_CODE", mask("認証コード: 123 456"))
        assertEquals("PIN $HIDDEN_CODE", mask("PIN 4821"))
        assertEquals("code $HIDDEN_CODE.", mask("code 12-34-56."))
    }

    @Test
    fun `short numbers and longer numbers stay readable`() {
        assertEquals("3 new messages", mask("3 new messages"))
        assertEquals("Meeting at 10:30", mask("Meeting at 10:30"))
        assertEquals("Total ¥12,000", mask("Total ¥12,000"))
        assertEquals("Order 1234567890 shipped", mask("Order 1234567890 shipped"))
    }
}
