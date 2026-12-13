package com.yugahashimoto.andcode.feature.todooverlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Draws the floating todo card in a [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY] window
 * while the controller's view state is visible, so the agent's progress stays on screen after it
 * switches the user into another app.
 *
 * Plain views rather than Compose: a service has no composition lifecycle to drive, and building
 * the card from widgets keeps every failure mode local - a refused add, a revoked permission, a
 * dead window manager all degrade to "no card" here instead of a crashed session.
 */
class FloatingTodoOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var controller: FloatingTodoOverlayController? = null
    private var overlayView: View? = null
    private var shownState: FloatingTodoViewState? = null
    private var expanded = false
    private var pendingState: FloatingTodoViewState? = null
    private var pendingAttempts = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as? AndCodeApplication
        val overlayController = runCatching { app?.floatingTodoOverlay }.getOrNull()
        if (overlayController == null) {
            stopSelf()
            return
        }
        controller = overlayController
        overlayController.onServiceStarted()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        scope.launch {
            overlayController.viewState.collect { state -> render(state) }
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_STICKY

    override fun onDestroy() {
        removeOverlay()
        scope.cancel()
        controller?.onServiceStopped()
        super.onDestroy()
    }

    private fun render(
        state: FloatingTodoViewState?,
        force: Boolean = false,
    ) {
        // The whole body is guarded, view construction included: nothing the overlay does may
        // take the running session down, whatever the window manager decides today.
        runCatching { renderInternal(state, force) }
            .onFailure { error -> Log.w(TAG, "Floating todo overlay render failed", error) }
    }

    private fun renderInternal(
        state: FloatingTodoViewState?,
        force: Boolean,
    ) {
        if (state == null) {
            expanded = false
            shownState = null
            pendingState = null
            pendingAttempts = 0
            removeOverlay()
            return
        }
        if (state.entryId != shownState?.entryId) expanded = false
        if (!force && overlayView != null && state == shownState) return
        shownState = state
        if (!canDrawOverlays(this)) {
            removeOverlay()
            scheduleRetry(state)
            return
        }
        val manager = windowManager ?: return
        val view = buildCard(state)
        removeOverlay()
        val added =
            runCatching { manager.addView(view, layoutParams()) }
                .onFailure { error -> Log.w(TAG, "Floating todo overlay was not added", error) }
                .isSuccess
        overlayView = if (added) view else null
        if (added) {
            pendingState = null
            pendingAttempts = 0
        } else {
            scheduleRetry(state)
        }
    }

    /**
     * Retries a refused add a few times: the controller's state flow conflates an unchanged state,
     * so without this a transient failure would wait for the next todo update to show the card.
     */
    private fun scheduleRetry(state: FloatingTodoViewState) {
        if (pendingState != state) pendingAttempts = 0
        pendingState = state
        if (pendingAttempts >= MAX_ADD_ATTEMPTS) return
        pendingAttempts++
        scope.launch {
            delay(ADD_RETRY_MS)
            val pending = pendingState
            if (pending != null && overlayView == null) render(pending, force = true)
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching { windowManager?.removeView(view) }
    }

    private fun buildCard(state: FloatingTodoViewState): View {
        val card =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBackground()
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { openChat(state.sessionId, state.runtimeId) }
            }
        card.addView(headerRow(state))
        card.addView(progressBar(state))
        val current = if (!expanded) state.currentTask else null
        if (current != null) card.addView(currentTaskView(current))
        if (expanded) card.addView(expandedList(state))
        return card
    }

    private fun headerRow(state: FloatingTodoViewState): View {
        val onSurface = themeColor(android.R.attr.textColorPrimary, FALLBACK_ON_SURFACE)
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val progress =
            TextView(this).apply {
                text = getString(R.string.todo_timeline_progress, state.completedCount, state.totalCount)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(onSurface)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        row.addView(progress)
        row.addView(expandToggle(state))
        row.addView(dismissButton(state.entryId))
        return row
    }

    private fun expandToggle(state: FloatingTodoViewState): View =
        TextView(this).apply {
            text = if (expanded) "▲" else "▼"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(themeColor(android.R.attr.textColorSecondary, FALLBACK_ON_SURFACE))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            contentDescription = getString(if (expanded) R.string.floating_todo_overlay_collapse else R.string.floating_todo_overlay_expand)
            setOnClickListener {
                expanded = !expanded
                render(state, force = true)
            }
        }

    private fun dismissButton(entryId: String): View =
        TextView(this).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(themeColor(android.R.attr.textColorSecondary, FALLBACK_ON_SURFACE))
            setPadding(dp(8), dp(2), dp(4), dp(2))
            contentDescription = getString(R.string.todo_bar_dismiss)
            setOnClickListener {
                controller?.dismiss(entryId)
                expanded = false
                shownState = null
                pendingState = null
                pendingAttempts = 0
                removeOverlay()
            }
        }

    private fun progressBar(state: FloatingTodoViewState): View {
        val primary = themeColor(android.R.attr.colorAccent, FALLBACK_PRIMARY)
        return ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = state.totalCount.coerceAtLeast(1)
            progress = state.completedCount
            progressTintList = ColorStateList.valueOf(primary)
            layoutParams =
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply {
                    topMargin = dp(6)
                }
        }
    }

    private fun currentTaskView(current: String): View =
        TextView(this).apply {
            text = current
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(themeColor(android.R.attr.textColorSecondary, FALLBACK_ON_SURFACE))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams =
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                }
        }

    private fun expandedList(state: FloatingTodoViewState): View {
        val list =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
        state.todos.forEach { todo -> list.addView(todoRow(todo.content, todo.status)) }
        // Long lists must stay reachable: the scroll view wraps the list's height up to a cap,
        // applied once the list has been measured instead of clipping whatever does not fit.
        val scroll =
            ScrollView(this).apply {
                layoutParams =
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    }
                addView(list)
            }
        list.post {
            val maxHeight = (resources.displayMetrics.heightPixels * MAX_EXPANDED_LIST_HEIGHT_FRACTION).toInt()
            scroll.layoutParams.height = min(list.height, maxHeight)
            scroll.requestLayout()
        }
        return scroll
    }

    private fun todoRow(
        content: String,
        status: String,
    ): View {
        val isCompleted = status == "completed"
        val isInProgress = status == "in_progress"
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
        val marker =
            TextView(this).apply {
                text =
                    if (isCompleted) {
                        "✓"
                    } else if (isInProgress) {
                        "▸"
                    } else {
                        "○"
                    }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(
                    themeColor(
                        when {
                            isCompleted -> android.R.attr.colorAccent
                            isInProgress -> android.R.attr.colorAccent
                            else -> android.R.attr.textColorSecondary
                        },
                        FALLBACK_ON_SURFACE,
                    ),
                )
                setPadding(0, 0, dp(8), 0)
            }
        row.addView(marker)
        val label =
            TextView(this).apply {
                text = content
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(
                    themeColor(
                        if (isCompleted) {
                            android.R.attr.textColorSecondary
                        } else {
                            android.R.attr.textColorPrimary
                        },
                        FALLBACK_ON_SURFACE,
                    ),
                )
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                if (isCompleted) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        row.addView(label)
        return row
    }

    private fun openChat(
        sessionId: String?,
        runtimeId: String?,
    ) {
        val intent =
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                // Bringing the task forward alone could land on Settings if the user left it
                // there mid-run; the session extra takes them straight back to this chat.
                sessionId?.takeIf { it.isNotBlank() }?.let {
                    putExtra(RuntimeNotificationHelper.EXTRA_TARGET_SESSION_ID, it)
                }
                runtimeId?.takeIf { it.isNotBlank() }?.let {
                    putExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID, it)
                }
            }
        runCatching { startActivity(intent) }
            .onFailure { error -> Log.w(TAG, "Floating todo overlay could not open the chat", error) }
    }

    private fun layoutParams(): WindowManager.LayoutParams {
        val width = (resources.displayMetrics.widthPixels * WIDTH_FRACTION).toInt()
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(12)
        }
    }

    private fun cardBackground(): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(themeColor(android.R.attr.colorBackground, FALLBACK_SURFACE))
            setStroke(dp(1), themeColor(android.R.attr.textColorSecondary, FALLBACK_ON_SURFACE))
        }

    private fun themeColor(
        attr: Int,
        fallback: Int,
    ): Int {
        val typed = TypedValue()
        if (!theme.resolveAttribute(attr, typed, true)) return fallback
        return if (typed.resourceId != 0) {
            runCatching { ContextCompat.getColorStateList(this, typed.resourceId)?.defaultColor }.getOrNull()
                ?: fallback
        } else if (typed.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            typed.data
        } else {
            fallback
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private companion object {
        const val TAG = "FloatingTodoOverlay"
        const val WIDTH_FRACTION = 0.92f
        const val MAX_EXPANDED_LIST_HEIGHT_FRACTION = 0.45f
        const val ADD_RETRY_MS = 3_000L
        const val MAX_ADD_ATTEMPTS = 3
        const val FALLBACK_SURFACE = 0xFF2B2B2B.toInt()
        const val FALLBACK_ON_SURFACE = 0xFFE8E8E8.toInt()
        const val FALLBACK_PRIMARY = 0xFF7FB2F0.toInt()
    }
}
