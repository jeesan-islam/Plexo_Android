package app.plexo.android.adblock

/** What a web request is for. Filters can be limited to some of these (`$script`, `$image`, ...). */
object ResType {
    const val DOCUMENT = 1
    const val SUBDOC = 2
    const val SCRIPT = 4
    const val IMAGE = 8
    const val STYLE = 16
    const val XHR = 32
    const val MEDIA = 64
    const val FONT = 128
    const val PING = 256
    const val WEBSOCKET = 512
    const val OTHER = 1024
    const val OBJECT = 2048
    const val ALL = 4095

    /** A filter with no type option applies to everything except whole pages. */
    const val DEFAULT = ALL and DOCUMENT.inv()
}

/** One blocking (or "allow", for `@@` filters) rule from a filter list. */
class NetRule(
    /** The pattern cut at `*`. `^` inside means "a separator character, or the end of the address". */
    private val segments: Array<String>,
    private val hostAnchor: Boolean,
    private val startAnchor: Boolean,
    private val endAnchor: Boolean,
    private val typeMask: Int,
    /** 0 = any request, 1 = third-party only, 2 = first-party only. */
    private val party: Int,
    private val includeDomains: Array<String>?,
    private val excludeDomains: Array<String>?,
    val important: Boolean,
    /** A rule that is only a host name (`||example.com^`): found by a table lookup, no pattern to match. */
    val hostOnly: Boolean = false,
) {
    fun optionsOk(type: Int, thirdParty: Boolean, pageHost: String?): Boolean {
        if (typeMask and type == 0) return false
        if (party == 1 && !thirdParty) return false
        if (party == 2 && thirdParty) return false
        if (includeDomains != null) {
            if (pageHost == null || includeDomains.none { Domains.hostIs(pageHost, it) }) return false
        }
        if (excludeDomains != null && pageHost != null && excludeDomains.any { Domains.hostIs(pageHost, it) }) return false
        return true
    }

    /** [url] must be lower case. */
    fun matches(url: String, hostStart: Int, hostEnd: Int): Boolean {
        if (hostOnly || segments.isEmpty()) return true
        if (hostAnchor) {
            var p = hostStart
            while (p < hostEnd) {
                if (matchFrom(url, p)) return true
                val dot = url.indexOf('.', p)
                if (dot < 0 || dot >= hostEnd) break
                p = dot + 1
            }
            return false
        }
        if (startAnchor) return matchFrom(url, 0)
        for (p in 0..url.length) if (matchFrom(url, p)) return true
        return false
    }

    private fun matchFrom(url: String, p: Int): Boolean {
        val firstEnd = segmentEnd(segments[0], url, p)
        if (firstEnd < 0) return false
        if (segments.size == 1) return !endAnchor || firstEnd == url.length
        var pos = firstEnd
        for (i in 1 until segments.size) {
            val last = i == segments.size - 1
            var found = -1
            var at = pos
            while (at <= url.length) {
                val e = segmentEnd(segments[i], url, at)
                if (e >= 0 && (!(last && endAnchor) || e == url.length)) { found = e; break }
                at++
            }
            if (found < 0) return false
            pos = found
        }
        return true
    }

    /** Where [seg] ends if it matches [url] starting at [p], or -1. */
    private fun segmentEnd(seg: String, url: String, p: Int): Int {
        var u = p
        for (c in seg) {
            if (c == '^') {
                if (u >= url.length) continue // the end of the address counts as a separator
                if (!Domains.isSeparator(url[u])) return -1
                u++
            } else {
                if (u >= url.length || url[u] != c) return -1
                u++
            }
        }
        return u
    }
}

/** A parsed network filter plus where to file it so lookups stay fast. */
class ParsedNet(val exception: Boolean, val rule: NetRule, val hostKey: String?, val token: String?)

object NetworkFilterParser {
    private val HOSTS_LINE = Regex("^(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1)\\s+(\\S+)")
    private val OPTION_CHARS = Regex("^[A-Za-z0-9_~,=|.\\-:*/]*$")
    private val HOST_ONLY = Regex("^[a-z0-9.-]+\\.[a-z0-9-]+\\^$")

