package com.yugahashimoto.andcode.feature.androidcontrol

/**
 * Keeps one-time codes out of what agents read from notifications. An agent steered by a hostile
 * page or file could otherwise lift SMS or authenticator sign-in codes from `notifications_list`.
 */
object NotificationRedaction {
    const val HIDDEN_CODE = "[code hidden]"

    // Four to eight digits, optionally split by single spaces or dashes ("123456", "123 456",
    // "12-34-56"), not part of a longer number. Short numbers, amounts and times stay readable.
    private val ONE_TIME_CODE = Regex("(?<![0-9])(?:[0-9][ -]?){3,7}[0-9](?![0-9])")

    fun maskOneTimeCodes(text: String): String = ONE_TIME_CODE.replace(text, HIDDEN_CODE)
}
