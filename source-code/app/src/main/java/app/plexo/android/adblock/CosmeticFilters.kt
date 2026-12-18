package app.plexo.android.adblock

/**
 * "Hide this element" filters (`##.ad-banner`). Three kinds, so a page isn't handed 40,000 rules:
 *  - hide rules for one site (`example.com##.promo`), sent when a page opens;
 *  - generic rules that name a class or id (`##.ad-banner`), sent only when the page really has that class or id;
 *  - generic rules with no class or id (`##a[href^="https://ads."]`), sent to every page.
 */
class CosmeticFilters {
    private class SiteRule(val selector: String, val except: Array<String>?)

    private val everywhere = ArrayList<String>()
    private val byKey = HashMap<String, ArrayList<String>>()
    private val bySite = HashMap<String, ArrayList<SiteRule>>()
    private val siteExceptions = HashMap<String, HashSet<String>>()
    private val everywhereExceptions = HashSet<String>()
    private var everywhereCss: String? = null
    var size = 0
        private set

    /** True if [line] was a cosmetic filter (used or not), so it is not read as a network filter. */
    fun addLine(line: String): Boolean {
        val hash = line.indexOf('#')
        if (hash < 0) return false
        val kind = when {
            line.startsWith("##", hash) -> "##"
            line.startsWith("#@#", hash) -> "#@#"
            line.startsWith("#?#", hash) || line.startsWith("#$#", hash) || line.startsWith("#%#", hash) ||
                line.startsWith("#@?#", hash) || line.startsWith("#@$#", hash) || line.startsWith("#@%#", hash) -> return true // procedural / script filters
            else -> return false
        }
        val domains = line.substring(0, hash)
        if (!DOMAIN_LIST.matches(domains)) return false
        val selector = line.substring(hash + kind.length).trim()
        if (selector.isEmpty() || selector.startsWith("+js") || selector.startsWith("^") || !safe(selector)) return true
        if (domains.contains('*')) return true // entity rules (`google.*##...`) need the public suffix list

        val include = ArrayList<String>()
        val exclude = ArrayList<String>()
        for (d in domains.lowercase().split(',')) {
            if (d.isEmpty()) continue
            if (d.startsWith("~")) exclude.add(d.substring(1)) else include.add(d)
        }
        if (kind == "#@#") {
            if (include.isEmpty()) everywhereExceptions.add(selector)
            else include.forEach { siteExceptions.getOrPut(it) { HashSet() }.add(selector) }
            return true
        }
        size++
        if (include.isNotEmpty()) {
            val rule = SiteRule(selector, if (exclude.isEmpty()) null else exclude.toTypedArray())
            include.forEach { bySite.getOrPut(it) { ArrayList(2) }.add(rule) }
        } else if (exclude.isEmpty()) {
            val key = KEY.find(selector)?.let { it.groupValues[1] + it.groupValues[2] }
            if (key != null) byKey.getOrPut(key) { ArrayList(2) }.add(selector) else everywhere.add(selector)
        } else {
            size-- // generic but not on some sites: rare, skipped
        }
        return true
    }

    /** CSS for a page on [host] when it opens. */
    fun cssForSite(host: String): String {
        val skip = exceptionsFor(host)
        val sb = StringBuilder()
        if (skip.isEmpty()) {
            sb.append(everywhereCss ?: buildCss(everywhere).also { everywhereCss = it })
        } else {
            sb.append(buildCss(everywhere.filter { it !in skip }))
        }
        var h = host
        while (true) {
            bySite[h]?.forEach { r ->
                if (r.selector !in skip && (r.except == null || r.except.none { Domains.hostIs(host, it) })) rule(sb, r.selector)
            }
            val dot = h.indexOf('.')
            if (dot < 0) break
            h = h.substring(dot + 1)
        }
        return sb.toString()
    }

    /** CSS for the classes and ids ([keys] like `.ad-banner`, `#top-ad`) a page on [host] turned out to use. */
    fun cssForKeys(host: String, keys: List<String>): String {
        val skip = exceptionsFor(host)
        val sb = StringBuilder()
        for (key in keys) byKey[key]?.forEach { if (it !in skip) rule(sb, it) }
        return sb.toString()
    }

    private fun exceptionsFor(host: String): Set<String> {
        if (siteExceptions.isEmpty() && everywhereExceptions.isEmpty()) return emptySet()
        val out = HashSet<String>(everywhereExceptions)
        var h = host
        while (true) {
            siteExceptions[h]?.let { out.addAll(it) }
            val dot = h.indexOf('.')
            if (dot < 0) break
            h = h.substring(dot + 1)
        }
        return out
    }

    private fun buildCss(selectors: List<String>): String = StringBuilder().also { sb -> selectors.forEach { rule(sb, it) } }.toString()

    // One rule per selector: a single selector the browser can't read would otherwise drop a whole group.
    private fun rule(sb: StringBuilder, selector: String) {
        sb.append(selector).append("{display:none!important}\n")
    }

    /** Rejects selectors this blocker can't do (needs script) or that could break out of a CSS rule. */
    private fun safe(selector: String): Boolean {
        if (selector.contains('{') || selector.contains('}') || selector.contains('\n') || selector.contains("/*")) return false
        return UNSUPPORTED.none { selector.contains(it) }
    }

    private companion object {
        val DOMAIN_LIST = Regex("^[A-Za-z0-9.,~*_-]*$")
        val KEY = Regex("^(?:\\*|[A-Za-z][A-Za-z0-9-]*)?([.#])([A-Za-z0-9_-]+)(?![A-Za-z0-9_\\\\-])")
        val UNSUPPORTED = listOf(
            ":has-text(", ":xpath(", ":matches-", ":upward(", ":remove(", ":style(", ":-abp-", ":contains(", ":min-text-length(",
            ":watch-attr(", ":others(", ":nth-ancestor(", ":not(:has-text", ":if(", ":if-not(", ":matches-path(", ":shadow(", ":spath(",
        )
    }
}