    private val TYPES = mapOf(
        "script" to ResType.SCRIPT, "image" to ResType.IMAGE, "stylesheet" to ResType.STYLE, "css" to ResType.STYLE,
        "xmlhttprequest" to ResType.XHR, "xhr" to ResType.XHR, "subdocument" to ResType.SUBDOC, "frame" to ResType.SUBDOC,
        "document" to ResType.DOCUMENT, "doc" to ResType.DOCUMENT, "media" to ResType.MEDIA, "font" to ResType.FONT,
        "ping" to ResType.PING, "websocket" to ResType.WEBSOCKET, "other" to ResType.OTHER, "object" to ResType.OBJECT,
        "all" to ResType.ALL,
    )

    /** Null for comments, cosmetic filters, and anything this blocker can't act on (regex filters, redirects, ...). */
    fun parse(raw: String): ParsedNet? {
        var s = raw.trim()
        if (s.isEmpty() || s[0] == '!' || s[0] == '[' || s[0] == '#') return null
        HOSTS_LINE.find(s)?.let { m ->
            val host = m.groupValues[1].lowercase()
            if (host == "localhost" || !host.contains('.')) return null
            return hostRule(host, exception = false)
        }
        val exception = s.startsWith("@@")
        if (exception) s = s.substring(2)

        var pattern = s
        var options = ""
        val dollar = s.lastIndexOf('$')
        if (dollar >= 0) {
            if (!OPTION_CHARS.matches(s.substring(dollar + 1))) return null // options with quotes or spaces (csp=..., replace=...) aren't supported
            pattern = s.substring(0, dollar)
            options = s.substring(dollar + 1)
        }
        if (pattern.length > 2 && pattern.startsWith("/") && pattern.endsWith("/")) return null // regex filters: not supported yet

        var include = 0
        var exclude = 0
        var party = 0
        var important = false
        var includeDomains: List<String>? = null
        var excludeDomains: List<String>? = null
        if (options.isNotEmpty()) {
            for (opt in options.split(',')) {
                if (opt.isEmpty()) continue
                val negated = opt.startsWith("~")
                val body = if (negated) opt.substring(1) else opt
                val name = body.substringBefore('=').lowercase()
                val value = body.substringAfter('=', "")
                when {
                    name == "third-party" || name == "3p" -> party = if (negated) 2 else 1
                    name == "first-party" || name == "1p" -> party = if (negated) 1 else 2
                    name == "important" -> important = true
                    name == "match-case" -> {}
                    name == "domain" -> {
                        val inc = ArrayList<String>()
                        val exc = ArrayList<String>()
                        for (d in value.lowercase().split('|')) {
                            if (d.isEmpty() || d.contains('/') || d.contains('*')) return null
                            if (d.startsWith("~")) exc.add(d.substring(1)) else inc.add(d)
                        }
                        if (inc.isNotEmpty()) includeDomains = inc
                        if (exc.isNotEmpty()) excludeDomains = exc
                    }
                    TYPES.containsKey(name) -> if (negated) exclude = exclude or TYPES.getValue(name) else include = include or TYPES.getValue(name)
                    else -> return null // csp, redirect, removeparam, popup, ... need more than a request filter
                }
            }
        }
        val mask = (if (include != 0) include else ResType.DEFAULT) and exclude.inv()
        if (mask == 0) return null

        pattern = pattern.lowercase()
        var hostAnchor = false
        var startAnchor = false
        var endAnchor = false
        if (pattern.startsWith("||")) { hostAnchor = true; pattern = pattern.substring(2) }
        else if (pattern.startsWith("|")) { startAnchor = true; pattern = pattern.substring(1) }
        if (pattern.endsWith("|")) { endAnchor = true; pattern = pattern.dropLast(1) }
        if (pattern.startsWith("*")) { hostAnchor = false; startAnchor = false }
        if (pattern.endsWith("*")) endAnchor = false
        if (pattern.isEmpty() && includeDomains == null) return null // would match every request

        val segments = pattern.split('*').filter { it.isNotEmpty() }.toTypedArray()
        val simpleHost = hostAnchor && !endAnchor && segments.size == 1 && HOST_ONLY.matches(segments[0]) &&
            mask == ResType.DEFAULT && party == 0 && includeDomains == null && excludeDomains == null && !important
        if (simpleHost) return hostRule(segments[0].dropLast(1), exception)

        val rule = NetRule(
            segments, hostAnchor, startAnchor, endAnchor, mask, party,
            includeDomains?.toTypedArray(), excludeDomains?.toTypedArray(), important,
        )
        return ParsedNet(exception, rule, null, if (segments.isEmpty()) null else pickToken(segments, hostAnchor || startAnchor, endAnchor))
    }

