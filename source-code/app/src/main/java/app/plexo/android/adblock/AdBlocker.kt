package app.plexo.android.adblock

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A downloadable list of filters. The lists are fetched at run time, never bundled with the app. */
class FilterList(val id: String, val name: String, val url: String, val license: String)

/** Everything parsed from the lists: network rules to block or allow, and hide-element rules. */
class AdEngine {
    private val block = NetEngine()
    private val allow = NetEngine()
    val cosmetic = CosmeticFilters()
    val networkRules get() = block.size + allow.size
    val hideRules get() = cosmetic.size

    fun addLine(raw: String) {
        val line = raw.trim()
        if (line.isEmpty()) return
        if (cosmetic.addLine(line)) return
        val parsed = NetworkFilterParser.parse(line) ?: return
        (if (parsed.exception) allow else block).add(parsed)
    }

    fun addLines(lines: Sequence<String>) = lines.forEach(::addLine)

    fun blocks(url: String, type: Int, pageHost: String?, thirdParty: Boolean): Boolean {
        val hit = block.find(url, type, pageHost, thirdParty) ?: return false
        if (hit.important) return true
        return allow.find(url, type, pageHost, thirdParty) == null
    }
}

/** What the blocker needs to know about one browser tab. */
class PageContext(private val onCount: (Int) -> Unit) {
    @Volatile var host: String? = null
    private val blocked = AtomicInteger()

    fun reset() { blocked.set(0); onCount(0) }
    fun countOne() = onCount(blocked.incrementAndGet())
}

object AdBlockSettings {
    private lateinit var prefs: SharedPreferences
    private val _enabled = MutableStateFlow(true)
    /** The blocker is on unless the user turns it off. */
    val enabled: StateFlow<Boolean> = _enabled
    private val _offSites = MutableStateFlow<Set<String>>(emptySet())
    /** Sites where the user turned blocking off because the page didn't work. */
    val offSites: StateFlow<Set<String>> = _offSites

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences("adblock_settings", Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean("enabled", true)
        _offSites.value = prefs.getStringSet("off_sites", emptySet())?.toSet() ?: emptySet()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean("enabled", on).apply()
    }

    fun isOffFor(host: String?): Boolean = host != null && _offSites.value.any { Domains.hostIs(host, it) }

    fun setSiteOff(host: String, off: Boolean) {
        val site = Domains.siteOf(host)
        _offSites.value = if (off) _offSites.value + site else _offSites.value.filterNot { Domains.hostIs(host, it) }.toSet()
        prefs.edit().putStringSet("off_sites", _offSites.value).apply()
    }
}

object AdBlocker {
    /** The lists uBlock Origin turns on by default, from the same places it gets them. */
    val LISTS = listOf(
        FilterList("easylist", "EasyList", "https://ublockorigin.github.io/uAssets/thirdparties/easylist.txt", "GPLv3 / CC BY-SA 3.0"),
        FilterList("easyprivacy", "EasyPrivacy", "https://ublockorigin.github.io/uAssets/thirdparties/easyprivacy.txt", "GPLv3 / CC BY-SA 3.0"),
        FilterList("ublock-filters", "uBlock filters", "https://ublockorigin.github.io/uAssets/filters/filters.txt", "GPLv3"),
        FilterList("ublock-badware", "uBlock filters - Badware risks", "https://ublockorigin.github.io/uAssets/filters/badware.txt", "GPLv3"),
        FilterList("ublock-privacy", "uBlock filters - Privacy", "https://ublockorigin.github.io/uAssets/filters/privacy.txt", "GPLv3"),
        FilterList("ublock-unbreak", "uBlock filters - Unbreak", "https://ublockorigin.github.io/uAssets/filters/unbreak.txt", "GPLv3"),
        FilterList("ublock-quick-fixes", "uBlock filters - Quick fixes", "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt", "GPLv3"),
        FilterList("urlhaus", "Online Malicious URL Blocklist", "https://malware-filter.gitlab.io/urlhaus-filter/urlhaus-filter-agh-online.txt", "CC0"),
        FilterList("peterlowe", "Peter Lowe's Ad and tracking server list", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=1&mimetype=plaintext", "free to use"),
    )

    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy { OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build() }
    @Volatile private var engine: AdEngine? = null
    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private val _status = MutableStateFlow("Loading filter lists…")
    /** One line for Settings: what is loaded, or what went wrong. */
    val status: StateFlow<String> = _status

    private val EMPTY = ByteArray(0)

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        AdBlockSettings.init(appContext)
        prefs = appContext.getSharedPreferences("adblock_lists", Context.MODE_PRIVATE)
        scope.launch {
            rebuild()
            val stale = System.currentTimeMillis() - prefs.getLong("updated", 0) > MAX_AGE_MS
            // Without any list the blocker does nothing, so the first download goes ahead on mobile data too.
            if (stale && (engine == null || !isMetered())) update()
        }
    }

