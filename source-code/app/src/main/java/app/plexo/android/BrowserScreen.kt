package app.plexo.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.plexo.android.adblock.AdBlockSettings
import app.plexo.android.adblock.AdBlocker
import app.plexo.android.adblock.PageContext
import app.plexo.android.download.Probe

/** A download the browser caught: the file's address plus the headers that make it work (login cookies). */
class CaughtDownload(val url: String, val name: String, val headers: Map<String, String>)

/** One browser tab: what its address bar and buttons show. */
class BrowserState {
    var address by mutableStateOf("")
    var title by mutableStateOf("")
    var progress by mutableIntStateOf(100)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    /** Requests the ad blocker stopped on the current page. */
    var blocked by mutableIntStateOf(0)

    /** A short name for the tab strip. */
    val label: String
        get() = title.ifBlank { address.substringAfter("://").substringBefore('/').ifBlank { "New tab" } }
}

class BrowserTab(val webView: WebView, val state: BrowserState)

private const val HOME = "https://duckduckgo.com/"

/** All open tabs. Their pages stay loaded while the user is on the Downloads tab. */
class BrowserTabs(private val context: Context, private val onCaught: (CaughtDownload) -> Unit) {
    val tabs = mutableStateListOf<BrowserTab>()
    var current by mutableIntStateOf(0)

    val active: BrowserTab get() = tabs[current.coerceIn(0, tabs.lastIndex)]

    private var showing = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** A web view is heavy, so the first tab is made when the browser is first shown. */
    fun openHome() {
        open(HOME)
    }

    /** Pages rest while the browser isn't on screen: no scripts, animations or video using the battery. */
    fun setShowing(show: Boolean) {
        showing = show
        tabs.forEach { if (show) it.webView.onResume() else it.webView.onPause() }
        // Timers are paused for all web views at once, through any of them.
        tabs.firstOrNull()?.webView?.let { if (show) it.resumeTimers() else it.pauseTimers() }
    }

    /** Opens [url] in a new tab and shows it. A null url leaves the tab for the caller to fill (pop-ups). */
    fun open(url: String?): BrowserTab {
        val state = BrowserState()
        val page = PageContext { count -> mainHandler.post { state.blocked = count } }
        val tab = BrowserTab(createWebView(state, page), state)
        tabs.add(tab)
        current = tabs.lastIndex
        if (showing) tab.webView.resumeTimers() // may still be paused from an earlier set of tabs
        url?.let { tab.webView.loadUrl(it) }
        return tab
    }

    fun select(index: Int) {
        current = index.coerceIn(0, tabs.lastIndex)
    }

    fun close(index: Int) {
        if (index !in tabs.indices) return
        discard(tabs.removeAt(index))
        if (tabs.isEmpty()) {
            open(HOME)
        } else {
            // Tabs after the closed one shift down; closing the open tab shows the one that took its place.
            current = (if (index < current) current - 1 else current).coerceAtMost(tabs.lastIndex)
        }
    }

    fun destroyAll() {
        tabs.forEach { discard(it) }
        tabs.clear()
    }

