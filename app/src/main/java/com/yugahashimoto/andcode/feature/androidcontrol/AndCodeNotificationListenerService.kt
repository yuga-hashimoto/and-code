package com.yugahashimoto.andcode.feature.androidcontrol

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.atomic.AtomicReference

data class ActiveNotificationInfo(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val canReply: Boolean,
)

/**
 * Opt-in NotificationListenerService that lets `and-code-android` read active notifications,
 * dismiss them, or reply to messaging notifications via [RemoteInput] when the user has granted
 * Notification Access in Android Settings and enabled Android device control in AndCode.
 *
 * Queries [getActiveNotifications] on demand instead of caching [StatusBarNotification] instances
 * in memory (avoiding retained Bitmaps and stale entries), and filters out blocked sensitive apps
 * and notifications their app marked [Notification.VISIBILITY_SECRET]. One-time codes in titles and
 * text are masked by [NotificationRedaction] before an agent sees them.
 */
class AndCodeNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instance.set(this)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance.compareAndSet(this, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance.compareAndSet(this, null)
    }

    companion object {
        private val instance = AtomicReference<AndCodeNotificationListenerService?>(null)

        fun isRunning(): Boolean = instance.get() != null

        private fun isHiddenFromAgents(sbn: StatusBarNotification): Boolean =
            AndroidUiTreeSerializer.isPackageBlocked(sbn.packageName) ||
                sbn.notification.visibility == Notification.VISIBILITY_SECRET

        fun listActive(limit: Int): List<ActiveNotificationInfo> {
            val inst = instance.get() ?: error("Notification Access is not enabled for AndCode in Android Settings")
            val source = runCatching { inst.activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
            return source
                .filterNot { isHiddenFromAgents(it) }
                .sortedByDescending { it.postTime }
                .take(limit)
                .map { sbn ->
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                    val text =
                        extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                    val canReply =
                        sbn.notification.actions.orEmpty().any { action ->
                            !action.remoteInputs.isNullOrEmpty()
                        }
                    ActiveNotificationInfo(
                        key = sbn.key,
                        packageName = sbn.packageName,
                        title = NotificationRedaction.maskOneTimeCodes(title),
                        text = NotificationRedaction.maskOneTimeCodes(text),
                        postTime = sbn.postTime,
                        canReply = canReply,
                    )
                }
        }

        fun dismiss(key: String) {
            val inst = instance.get() ?: error("Notification Access is not enabled for AndCode in Android Settings")
            inst.cancelNotification(key)
        }

        fun reply(
            key: String,
            text: String,
        ) {
            val inst = instance.get() ?: error("Notification Access is not enabled for AndCode in Android Settings")
            val sbn =
                runCatching { inst.activeNotifications?.firstOrNull { it.key == key } }.getOrNull()
                    ?: throw IllegalArgumentException("no active notification found for key: $key")
            check(!isHiddenFromAgents(sbn)) {
                "notification reply is blocked for sensitive package or secret notification: ${sbn.packageName}"
            }
            val replyAction =
                sbn.notification.actions.orEmpty().firstOrNull { !it.remoteInputs.isNullOrEmpty() }
                    ?: throw IllegalArgumentException("notification does not support inline reply")
            val pendingIntent = replyAction.actionIntent ?: error("reply action has no PendingIntent")
            val remoteInputs = replyAction.remoteInputs ?: error("reply action has no RemoteInput")
            val intent = Intent()
            val bundle =
                Bundle().apply {
                    remoteInputs.forEach { input -> putCharSequence(input.resultKey, text) }
                }
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
            try {
                pendingIntent.send(inst, 0, intent)
            } catch (e: PendingIntent.CanceledException) {
                error("reply PendingIntent was cancelled: ${e.message}")
            }
        }
    }
}