    private fun hostRule(host: String, exception: Boolean): ParsedNet =
        ParsedNet(exception, NetRule(emptyArray(), false, false, false, ResType.DEFAULT, 0, null, null, false, hostOnly = true), host, null)

    /**
     * The longest run of letters and digits that must also be a whole run in any address the rule matches
     * (so it isn't cut by a `*`, or the loose edge of the pattern). Lookups only try rules sharing a run with the address.
     */
    private fun pickToken(segments: Array<String>, anchoredStart: Boolean, endAnchor: Boolean): String? {
        var best: String? = null
        for ((si, seg) in segments.withIndex()) {
            var i = 0
            while (i < seg.length) {
                if (!seg[i].isAsciiAlnum()) { i++; continue }
                var j = i
                while (j < seg.length && seg[j].isAsciiAlnum()) j++
                val leftOk = i > 0 || (si == 0 && anchoredStart)
                val rightOk = j < seg.length || (si == segments.size - 1 && endAnchor)
                if (leftOk && rightOk && j - i >= 3 && (best == null || j - i > best.length)) best = seg.substring(i, j)
                i = j
            }
        }
        return best
    }
}

internal fun Char.isAsciiAlnum() = this in 'a'..'z' || this in '0'..'9' || this in 'A'..'Z'

/** All the rules of one kind (block, or allow), filed for fast lookup. */
class NetEngine {
    private val byToken = HashMap<String, ArrayList<NetRule>>()
    private val byHost = HashMap<String, ArrayList<NetRule>>()
    private val untokened = ArrayList<NetRule>()
    var size = 0
        private set

    fun add(p: ParsedNet) {
        size++
        when {
            p.hostKey != null -> byHost.getOrPut(p.hostKey) { ArrayList(1) }.add(p.rule)
            p.token != null -> byToken.getOrPut(p.token) { ArrayList(2) }.add(p.rule)
            else -> untokened.add(p.rule)
        }
    }

    /** The first rule that matches the request, or null. */
    fun find(url: String, type: Int, pageHost: String?, thirdParty: Boolean): NetRule? {
        val lower = url.lowercase()
        val hostStart = lower.indexOf("://").let { if (it < 0) 0 else it + 3 }
        var hostEnd = hostStart
        while (hostEnd < lower.length && lower[hostEnd] != '/' && lower[hostEnd] != ':' && lower[hostEnd] != '?' && lower[hostEnd] != '#') hostEnd++
        val host = lower.substring(hostStart, hostEnd)

        var h = host
        while (true) {
            byHost[h]?.let { rules -> for (r in rules) if (r.optionsOk(type, thirdParty, pageHost)) return r }
            val dot = h.indexOf('.')
            if (dot < 0) break
            h = h.substring(dot + 1)
        }
        var i = 0
        while (i < lower.length) {
            if (!lower[i].isAsciiAlnum()) { i++; continue }
            var j = i
            while (j < lower.length && lower[j].isAsciiAlnum()) j++
            if (j - i >= 3) {
                byToken[lower.substring(i, j)]?.let { rules ->
                    for (r in rules) if (r.optionsOk(type, thirdParty, pageHost) && r.matches(lower, hostStart, hostEnd)) return r
                }
            }
            i = j
        }
        for (r in untokened) if (r.optionsOk(type, thirdParty, pageHost) && r.matches(lower, hostStart, hostEnd)) return r
        return null
    }
}

object Domains {
    /** The characters a `^` in a filter may stand for: anything but letters, digits and `_ - . %`. */
    fun isSeparator(c: Char) = !(c.isAsciiAlnum() || c == '_' || c == '-' || c == '.' || c == '%')

    /** [host] is [domain] or a sub-domain of it. */
    fun hostIs(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    private val SECOND_LEVEL = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go")

    /** The part of a host a site owns (`news.example.co.uk` -> `example.co.uk`). A rough rule, not the full public suffix list. */
    fun siteOf(host: String): String {
        val parts = host.split('.')
        if (parts.size <= 2) return host
        val keep = if (parts.last().length == 2 && parts[parts.size - 2] in SECOND_LEVEL) 3 else 2
        return parts.takeLast(keep).joinToString(".")
    }

    fun isThirdParty(requestHost: String, pageHost: String?): Boolean =
        pageHost != null && siteOf(requestHost) != siteOf(pageHost)
}
