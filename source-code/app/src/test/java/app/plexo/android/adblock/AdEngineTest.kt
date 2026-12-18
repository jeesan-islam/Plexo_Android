package app.plexo.android.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdEngineTest {
    private fun engine(vararg lines: String) = AdEngine().apply { lines.forEach(::addLine) }

    private fun AdEngine.blocked(url: String, type: Int = ResType.SCRIPT, page: String = "news.example", host: String? = null): Boolean {
        val h = host ?: url.substringAfter("://").substringBefore('/').substringBefore(':')
        return blocks(url, type, page, Domains.isThirdParty(h, page))
    }

    @Test fun hostRuleBlocksHostAndSubdomainsOnly() {
        val e = engine("||ads.example.com^")
        assertTrue(e.blocked("https://ads.example.com/x.js"))
        assertTrue(e.blocked("https://cdn.ads.example.com/x.js"))
        assertFalse(e.blocked("https://notads.example.com/x.js"))
        assertFalse(e.blocked("https://example.com/x.js"))
    }

    @Test fun hostsFileLinesBecomeHostRules() {
        val e = engine("127.0.0.1 tracker.test", "0.0.0.0 localhost", "# comment")
        assertTrue(e.blocked("https://tracker.test/a"))
        assertFalse(e.blocked("https://other.test/a"))
    }

    @Test fun pathPatternWithWildcardAndSeparator() {
        val e = engine("/banner/*/img^")
        assertTrue(e.blocked("https://site.test/banner/728/img?x=1", ResType.IMAGE))
        assertTrue(e.blocked("https://site.test/banner/a/b/img", ResType.IMAGE))
        assertFalse(e.blocked("https://site.test/banner/728/imgs", ResType.IMAGE))
    }

    @Test fun plainPatternNeedsWholeWord() {
        val e = engine("/ads/*")
        assertTrue(e.blocked("https://site.test/ads/x.png", ResType.IMAGE))
        assertFalse(e.blocked("https://site.test/loads/x.png", ResType.IMAGE))
    }

    @Test fun thirdPartyOption() {
        val e = engine("||metrics.test^\$third-party", "||own.test/track.js\$third-party")
        assertTrue(e.blocked("https://metrics.test/a", page = "news.example"))
        assertFalse(e.blocked("https://metrics.test/a", page = "metrics.test"))
        assertFalse(e.blocked("https://own.test/track.js", page = "www.own.test"))
        assertTrue(e.blocked("https://own.test/track.js", page = "news.example"))
    }

    @Test fun typeOptions() {
        val e = engine("||cdn.test/lib.js\$script", "||cdn.test/pic\$image")
        assertTrue(e.blocked("https://cdn.test/lib.js", ResType.SCRIPT))
        assertFalse(e.blocked("https://cdn.test/lib.js", ResType.IMAGE))
        assertTrue(e.blocked("https://cdn.test/pic.png", ResType.IMAGE))
    }

    @Test fun domainOption() {
        val e = engine("||cdn.test/x.js\$domain=a.example|~b.a.example")
        assertTrue(e.blocked("https://cdn.test/x.js", page = "a.example"))
        assertTrue(e.blocked("https://cdn.test/x.js", page = "www.a.example"))
        assertFalse(e.blocked("https://cdn.test/x.js", page = "b.a.example"))
        assertFalse(e.blocked("https://cdn.test/x.js", page = "other.example"))
    }

    @Test fun exceptionOverridesBlockUnlessImportant() {
        val e = engine("||ads.test^", "@@||ads.test/ok.js^", "||evil.test^\$important", "@@||evil.test^")
        assertTrue(e.blocked("https://ads.test/bad.js"))
        assertFalse(e.blocked("https://ads.test/ok.js"))
        assertTrue(e.blocked("https://evil.test/a.js"))
    }

    @Test fun anchorsAtStartAndEnd() {
        val e = engine("|https://x.test/a|", "|http://y.test")
        assertTrue(e.blocked("https://x.test/a"))
        assertFalse(e.blocked("https://x.test/a/b"))
        assertTrue(e.blocked("http://y.test/anything"))
        assertFalse(e.blocked("https://y.test/anything"))
    }

    @Test fun unsupportedFiltersAreSkipped() {
        val e = engine("/ads[0-9]+/", "||x.test^\$redirect=noop.js", "||y.test^\$csp=script-src 'none'", "! comment", "[Adblock Plus 2.0]")
        assertFalse(e.blocked("https://x.test/a"))
        assertFalse(e.blocked("https://y.test/a"))
        assertEquals(0, e.networkRules)
    }

    @Test fun siteOfHandlesCommonSuffixes() {
        assertEquals("example.com", Domains.siteOf("a.b.example.com"))
        assertEquals("example.co.uk", Domains.siteOf("news.example.co.uk"))
        assertTrue(Domains.isThirdParty("cdn.other.com", "example.com"))
        assertFalse(Domains.isThirdParty("cdn.example.com", "www.example.com"))
    }

    @Test fun guessTypeFromHeadersThenFileEnding() {
        assertEquals(ResType.SCRIPT, AdBlocker.guessType("/a", mapOf("Sec-Fetch-Dest" to "script")))
        assertEquals(ResType.SCRIPT, AdBlocker.guessType("/a/b.js", emptyMap()))
        assertEquals(ResType.IMAGE, AdBlocker.guessType("/a", mapOf("Accept" to "image/avif,image/webp,*/*")))
        assertEquals(ResType.XHR, AdBlocker.guessType("/api/data", emptyMap()))
    }

    // ---- hide-element filters ----

    @Test fun siteRulesApplyToThatSiteAndSubdomains() {
        val e = engine("example.com##.promo", "example.com,~shop.example.com##.banner")
        val css = e.cosmetic.cssForSite("www.example.com")
        assertTrue(css.contains(".promo{display:none!important}"))
        assertTrue(css.contains(".banner{display:none!important}"))
        assertFalse(e.cosmetic.cssForSite("shop.example.com").contains(".banner"))
        assertEquals("", e.cosmetic.cssForSite("other.test"))
    }

    @Test fun genericRulesWithClassOrIdAreSentOnlyWhenThePageHasThem() {
        val e = engine("##.ad-banner", "###top-ad", "##div.sponsored > a", "##a[href^=\"https://ads.\"]")
        assertEquals("", e.cosmetic.cssForKeys("x.test", listOf(".unrelated")))
        assertTrue(e.cosmetic.cssForKeys("x.test", listOf(".ad-banner")).contains(".ad-banner{"))
        assertTrue(e.cosmetic.cssForKeys("x.test", listOf("#top-ad")).contains("#top-ad{"))
        assertTrue(e.cosmetic.cssForKeys("x.test", listOf(".sponsored")).contains("div.sponsored > a{"))
        // No class or id to look for: sent to every page.
        assertTrue(e.cosmetic.cssForSite("x.test").contains("a[href^=\"https://ads.\"]"))
    }

    @Test fun cosmeticExceptionsRemoveRules() {
        val e = engine("##.ad-banner", "example.com#@#.ad-banner", "example.com##.promo", "example.com#@#.promo")
        assertEquals("", e.cosmetic.cssForKeys("example.com", listOf(".ad-banner")))
        assertTrue(e.cosmetic.cssForKeys("other.test", listOf(".ad-banner")).isNotEmpty())
        assertEquals("", e.cosmetic.cssForSite("example.com"))
    }

    @Test fun scriptAndProceduralFiltersAreIgnored() {
        val e = engine(
            "example.com##+js(abort-on-property-read, x)", "example.com##.a:has-text(Ad)", "example.com#?#.b:upward(2)",
            "example.com##.x{color:red}", "example.com#\$#body { padding: 0 }",
        )
        assertEquals("", e.cosmetic.cssForSite("example.com"))
        assertEquals(0, e.networkRules)
    }
}
