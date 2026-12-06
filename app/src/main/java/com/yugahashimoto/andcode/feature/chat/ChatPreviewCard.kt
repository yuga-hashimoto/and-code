package com.yugahashimoto.andcode.feature.chat

import android.webkit.WebView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.browser.BrowserControlBar
import com.yugahashimoto.andcode.feature.browser.BrowserControlOwner
import com.yugahashimoto.andcode.feature.browser.BrowserHandoff
import com.yugahashimoto.andcode.feature.browser.GuestWebContent
import com.yugahashimoto.andcode.feature.browser.GuestWebViewLifecycle
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.StaticAssetInterceptor
import com.yugahashimoto.andcode.feature.browser.isLoopbackPreviewUrl
import com.yugahashimoto.andcode.feature.browser.staticPreviewUrl
import com.yugahashimoto.andcode.feature.browser.watchWorkspaceChanges
import java.io.File

/**
 * The live preview card. Minimize tears the WebView down and hands control back to the caller
 * (which shows a floating restore button); Expand opens the full-screen guest browser for a dev
 * server, or a full-screen overlay for a static site; Cancel removes the preview entirely.
 *
 * The card owns the WebView and, therefore, the live-reload watcher: a target change or leaving
 * composition disposes both together, so no stale view is ever reloaded.
 */
@Composable
fun ChatPreviewCard(
    target: PreviewTarget,
    isForeground: Boolean,
    workspaceDir: File?,
    onMinimize: () -> Unit,
    onExpand: (PreviewTarget) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    agentControlEnabled: Boolean = false,
    onEnableAgentControl: (() -> Unit)? = null,
) {
    var fullscreen by remember(target) { mutableStateOf(false) }
    var webView by remember(target) { mutableStateOf<WebView?>(null) }
    var currentUrl by remember(target) { mutableStateOf(initialPreviewUrl(target)) }
    val currentAgentControlEnabled by rememberUpdatedState(agentControlEnabled)

    val reloadRoot =
        when (target) {
            is PreviewTarget.Static -> File(target.rootDir)
            is PreviewTarget.Url -> workspaceDir
        }
    LaunchedEffect(target.key, reloadRoot, isForeground) {
        // Only runs while the card is open and the app is visible; minimizing, cancelling, or
        // backgrounding cancels this effect, so a hidden preview does no polling at all.
        if (isForeground && reloadRoot != null) {
            watchWorkspaceChanges(reloadRoot) { webView?.reload() }
        }
    }
    LaunchedEffect(isForeground, webView) {
        if (isForeground) webView?.onResume() else webView?.onPause()
    }

    val onCreated: (WebView?) -> Unit = { webView = it }
    val onDisposed: (WebView) -> Unit = { disposed -> if (webView === disposed) webView = null }

    // Keep one live WebView slot across card layout switches (e.g. AGENT <-> AGENT_HANDOFF)
    // so handoff and takeover preserve SPA, form, and sign-in state without reloading.
    val sharedBody =
        remember(target) {
            movableContentOf { bodyModifier: Modifier, wideViewport: Boolean ->
                PreviewBody(
                    target = target,
                    url = currentUrl,
                    modifier = bodyModifier,
                    agentControlEnabled = currentAgentControlEnabled,
                    wideViewport = wideViewport,
                    onNavigationUrlChange = { currentUrl = it },
                    onWebViewCreated = onCreated,
                    onWebViewDisposed = onDisposed,
                )
            }
        }

    if (fullscreen) {
        FullscreenPreviewDialog(
            target = target,
            agentControlEnabled = agentControlEnabled,
            onEnableAgentControl = onEnableAgentControl,
            onDismiss = { fullscreen = false },
            onReload = { webView?.reload() },
            onClose = onClose,
            body = { bodyModifier -> sharedBody(bodyModifier, false) },
        )
    } else if (useAgentBrowserInlineCard(target, agentControlEnabled, BrowserHandoff.controlOwner)) {
        AgentBrowserInlineCard(
            onReload = { webView?.reload() },
            onClose = onClose,
            onTakeControl = {
                BrowserHandoff.takeOver()
                onExpand(PreviewTarget.Url(currentUrl, agentControlled = true))
            },
            body = { bodyModifier -> sharedBody(bodyModifier, true) },
            modifier = modifier,
        )
    } else {
        StandardPreviewCard(
            target = target,
            agentControlEnabled = agentControlEnabled,
            onEnableAgentControl = onEnableAgentControl,
            onMinimize = onMinimize,
            onExpand = {
                when (target) {
                    is PreviewTarget.Static -> fullscreen = true
                    is PreviewTarget.Url -> onExpand(PreviewTarget.Url(currentUrl, agentControlled = target.agentControlled))
                }
            },
            onReload = { webView?.reload() },
            onClose = onClose,
            body = { bodyModifier -> sharedBody(bodyModifier, false) },
            modifier = modifier,
        )
    }
}

