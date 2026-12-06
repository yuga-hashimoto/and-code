package com.yugahashimoto.andcode.feature.browser

import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.browser.GuestBrowserLastUrl

/** In-app browser for pages served inside the guest runtime (e.g. http://127.0.0.1:PORT/). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GuestBrowserScreen(
    initialUrl: String,
    onBack: () -> Unit,
    agentControlEnabled: Boolean = false,
    onEnableAgentControl: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lastUrl = remember(context) { GuestBrowserLastUrl.create(context) }
    // An explicit URL (agent `browser_show`, a preview handoff) wins; otherwise resume the page the
    // user was last on instead of opening blank.
    val startUrl = remember(initialUrl, lastUrl) { initialUrl.ifBlank { lastUrl.load().orEmpty() } }
    var urlInput by rememberSaveable { mutableStateOf(startUrl) }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var webViewUnavailable by remember { mutableStateOf(false) }

    val exitBrowser = {
        BrowserHandoff.releaseUserTakeover()
        onBack()
    }

    BackHandler {
        val view = webView
        if (view != null && view.canGoBack()) {
            view.goBack()
        } else {
            exitBrowser()
        }
    }

    Scaffold(
        // The window is drawn edge-to-edge (MainActivity), so it no longer shrinks for the keyboard.
        modifier = Modifier.imePadding(),
        topBar = {
            GuestBrowserTopBar(
                canGoBack = canGoBack,
                canGoForward = canGoForward,
                onBack = exitBrowser,
                onHistoryBack = { webView?.goBack() },
                onForward = { webView?.goForward() },
                onReload = { webView?.reload() },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            BrowserControlBar(
                agentControlEnabled = agentControlEnabled,
                onEnableAgentControl = onEnableAgentControl,
            )
            if (!webViewUnavailable) {
                GuestBrowserUrlBar(
                    urlInput = urlInput,
                    onUrlChange = { urlInput = it },
                    onGo = { webView?.loadUrl(normalizeGuestUrl(urlInput)) },
                )
            }
            if (progress in 1..99) {
                LinearProgressIndicator(progress = { progress / 100f })
            }
            if (webViewUnavailable) {
                WebViewUnavailableNotice(modifier = Modifier.weight(1f).fillMaxWidth())
            } else {
                GuestWebContent(
                    url = startUrl,
                    modifier = Modifier.weight(1f).clipToBounds(),
                    agentControlEnabled = agentControlEnabled,
                    lifecycle = GuestWebViewLifecycle(onCreated = { webView = it }),
                    onProgress = { progress = it },
                    onNavigationStateChange = { url, back, forward ->
                        urlInput = url
                        lastUrl.save(url)
                        canGoBack = back
                        canGoForward = forward
                    },
                    onUnavailable = { webViewUnavailable = true },
                )
            }
        }
    }
}

/** Shown instead of the page when the system WebView cannot start, which the app cannot repair. */
@Composable
private fun WebViewUnavailableNotice(modifier: Modifier = Modifier) {
    Box(modifier = modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.guest_browser_webview_unavailable),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Shown while the agent has handed the page to the user. The page stays live underneath, so the
 * user can sign in (or do any other step only they can do) and then give control back in one tap.
 */
@Composable
internal fun GuestBrowserHandoffBanner(
    onHandBack: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.guest_browser_handoff_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.guest_browser_handoff_body),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.guest_browser_handoff_cancel))
            }
            Button(onClick = onHandBack, modifier = Modifier.padding(start = 8.dp)) {
                Text(stringResource(R.string.guest_browser_handoff_done))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GuestBrowserTopBar(
    canGoBack: Boolean,
    canGoForward: Boolean,
    onBack: () -> Unit,
    onHistoryBack: () -> Unit,
    onForward: () -> Unit,
    onReload: () -> Unit,
) {
    TopAppBar(
        title = { Text(stringResource(R.string.guest_browser_title)) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.nav_back),
                )
            }
        },
        actions = {
            IconButton(enabled = canGoBack, onClick = onHistoryBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.guest_browser_back),
                )
            }
            IconButton(enabled = canGoForward, onClick = onForward) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = stringResource(R.string.guest_browser_forward),
                )
            }
            IconButton(onClick = onReload) {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.guest_browser_reload),
                )
            }
        },
    )
}

@Composable
private fun GuestBrowserUrlBar(
    urlInput: String,
    onUrlChange: (String) -> Unit,
    onGo: () -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        OutlinedTextField(
            value = urlInput,
            onValueChange = onUrlChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            placeholder = { Text(stringResource(R.string.guest_browser_url_hint)) },
        )
        Button(onClick = onGo, modifier = Modifier.padding(start = 8.dp)) {
            Text(stringResource(R.string.guest_browser_go))
        }
    }
}