    /** Downloads every list again (for the "Update now" button). */
    fun updateNow() {
        scope.launch { update() }
    }

    private fun isMetered(): Boolean =
        (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered

    private fun dir() = File(appContext.filesDir, "adblock").also { it.mkdirs() }

    private fun update() {
        _status.value = "Updating filter lists…"
        var failed = 0
        for (list in LISTS) {
            try {
                http.newCall(Request.Builder().url(list.url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val tmp = File(dir(), "${list.id}.tmp")
                    resp.body!!.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    if (!tmp.renameTo(File(dir(), "${list.id}.txt"))) {
                        tmp.copyTo(File(dir(), "${list.id}.txt"), overwrite = true)
                        tmp.delete()
                    }
                }
            } catch (e: Exception) {
                failed++ // the older copy of the list, if any, stays in use
            }
        }
        if (failed < LISTS.size) prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
        rebuild(failed)
    }

    private fun rebuild(failed: Int = 0) {
        val fresh = AdEngine()
        var loaded = 0
        for (list in LISTS) {
            val file = File(dir(), "${list.id}.txt")
            if (!file.exists()) continue
            try {
                file.bufferedReader().useLines { fresh.addLines(it) }
                loaded++
            } catch (e: Exception) {
                file.delete() // unreadable: fetched again next time
            }
        }
        engine = if (loaded > 0) fresh else null
        _status.value = when {
            loaded == 0 -> "No filter lists yet. They download when the phone is online."
            failed > 0 -> "$loaded of ${LISTS.size} lists loaded, $failed could not be updated. ${fresh.networkRules} blocking rules."
            else -> "$loaded lists loaded. ${fresh.networkRules} blocking rules, ${fresh.hideRules} hide rules."
        }
    }

    /** Returns an empty answer for a request that should not go out, or null to let it through. */
    fun intercept(request: WebResourceRequest, page: PageContext): WebResourceResponse? {
        if (request.isForMainFrame) {
            // Whole pages are not blocked (yet); this only notes which site the next requests belong to.
            page.host = request.url.host?.lowercase()
            page.reset()
            return null
        }
        if (!AdBlockSettings.enabled.value) return null
        val scheme = request.url.scheme
        if (scheme != "http" && scheme != "https") return null
        val engine = engine ?: return null
        val pageHost = page.host
        if (AdBlockSettings.isOffFor(pageHost)) return null
        val host = request.url.host?.lowercase() ?: return null
        val url = request.url.toString()
        if (!engine.blocks(url, typeOf(request), pageHost, Domains.isThirdParty(host, pageHost))) return null
        page.countOne()
        return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(EMPTY))
    }

    /** WebView doesn't say what a request is for, so this reads it from the headers, then the file ending. */
    internal fun typeOf(request: WebResourceRequest): Int = guessType(request.url.path.orEmpty(), request.requestHeaders)

    internal fun guessType(path: String, headers: Map<String, String>): Int {
        fun header(name: String) = headers[name] ?: headers[name.lowercase()]
        when (header("Sec-Fetch-Dest")) {
            "script" -> return ResType.SCRIPT
            "image" -> return ResType.IMAGE
            "style" -> return ResType.STYLE
            "iframe", "frame" -> return ResType.SUBDOC
            "font" -> return ResType.FONT
            "audio", "video", "track" -> return ResType.MEDIA
            "object", "embed" -> return ResType.OBJECT
            "empty" -> return ResType.XHR
            "document" -> return ResType.SUBDOC
        }
        when (path.substringAfterLast('.', "").lowercase()) {
            "js", "mjs" -> return ResType.SCRIPT
            "css" -> return ResType.STYLE
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> return ResType.IMAGE
            "woff", "woff2", "ttf", "otf" -> return ResType.FONT
            "mp4", "webm", "mp3", "m4a", "ogg", "m3u8" -> return ResType.MEDIA
            "html", "htm" -> return ResType.SUBDOC
        }
        val accept = header("Accept").orEmpty()
        return when {
            accept.contains("text/css") -> ResType.STYLE
            accept.startsWith("image/") -> ResType.IMAGE
            accept.contains("text/html") -> ResType.SUBDOC
            else -> ResType.XHR
        }
    }

    // ---- hiding elements ----

    /**
     * Runs when a page starts, before the page's own scripts. Asks the app which elements to hide, then keeps
     * asking for the classes and ids that appear later, so the page isn't handed every rule at once.
     * Talks to the app through `plexoAB`, which only this app's WebView adds.
     */
    const val PAGE_SCRIPT = """
(function () {
  if (window.top !== window || window.__plexoAB || !window.plexoAB) return;
  window.__plexoAB = true;
  var style = null;
  function apply(css) {
    if (!css) return;
    if (!style) {
      style = document.createElement('style');
      (document.head || document.documentElement).appendChild(style);
    }
    style.appendChild(document.createTextNode(css));
  }
  window.plexoAB.onmessage = function (e) { apply(e.data); };
  window.plexoAB.postMessage(JSON.stringify({ t: 'hello' }));
  var seen = {}, queue = [], timer = null;
  function scan(root) {
    var ids = [], cls = [];
    function look(el) {
      if (el.id && !seen['#' + el.id]) { seen['#' + el.id] = 1; ids.push(el.id); }
      var c = el.classList;
      if (c) for (var i = 0; i < c.length; i++) if (!seen['.' + c[i]]) { seen['.' + c[i]] = 1; cls.push(c[i]); }
    }
    if (root.nodeType !== 1) return [ids, cls];
    look(root);
    var all = root.querySelectorAll('[id],[class]');
    for (var i = 0; i < all.length; i++) look(all[i]);
    return [ids, cls];
  }
  function flush() {
    timer = null;
    var ids = [], cls = [];
    var nodes = queue; queue = [];
    for (var i = 0; i < nodes.length; i++) { var r = scan(nodes[i]); ids = ids.concat(r[0]); cls = cls.concat(r[1]); }
    if (ids.length || cls.length) window.plexoAB.postMessage(JSON.stringify({ t: 's', i: ids, c: cls }));
  }
  function later(node) { queue.push(node); if (!timer) timer = setTimeout(flush, 300); }
  document.addEventListener('DOMContentLoaded', function () { later(document.documentElement); });
  new MutationObserver(function (list) {
    for (var i = 0; i < list.length; i++) {
      var m = list[i];
      if (m.type === 'attributes') later(m.target);
      else for (var j = 0; j < m.addedNodes.length; j++) later(m.addedNodes[j]);
    }
  }).observe(document, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'id'] });
})();
"""

    /** Answers a message from [PAGE_SCRIPT] on a page from [host]: CSS to add, or null for nothing. */
    fun onPageMessage(message: String?, host: String?): String? {
        if (message == null || host == null) return null
        if (!AdBlockSettings.enabled.value || AdBlockSettings.isOffFor(host)) return null
        val engine = engine ?: return null
        return try {
            val json = JSONObject(message)
            when (json.optString("t")) {
                "hello" -> engine.cosmetic.cssForSite(host.lowercase())
                "s" -> {
                    val keys = ArrayList<String>()
                    json.optJSONArray("i")?.let { a -> for (i in 0 until minOf(a.length(), 5000)) keys.add("#" + a.optString(i)) }
                    json.optJSONArray("c")?.let { a -> for (i in 0 until minOf(a.length(), 5000)) keys.add("." + a.optString(i)) }
                    engine.cosmetic.cssForKeys(host.lowercase(), keys)
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }
}