@Composable
private fun FullscreenPreviewDialog(
    target: PreviewTarget,
    agentControlEnabled: Boolean,
    onEnableAgentControl: (() -> Unit)?,
    onDismiss: () -> Unit,
    onReload: () -> Unit,
    onClose: () -> Unit,
    body: @Composable (Modifier) -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize().testTag("chat-preview-card")) {
            Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
                PreviewToolbar(
                    target = target,
                    isFullscreen = true,
                    onMinimize = null,
                    onExpand = onDismiss,
                    onReload = onReload,
                    onClose = onClose,
                )
                BrowserControlBar(
                    agentControlEnabled = agentControlEnabled,
                    onEnableAgentControl = onEnableAgentControl,
                )
                body(Modifier.weight(1f).fillMaxWidth().clipToBounds())
            }
        }
    }
}

@Composable
private fun StandardPreviewCard(
    target: PreviewTarget,
    agentControlEnabled: Boolean,
    onEnableAgentControl: (() -> Unit)?,
    onMinimize: () -> Unit,
    onExpand: () -> Unit,
    onReload: () -> Unit,
    onClose: () -> Unit,
    body: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().testTag("chat-preview-card"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
    ) {
        Column {
            PreviewToolbar(
                target = target,
                isFullscreen = false,
                onMinimize = onMinimize,
                onExpand = onExpand,
                onReload = onReload,
                onClose = onClose,
            )
            BrowserControlBar(
                agentControlEnabled = agentControlEnabled,
                onEnableAgentControl = onEnableAgentControl,
            )
            body(Modifier.fillMaxWidth().height(280.dp).clipToBounds())
        }
    }
}

@Composable
private fun AgentBrowserInlineCard(
    onReload: () -> Unit,
    onClose: () -> Unit,
    onTakeControl: () -> Unit,
    body: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewportShape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier.fillMaxWidth().testTag("chat-preview-card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .clip(viewportShape)
                        .border(
                            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)),
                            viewportShape,
                        ),
            ) {
                body(Modifier.fillMaxSize())
                OverlayCircleButton(
                    icon = Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.guest_browser_reload),
                    buttonSize = 34.dp,
                    iconSize = 18.dp,
                    containerAlpha = 0.55f,
                    onClick = onReload,
                    modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                )
                OverlayCircleButton(
                    icon = Icons.Default.Close,
                    contentDescription = stringResource(R.string.chat_preview_close),
                    buttonSize = 34.dp,
                    iconSize = 18.dp,
                    containerAlpha = 0.45f,
                    onClick = onClose,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    onClick = onTakeControl,
                    modifier = Modifier.testTag("chat-preview-take-control"),
                    shape = RoundedCornerShape(100.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(
                        text = stringResource(R.string.guest_browser_take_control),
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun OverlayCircleButton(
    icon: ImageVector,
    contentDescription: String,
    buttonSize: Dp,
    iconSize: Dp,
    containerAlpha: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.size(buttonSize),
        shape = CircleShape,
        color = Color.Black.copy(alpha = containerAlpha),
        contentColor = Color.White,
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

/**
 * Shows the compact AI-controlled inline card only while the agent owns an explicit agent-launched
 * URL preview with agent control enabled; dev-server previews and active user/handoff states keep
 * the toolbar and [BrowserControlBar].
 */
internal fun useAgentBrowserInlineCard(
    target: PreviewTarget,
    agentControlEnabled: Boolean,
    controlOwner: BrowserControlOwner,
): Boolean =
    target is PreviewTarget.Url &&
        target.agentControlled &&
        agentControlEnabled &&
        controlOwner == BrowserControlOwner.AGENT

/**
 * Builds the [PreviewTarget.Url] for an agent `browser_preview` command. Loopback URLs are
 * dev-server previews and keep the standard toolbar/control bar; public HTTPS URLs opened while
 * agent control is enabled use the compact AI inline card.
 */
internal fun agentBrowserPreviewTarget(
    url: String,
    agentControlEnabled: Boolean,
): PreviewTarget.Url =
    PreviewTarget.Url(
        url = url,
        agentControlled = agentControlEnabled && !isLoopbackPreviewUrl(url),
    )

private fun initialPreviewUrl(target: PreviewTarget): String =
    when (target) {
        is PreviewTarget.Url -> target.url
        is PreviewTarget.Static -> staticPreviewUrl(target.entry)
    }

@Composable
private fun PreviewToolbar(
    target: PreviewTarget,
    isFullscreen: Boolean,
    onMinimize: (() -> Unit)?,
    onExpand: (() -> Unit)?,
    onReload: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            Icons.Default.Language,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = target.label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onMinimize != null) {
            IconButton(onClick = onMinimize) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.chat_preview_minimize))
            }
        }
        if (onExpand != null) {
            IconButton(onClick = onExpand) {
                Icon(
                    if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.OpenInFull,
                    contentDescription =
                        stringResource(
                            if (isFullscreen) R.string.chat_preview_minimize else R.string.chat_preview_expand,
                        ),
                )
            }
        }
        IconButton(onClick = onReload) {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.guest_browser_reload))
        }
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.chat_preview_close))
        }
    }
}