    /** A WebView that is still on screen can't be destroyed (that crashed when the last tab closed). */
    private fun discard(tab: BrowserTab) {
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        tab.webView.stopLoading()
        tab.webView.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(state: BrowserState, page: PageContext): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.setSupportMultipleWindows(true) // links that open in a new window become new tabs
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        val view = this
        fun sync(url: String?) {
            url?.let { state.address = it }
            state.canGoBack = view.canGoBack()
            state.canGoForward = view.canGoForward()
        }
        // Hiding ad elements: a script at the start of each page asks the app which elements to hide.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            WebViewCompat.addWebMessageListener(this, "plexoAB", setOf("*")) { _, message, sourceOrigin, isMainFrame, reply ->
                if (isMainFrame) AdBlocker.onPageMessage(message.data, sourceOrigin.host)?.let { reply.postMessage(it) }
            }
            WebViewCompat.addDocumentStartJavaScript(this, AdBlocker.PAGE_SCRIPT, setOf("*"))
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                AdBlocker.intercept(request, page)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme
                return scheme != "http" && scheme != "https" // don't launch other apps from web pages
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = sync(url)
            override fun onPageFinished(view: WebView, url: String?) = sync(url)
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = sync(url)
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                state.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                state.title = title.orEmpty()
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val newTab = open(null)
                (resultMsg.obj as WebView.WebViewTransport).webView = newTab.webView
                resultMsg.sendToTarget()
                return true
            }
        }
        setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (url.startsWith("http://") || url.startsWith("https://")) {
                var name = Probe.fileName(contentDisposition, url)
                if (!name.contains('.')) {
                    MimeTypeMap.getSingleton().getExtensionFromMimeType(mimetype)?.let { name = "$name.$it" }
                }
                val headers = buildMap {
                    put("User-Agent", userAgent)
                    CookieManager.getInstance().getCookie(url)?.let { put("Cookie", it) }
                    view.url?.let { put("Referer", it) }
                }
                onCaught(CaughtDownload(url, name, headers))
            } else {
                Toast.makeText(context, "Plexo can't download this kind of link yet", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
fun rememberBrowser(onCaught: (CaughtDownload) -> Unit): BrowserTabs {
    val context = LocalContext.current
    val caught by rememberUpdatedState(onCaught)
    val browser = remember { BrowserTabs(context) { caught(it) } }
    DisposableEffect(Unit) { onDispose { browser.destroyAll() } }
    return browser
}

@Composable
fun BrowserScreen(browser: BrowserTabs, active: Boolean) {
    LifecycleStartEffect(browser) {
        browser.setShowing(true)
        onStopOrDispose { browser.setShowing(false) }
    }
    if (browser.tabs.isEmpty()) {
        LaunchedEffect(browser) { browser.openHome() }
        return
    }
    val tab = browser.active
    val state = tab.state
    // Back goes back in the page, then closes the tab, then leaves the browser.
    BackHandler(enabled = active && (state.canGoBack || browser.tabs.size > 1)) {
        if (state.canGoBack) tab.webView.goBack() else browser.close(browser.current)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            browser.tabs.forEachIndexed { index, t ->
                FilterChip(
                    selected = index == browser.current,
                    onClick = { browser.select(index) },
                    label = { Text(t.state.label.take(16)) },
                    trailingIcon = { Text("×", Modifier.clickable { browser.close(index) }.padding(horizontal = 4.dp)) },
                )
            }
            IconButton(onClick = { browser.open(HOME) }) { Icon(Icons.Filled.Add, "New tab") }
        }

        var typed by remember(state.address, browser.current) { mutableStateOf(state.address) }
        var menu by remember { mutableStateOf(false) }
        val focus = LocalFocusManager.current
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = typed, onValueChange = { typed = it }, singleLine = true,
                placeholder = { Text("Search or type an address") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    focus.clearFocus()
                    tab.webView.loadUrl(addressFor(typed))
                }),
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { tab.webView.reload() }) { Icon(Icons.Filled.Refresh, "Reload") }
            Box {
                TextButton(onClick = { menu = true }) { Text("${browser.tabs.size}") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    browser.tabs.forEachIndexed { index, t ->
                        DropdownMenuItem(text = { Text(t.state.label.take(30)) }, onClick = { browser.select(index); menu = false })
                    }
                    DropdownMenuItem(text = { Text("New tab") }, onClick = { browser.open(HOME); menu = false })
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            IconButton(onClick = { tab.webView.goBack() }, enabled = state.canGoBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
            }
            IconButton(onClick = { tab.webView.goForward() }, enabled = state.canGoForward) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, "Forward")
            }
            IconButton(onClick = { tab.webView.loadUrl(HOME) }) { Icon(Icons.Filled.Home, "Home") }
            AdBlockButton(state.address, state.blocked) { tab.webView.reload() }
        }
        if (state.progress in 1..99) {
            LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
        }
        Text(
            "Tap a download link on a page and Plexo catches it.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        // One AndroidView per tab. Keyed by the tab itself: closing one gives its position to the next.
        androidx.compose.runtime.key(tab) {
            AndroidView(
                factory = {
                    (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                    tab.webView
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

/** An address as typed: a web address (adds https://) or else a search. */
fun addressFor(input: String): String {
    val text = input.trim()
    return when {
        text.startsWith("http://") || text.startsWith("https://") -> text
        text.contains(' ') || !text.contains('.') -> "https://duckduckgo.com/?q=" + java.net.URLEncoder.encode(text, "UTF-8")
        else -> "https://$text"
    }
}

/** Shows how many ads were stopped on this page, and lets the user turn blocking off for a site that doesn't work. */
@Composable
private fun AdBlockButton(address: String, blocked: Int, onChanged: () -> Unit) {
    val enabled by AdBlockSettings.enabled.collectAsStateWithLifecycle()
    val offSites by AdBlockSettings.offSites.collectAsStateWithLifecycle()
    val host = remember(address) { runCatching { android.net.Uri.parse(address).host }.getOrNull() }
    val siteOff = host != null && offSites.any { host == it || host.endsWith(".$it") }
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text(if (!enabled || siteOff) "Ads: off" else "Ads blocked: $blocked") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (!enabled) {
                DropdownMenuItem(text = { Text("Ad blocker is off in Settings") }, onClick = { open = false })
            } else if (host != null) {
                DropdownMenuItem(
                    text = { Text(if (siteOff) "Turn on for $host" else "Turn off for $host") },
                    onClick = {
                        AdBlockSettings.setSiteOff(host, !siteOff)
                        open = false
                        onChanged()
                    },
                )
            }
        }
    }
}
