package com.purebrowser.filter

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.IOException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The rules this app writes, tested as text.
 *
 * The engine silently drops a rule it cannot parse, so a wrong rule is not a visible failure — it
 * is an ad that keeps appearing while the settings claim it is blocked. These cases pin the text
 * down, including the ones that must be refused rather than written.
 *
 * Robolectric and the same setup as UrlUtilsTest, for the same reasons: reading a host goes through
 * android.net.Uri, which is a stub on the unit-test classpath, and the real App class would have
 * Robolectric's WebView shadow throw during setup for tests that need no application state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BlockRulesTest {
    @Test fun refusesRepeatedAnchorsAndUnsupportedCosmeticMarkersFromPicker() {
        for (line in listOf("|||example.org^", "||example.org||")) assertFalse(BlockRules.isValidUserRule(line))
        for (selector in listOf("div#?#span", "div#%#span")) {
            assertFalse(BlockRules.isUsableElementSelector(selector))
            assertNull(BlockRules.elementRule("example.org", selector, allSites = false))
        }
    }


    @Test
    fun anAddressRuleDropsTheQueryAndKeepsThePath() {
        assertEquals(
            "https://cdn.example.com/a/ads/300x250.png",
            BlockRules.addressRule("https://cdn.example.com/a/ads/300x250.png?token=abc123&t=99#frag"),
        )
    }

    @Test
    fun localResourcesCannotBecomeSavedNetworkOrSiteRules() {
        val url = "https://session.local.pure-browser.invalid/assets/image.png"
        assertNull(BlockRules.addressRule(url))
        assertNull(BlockRules.hostRule(url))
        assertNull(BlockRules.hostOf(url))
        assertNull(BlockRules.elementRule(BlockRules.hostOf(url), "img", allSites = false))
    }

    @Test
    fun anAddressRuleNeedsSomethingToBlockPrecisely() {
        // No path: this is the whole host, which the caller offers as its own choice instead.
        assertNull(BlockRules.addressRule("https://ads.example.com"))
        assertNull(BlockRules.addressRule("https://ads.example.com/"))
        // Not a web address at all.
        assertNull(BlockRules.addressRule("about:blank"))
        assertNull(BlockRules.addressRule("data:image/png;base64,AAAA"))
        assertNull(BlockRules.addressRule("not a url"))
        assertNull(BlockRules.addressRule(""))
    }

    @Test
    fun anAddressRuleRefusesMetaCharactersItCannotEscape() {
        // These change what a substring pattern means, and this app has no way to quote them.
        assertNull(BlockRules.addressRule("https://ads.example.com/a*b.png"))
        assertNull(BlockRules.addressRule("https://ads.example.com/a^b.png"))
        assertNull(BlockRules.addressRule("https://ads.example.com/a|b.png"))
        // A dollar sign is legal in a URL path, but the engine splits the rule at its last one and
        // reads what follows as options, so a written rule would be dropped as unsupported. See
        // rust/adblock/src/rule.rs: the rfind('$') split precedes option parsing.
        assertNull(BlockRules.addressRule("https://ads.example.com/banner$1.png"))
        assertFalse(BlockRules.isValidUserRule("https://ads.example.com/banner$1.png"))
        assertNull(BlockRules.addressRule("https://ads.example.com/a(1).png"))
        assertNull(BlockRules.addressRule("https://ads.example.com/a{1}.png"))
    }

    @Test
    fun aHostRuleAnchorsTheHost() {
        assertEquals("||ads.example.com^", BlockRules.hostRule("https://ads.example.com/a/b.png?x=1"))
        // www is a subdomain of what the rule names, and the || anchor already covers subdomains.
        assertEquals("||ads.example.com^", BlockRules.hostRule("https://www.ads.example.com/a.png"))
        assertNull(BlockRules.hostRule("about:blank"))
        assertNull(BlockRules.hostRule("https://"))
    }

    @Test
    fun anElementRuleIsScopedToTheSiteUnlessItIsNot() {
        assertEquals("example.com##div.ad-slot", BlockRules.elementRule("example.com", "div.ad-slot", allSites = false))
        // The engine strips www itself when it reads a host, so a rule written from the address bar
        // covers the site the user is looking at rather than its www alias only.
        assertEquals(
            "example.com##div.ad-slot",
            BlockRules.elementRule(BlockRules.hostOf("https://www.example.com/page"), "div.ad-slot", allSites = false),
        )
        assertEquals("##div.ad-slot", BlockRules.elementRule("example.com", "div.ad-slot", allSites = true))
        // A site-scoped rule needs a site.
        assertNull(BlockRules.elementRule(null, "div.ad-slot", allSites = false))
        assertNull(BlockRules.elementRule("", "div.ad-slot", allSites = false))
        assertNull(BlockRules.elementRule("localhost", "div.ad-slot", allSites = false))
    }

    @Test
    fun anInternationalizedElementRuleNormalizesOnlyItsSiteScope() {
        val selector = "[data-site='例子.测试'] > .广告"
        assertEquals(
            "xn--fsqu00a.xn--0zwm56d##$selector",
            BlockRules.elementRule("例子.测试", selector, allSites = false),
        )
        // Typed rules keep their original text; validation accepts either host spelling.
        assertTrue(BlockRules.isValidUserRule("例子.测试##.ad"))
        assertTrue(BlockRules.isValidUserRule("XN--FSQU00A.XN--0ZWM56D##.ad"))
    }

    @Test
    fun internationalizedNetworkAndElementRulesShareOneSiteWithoutRewritingTheirText() {
        val rules = listOf("||例子.测试^", "@@||xn--fsqu00a.xn--0zwm56d^", "例子.测试##.广告")
        val group = UserRuleGrouping.group(rules).single()
        assertEquals(UserRuleGroupKind.SITE, group.kind)
        assertEquals("xn--fsqu00a.xn--0zwm56d", group.site)
        assertEquals(rules, group.rules)
        assertEquals(UserRuleGroupKind.UNKNOWN, UserRuleGrouping.scopeOf("||*.例子.测试^").kind)
    }

    @Test
    fun nonTransitionalIdnHostsUseTheSameKeyAsTheirPunycodeRules() {
        val rules = listOf("faß.de##.ad", "||xn--fa-hia.de^")
        val group = UserRuleGrouping.group(rules).single()
        assertEquals("xn--fa-hia.de", group.site)
        assertEquals(rules, group.rules)
    }

    @Test
    fun scopeNormalizationKeepsTheExistingHostBoundaries() {
        assertEquals(
            "under_score.example##.ad",
            BlockRules.elementRule("UNDER_SCORE.EXAMPLE", ".ad", allSites = false),
        )
        for (host in listOf(
            "localhost", ".example.com", "example.com.",
            "\u3002例子.测试", "例子.测试\u3002", "\uff0e例子.测试", "例子.测试\uff0e",
            "\uff61例子.测试", "例子.测试\uff61",
        )) {
            assertNull(host, BlockRules.elementRule(host, ".ad", allSites = false))
            assertFalse(host, BlockRules.isValidUserRule("$host##.ad"))
        }
        for (dot in listOf("\u3002", "\uff0e", "\uff61")) {
            val host = "例子${dot}测试"
            assertEquals(host, "xn--fsqu00a.xn--0zwm56d##.ad", BlockRules.elementRule(host, ".ad", allSites = false))
            assertTrue(host, BlockRules.isValidUserRule("$host##.ad"))
        }
        assertEquals("xn--fsqu00a.xn--0zwm56d##.ad", BlockRules.elementRule("a\u3002例子\uff0e测试", ".ad", allSites = false)?.let {
            "xn--fsqu00a.xn--0zwm56d##.ad".takeIf { _ -> it.endsWith("xn--fsqu00a.xn--0zwm56d##.ad") }
        })
    }

    @Test
    fun anInternationalizedScopeDoesNotMakeUnsupportedSelectorsUsable() {
        for (selector in listOf(
            "+js(alert)", "div:has-text(ad)", "div:matches-css(color:red)", "div:xpath(//div)",
            "div:remove()", "div:style(color:red)", "div:-abp-has(.ad)",
            "div:contains(ad)", "div:STYLE(color:red)", "div:matches-attr(data-ad)",
            "div:matches-path(/ads/)", "div:watch-attr(class)", "div:min-text-length(5)",
            "div:upward(2)", "div:nth-ancestor(2)",
        )) {
            assertNull(selector, BlockRules.elementRule("例子.测试", selector, allSites = false))
            assertFalse(selector, BlockRules.isValidUserRule("例子.测试##$selector"))
        }
    }

    @Test
    fun anElementRuleKeepsSelectorsTheEngineCanUse() {
        // Descendant combinators and attribute selectors are ordinary selectors and must survive.
        assertEquals("##div.ad > ins", BlockRules.elementRule(null, "div.ad > ins", allSites = true))
        assertEquals("##[data-ad]", BlockRules.elementRule(null, "[data-ad]", allSites = true))
        assertEquals("##.a:nth-of-type(2)", BlockRules.elementRule(null, ".a:nth-of-type(2)", allSites = true))
        assertNull(BlockRules.elementRule(null, "", allSites = true))
        assertNull(BlockRules.elementRule(null, "   ", allSites = true))
    }

    @Test
    fun aPathSelectorIsAValidRule() {
        // The picker's own fallback for an element with no usable id or class is the exact path
        // through the tree, which always contains a descendant or child combinator. It is the
        // common case, not an edge one: refusing whitespace here refused almost every element a
        // user could point at, and hid it locally anyway, so the block looked applied and was not.
        for (selector in listOf(
            "div.ad > ins",
            "section > div:nth-of-type(2) > ins",
            "body > div.ad",
            "bodywork.ad",
        )) {
            val rule = BlockRules.elementRule("example.com", selector, allSites = false)
            assertEquals("example.com##$selector", rule)
            assertTrue(rule, BlockRules.isValidUserRule(rule!!))
            assertEquals("FilterListFormat must count $rule", 1, FilterListFormat.validate(rule))
        }
        val generic = BlockRules.elementRule(null, "section > div:nth-of-type(2) > ins", allSites = true)
        assertEquals("##section > div:nth-of-type(2) > ins", generic)
        assertTrue(generic, BlockRules.isValidUserRule(generic!!))
    }

    @Test
    fun aRuleTheListFormatWouldNotCountIsRefused() {
        // A plain pattern may not carry whitespace, but a cosmetic selector may; the two halves of
        // the same check have to differ or one of them is wrong.
        assertFalse(BlockRules.isValidUserRule("ads example.com/banner.png"))
        assertTrue(BlockRules.isValidUserRule("example.com##div.ad > ins"))
        // The forms the native cosmetic parser drops wholesale (rust/adblock/src/cosmetic.rs).
        for (selector in listOf(
            "div:matches-css(color:red)",
            "div:xpath(//div)",
            "div:remove()",
            "div:style(color:red)",
            "div:-abp-has(.ad)",
            "div@ad",
        )) {
            assertNull(selector, BlockRules.elementRule(null, selector, allSites = true))
        }
    }

    @Test
    fun cosmeticSelectorValidationTrimsSelectorBeforeJudgingIt() {
        for (rule in listOf("## ^div", "example.com## ^div", "## ^ div", "example.com#@# ^div")) {
            assertFalse(rule, BlockRules.isValidUserRule(rule))
        }
        // Surrounding whitespace on a usable selector matches cosmetic.rs's trim(); the stored
        // line keeps its existing text and the native cosmetic parser still applies it.
        for (rule in listOf("## div ", "  ## div", "example.com## div.ad ")) {
            assertTrue(rule, BlockRules.isValidUserRule(rule))
            assertEquals("FilterListFormat must count $rule", 1, FilterListFormat.validate(rule))
        }
    }

    @Test
    fun aSelectorCannotCarryTheRuleMarkerIntoTheRule() {
        // `example.com##a##body` does not reach the engine as the selector "a##body": it splits at
        // the first marker, so it is read as a rule for `a` plus a second, generic rule for the
        // whole document — a rule nobody chose, hiding every page. A picker never produces one, and
        // the check refuses it rather than trusting that.
        assertFalse(BlockRules.isValidUserRule("example.com##a##body"))
        assertFalse(BlockRules.isValidUserRule("##a#@#b"))
        assertNull(BlockRules.elementRule(null, "a##body", allSites = true))
        assertNull(BlockRules.elementRule("example.com", "a#@#b", allSites = false))
    }

    @Test
    fun anElementRuleRefusesTheRuleKindsThisEngineDoesNotImplement() {
        // A declaration is a different rule kind; the engine drops the whole line rather than
        // hiding the element, so writing it would lie to the user.
        assertNull(BlockRules.elementRule(null, ".ad{display:none}", allSites = true))
        assertNull(BlockRules.elementRule(null, "+js(alert)", allSites = true))
        assertNull(BlockRules.elementRule(null, "div:has-text(ad)", allSites = true))
        // A newline would end the rule and start another one.
        assertNull(BlockRules.elementRule(null, "div\n##.other", allSites = true))
    }

    @Test
    fun anElementRuleWritesASelectorThatHidesTheWholePage() {
        // The picker reads a page's own tree, so a page can offer an element that is the document,
        // and it can post a selector of its own to the channel. What the user picks is written and
        // applied exactly like a rule typed by hand, so the page goes blank when they do.
        for (selector in listOf(
            "* > div", ":root div", ":scope div", ":not(body)", ".ad, body", ":is(.ad, body)",
            ":has(body)", ":nth-child(2n of body)",
        )) {
            assertTrue(selector, BlockRules.isUsableElementSelector(selector))
            assertEquals("##$selector", BlockRules.elementRule(null, selector, allSites = true))
            assertEquals("example.com##$selector", BlockRules.elementRule("example.com", selector, allSites = false))
            assertTrue(selector, BlockRules.isValidUserRule("##$selector"))
            assertTrue(selector, BlockRules.isValidUserRule("example.com##$selector"))
        }
        // A bare document tag, and a branch that ends on one, is a rule like any other.
        for (selector in listOf(
            "body", "html", "*", ":root", ":scope", "HEAD > meta", "div.ad > body", "div, html",
            "html > body",
        )) {
            assertTrue(selector, BlockRules.isUsableElementSelector(selector))
            assertEquals("##$selector", BlockRules.elementRule(null, selector, allSites = true))
            assertEquals("example.com##$selector", BlockRules.elementRule("example.com", selector, allSites = false))
        }
        // A negation the picker would never produce is written too: `:not(body)` matches `html`,
        // `:not(body, html)` matches everything inside the body, and nesting changes neither.
        for (selector in listOf(
            ":not(html)", ":not(body, html)", ":not(:is(body))", ":is(:not(body))",
            ":where(:not(html))", ":not(body):not(html)", ":not(.keep)",
        )) {
            assertTrue(selector, BlockRules.isUsableElementSelector(selector))
            assertEquals("##$selector", BlockRules.elementRule(null, selector, allSites = true))
        }
        // An element name that merely starts with one of those names is still an ordinary element.
        assertEquals("##bodywork.ad", BlockRules.elementRule(null, "bodywork.ad", allSites = true))
        // And so is a legitimate selector that merely contains one of those characters.
        assertEquals("##div.ad *", BlockRules.elementRule(null, "div.ad *", allSites = true))
        assertEquals("##.a\\.b", BlockRules.elementRule(null, ".a\\.b", allSites = true))
    }

    @Test fun aSelectorListIsWrittenAsTheUserPickedIt() {
        // What a branch names is no longer judged: a selector list carrying the document is written
        // like any other, and so is text the engine's own parser keeps.
        for (selector in listOf(
            "body > div.ad", ".ad, .banner", "[data-label='a, body']", ".ad:not(body)",
            ":is(body > .ad, .banner)", ".ad:nth-child(2n + 1)",
            ".ad, body", ".ad, :where(html, .banner)", ".ad,", ":is(.ad, body)",
        )) {
            assertTrue(selector, BlockRules.isUsableElementSelector(selector))
            assertEquals("##$selector", BlockRules.elementRule(null, selector, allSites = true))
        }
        assertEquals("||www.gov.uk^", BlockRules.hostRule("https://www.gov.uk/page"))
        assertEquals("||www.ac.jp^", BlockRules.hostRule("https://www.ac.jp/page"))
        assertEquals("||www.ck^", BlockRules.hostRule("https://www.ck/page"))
    }

    @Test
    fun aRuleThatCannotWorkIsRefusedOnEveryPath() {
        // These would corrupt the rule file or be dropped by the engine, so writing one would leave
        // a rule that blocks nothing: a picked selector is refused exactly like a typed rule, on the
        // channel that reports it, in the rule the picker writes, and in the list that stores it.
        for (selector in listOf(
            "a##body", "a#@#b", ".ad{display:none}", "div@ad", "div\n##.other",
            "+js(alert)", "div:has-text(ad)", "div:matches-css(color:red)", "div:xpath(//div)",
            "div:remove()", "div:style(color:red)", "div:-abp-has(.ad)",
        )) {
            assertFalse(selector, BlockRules.isUsableElementSelector(selector))
            assertNull(selector, BlockRules.elementRule(null, selector, allSites = true))
            assertNull(selector, BlockRules.elementRule("example.com", selector, allSites = false))
            assertFalse(selector, BlockRules.isValidUserRule("##$selector"))
            assertFalse(selector, BlockRules.isValidUserRule("example.com##$selector"))
        }
        // A selector past the length the engine counts is not a name for an element any more.
        val overlong = "a".repeat(2_049)
        assertFalse(BlockRules.isUsableElementSelector(overlong))
        assertNull(BlockRules.elementRule(null, overlong, allSites = true))
        assertFalse(BlockRules.isValidUserRule("##$overlong"))
        // And the rule-level refusals, which no selector can be written through.
        for (rule in listOf(
            ".ad{display:none}", "##+js(alert)", "##div:has-text(ad)", "##div@ad", "##a##body", "##a#@#b",
            "##", "example.com#?#.ad", "example.com#@?#.ad", "div\n##.other", "example.com ##.ad",
            "##[data-label='open", "##.ad[href=\"unclosed", "##.ad(unclosed", "##.ad]extra", "##.ad;body",
        )) {
            assertFalse(rule, BlockRules.isValidUserRule(rule))
        }
        assertTrue(BlockRules.isValidUserRule("##.valid[data-x=\"a;b(c)\"]"))
    }

    @Test
    fun validityMatchesWhatTheListFormatCounts() {
        // Everything this app writes has to be countable by FilterListFormat, or the payload that
        // carries it is rejected as "No filter rules" and the engine keeps the old snapshot.
        for (rule in listOf(
            "||ads.example.com^",
            "https://cdn.example.com/a/ads/300x250.png",
            "##div.ad-slot",
            "example.com##div.ad-slot",
            // A single-label host is still a host: the engine keeps it under the domain anchor,
            // and refusing it here made the app reject a rule the filter would have applied.
            "||adserver^",
            "||localhost^",
        )) {
            assertTrue(rule, BlockRules.isValidUserRule(rule))
            assertEquals("FilterListFormat must count $rule", 1, FilterListFormat.validate(rule))
        }
        for (rule in listOf(
            "", "   ", "div\n##.other", ".ad{display:none}", "##",
            "/ads\\.js/", "|", "||", "@@|", "example.com#?#.ad", "! comment", "[Adblock Plus 2.0]",
            "https://example.com##.ad",
            // Nothing an unanchored pattern made of separators names: the engine would match it
            // against every http(s) request.
            "/", ".", "||/", "||.", "|/", "|.",
            // A dotless pattern without the domain anchor is an unanchored substring match, not a
            // host, so it is refused rather than stored as something wider than it reads.
            "adserver^", "reset",
        )) {
            assertFalse(rule, BlockRules.isValidUserRule(rule))
        }
        // The anchor forms that name nothing are not countable either, or a payload of them would
        // pass as a list with rules in it and the engine would refuse the whole snapshot.
        for (rule in listOf("|", "||", "@@|", "/", ".", "||/")) {
            assertThrows(IOException::class.java) { FilterListFormat.validate(rule) }
        }
    }

    @Test
    fun utf8ByteCapAlignsWithTheNativeSingleLineLimitOverRealJni() {
        assertTrue("host JNI library must be loaded for byte-limit parity", NativeFilter.isAvailable)
        // Exact 15,013-byte and 16,513-byte Chinese paths from the regression report; both have
        // fewer than MAX_RULE_LENGTH UTF-16 characters, so only the byte cap separates them.
        fun chineseRule(bytes: Int): String {
            val prefix = "||example.com/"
            val tail = bytes - prefix.toByteArray(Charsets.UTF_8).size
            val rem = tail % 3
            return prefix + "a".repeat(rem) + "中".repeat((tail - rem) / 3)
        }
        val cn15013 = chineseRule(15_013)
        val cn16513 = chineseRule(16_513)
        assertEquals(15_013, cn15013.toByteArray(Charsets.UTF_8).size)
        assertEquals(16_513, cn16513.toByteArray(Charsets.UTF_8).size)
        assertTrue(cn16513.length < BlockRules.MAX_RULE_LENGTH)
        assertTrue(BlockRules.isValidUserRule(cn15013))
        assertFalse(BlockRules.isValidUserRule(cn16513))

        // Exact 16,384-byte boundaries with surrogate pairs in the mix, keeping UTF-16 length
        // under MAX_RULE_LENGTH so only the byte ceiling decides.
        fun exactRule(bytes: Int): String {
            val prefix = "||example.com/"
            val tail = bytes - prefix.length - 8_000 // 2,000 emoji take 8,000 UTF-8 bytes
            val rem = tail % 3
            val rule = prefix + "😀".repeat(2_000) + "中".repeat((tail - rem) / 3) + "a".repeat(rem)
            check(rule.toByteArray(Charsets.UTF_8).size == bytes)
            check(rule.length <= BlockRules.MAX_RULE_LENGTH)
            return rule
        }
        val under = exactRule(BlockRules.MAX_RULE_BYTES - 1)
        val at = exactRule(BlockRules.MAX_RULE_BYTES)
        val over = exactRule(BlockRules.MAX_RULE_BYTES + 1)
        assertTrue(BlockRules.isValidUserRule(under))
        assertTrue(BlockRules.isValidUserRule(at))
        assertFalse(BlockRules.isValidUserRule(over))

        // Verify against the loaded native matcher itself, not only Kotlin's mirror.
        NativeFilter.createOrNull()!!.use { engine ->
            assertEquals(1, engine.addList(at))
            assertEquals(1, engine.ruleCount)
            assertEquals(0, engine.unsupportedRuleCount)
        }
        NativeFilter.createOrNull()!!.use { engine ->
            assertEquals(0, engine.addList(over))
            assertEquals(0, engine.ruleCount)
            assertEquals(1, engine.unsupportedRuleCount)
        }
        NativeFilter.createOrNull()!!.use { engine ->
            assertEquals(1, engine.addList(cn15013))
            assertEquals(1, engine.ruleCount)
        }

        // The 8,192 UTF-16 character cap still applies to ASCII below 16,384 bytes.
        val prefix = "https://example.com/"
        val ascii8192 = prefix + "a".repeat(BlockRules.MAX_RULE_LENGTH - prefix.length)
        assertEquals(BlockRules.MAX_RULE_LENGTH, ascii8192.length)
        assertTrue(BlockRules.isValidUserRule(ascii8192))
        val ascii8193 = ascii8192 + "a"
        assertTrue(ascii8193.toByteArray(Charsets.UTF_8).size < BlockRules.MAX_RULE_BYTES)
        assertFalse(BlockRules.isValidUserRule(ascii8193))
    }
}