@Composable
private fun PreviewBody(
    target: PreviewTarget,
    url: String,
    modifier: Modifier,
    agentControlEnabled: Boolean,
    wideViewport: Boolean = false,
    onNavigationUrlChange: (String) -> Unit,
    onWebViewCreated: (WebView?) -> Unit,
    onWebViewDisposed: (WebView) -> Unit,
) {
    var progress by remember(target) { mutableIntStateOf(0) }
    var unavailable by remember(target) { mutableStateOf(false) }

    Box(modifier = modifier) {
        if (unavailable) {
            Text(
                text = stringResource(R.string.chat_preview_unavailable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
            return@Box
        }
        val interceptor =
            remember(target) {
                (target as? PreviewTarget.Static)?.let { StaticAssetInterceptor(File(it.rootDir), it.entry) }
            }
        GuestWebContent(
            url = url,
            modifier = Modifier.fillMaxSize(),
            agentControlEnabled = agentControlEnabled,
            wideViewport = wideViewport,
            lifecycle = GuestWebViewLifecycle(onCreated = onWebViewCreated, onDisposed = onWebViewDisposed),
            interceptRequest = interceptor?.let { it::intercept },
            onProgress = { progress = it },
            onNavigationStateChange = { pageUrl, _, _ ->
                if (pageUrl.isNotBlank()) onNavigationUrlChange(pageUrl)
            },
            onUnavailable = { unavailable = true },
        )
        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
            )
        }
    }
}

/** Opens a loopback link found in an assistant message in the pinned preview. */
@Composable
fun PreviewLinkChip(
    url: String,
    onClick: (String) -> Unit,
) {
    AssistChip(
        onClick = { onClick(url) },
        label = { Text(stringResource(R.string.chat_preview_link)) },
        leadingIcon = {
            Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
        },
    )
}

/** Compact floating button shown after Minimize; tapping it restores the live preview. */
@Composable
fun FloatingPreviewButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.testTag("chat-preview-floating-button"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(
                text = stringResource(R.string.chat_preview_link),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Reopen chip shown after Cancel; picks among the session's known loopback/static targets. */
@Composable
fun PreviewReopenBar(
    targets: List<PreviewTarget>,
    onSelect: (PreviewTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        AssistChip(
            onClick = {
                if (targets.size == 1) onSelect(targets.first()) else menu = true
            },
            label = { Text(stringResource(R.string.chat_preview_link)) },
            leadingIcon = {
                Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
            },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            targets.forEach { target ->
                DropdownMenuItem(
                    text = { Text(target.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        menu = false
                        onSelect(target)
                    },
                )
            }
        }
    }
}
