package com.purebrowser.filter

import com.purebrowser.core.UrlUtils
import com.purebrowser.text.LocalHtmlDocument
import java.net.URI
import java.util.Locale

/**
 * Turns what a user pointed at into a filter rule.
 *
 * Kept apart from the stores and the screen so the text this app writes can be tested as text. That
 * matters because the engine drops a rule it cannot parse without a word: an unparseable rule and
 * no rule at all look identical from the outside, and the user has no way to tell which one they
 * have. Every function here either returns a rule the engine accepts or returns null so the caller
 * can say why.
 */
internal object BlockRules {

    /** Longest rule this app writes; the same ceiling [FilterListFormat] counts as one rule. */
    const val MAX_RULE_LENGTH = 8_192

    /**
     * UTF-8 byte ceiling per line in the native matcher (`MAX_RULE_LENGTH` in
     * `rust/adblock/src/matcher.rs`, also applied to cosmetic lines in `cosmetic.rs`).
     * A line above it is skipped natively even when its character count fits [MAX_RULE_LENGTH].
     */
    const val MAX_RULE_BYTES = 16 * 1024

    /**
     * Whether a cosmetic selector may be hidden by a saved element rule.
     *
     * The picker writes descendant and child combinators (`A > B`), so the check cannot be about
     * the selector's shape; it is about whether the engine would keep it. A selector the native
     * cosmetic parser drops leaves a rule that claims to hide something and hides nothing.
     *
     * What the selector hides is not judged: a selector naming the document is as usable as any
     * other, so a pick of one is written and applied exactly like a rule the user typed.
     */
    fun isUsableElementSelector(selector: String): Boolean = isUsableSelector(selector.trim())

    /**
     * The exact address, without its query or fragment.
     *
     * Dropping the query is what makes the rule survive: ad URLs are often the same path with a
     * fresh cache-busting parameter every load, and a rule carrying the first one would match once
     * and never again.
     *
     * Null when there is nothing worth blocking precisely — a URL with no path is the whole host,
     * and the caller offers that as its own choice rather than writing a rule that would read as
     * "block everything on this site". A URL carrying EasyList's own meta-characters is also
     * refused, because `*`, `^` and `|` change what the pattern means and this app has no way to
     * escape them.
     */
    fun addressRule(url: String): String? {
        val parsed = parse(url) ?: return null
        val path = parsed.rawPath.orEmpty()
        if (path.isEmpty() || path == "/") return null
        val address = buildString {
            append(parsed.scheme.lowercase(Locale.ROOT))
            append("://")
            parsed.rawAuthority?.let(::append)
            append(path)
        }
        return address.takeIf { it.length <= MAX_RULE_LENGTH && isPlainPattern(it) }
    }

    /**
     * Every request to that host, as `||host^`.
     *
     * The `||` anchor matches the host and any subdomain below it, so a rule written for
     * `example.com` also covers `cdn.example.com` — which is usually the point: the same ad host
     * serves the same slot from several names.
     */
    fun hostRule(url: String): String? {
        // Validated the same way a cosmetic scope is, because "https://" reads as a host of nothing
        // and would otherwise write the rule `||^`, which is not a rule at all.
        val host = hostOf(url)?.let(::siteHost) ?: return null
        return "||$host^"
    }

    /**
     * Hides what [selector] matches, on one site or on every site.
     *
     * [allSites] writes the generic form, which the engine applies everywhere; otherwise the rule is
     * scoped to [host] and — because the engine matches a domain and everything below it — to that
     * site's subdomains as well.
     *
     * Only the picker writes one, and a selector naming the document is written like any other:
     * what a rule hides is the user's choice. Null is for a selector the engine would drop.
     */
    fun elementRule(host: String?, selector: String?, allSites: Boolean): String? {
        val element = selector?.trim()?.takeIf { isUsableSelector(it) } ?: return null
        if (allSites) return "##$element"
        val site = host?.let(::siteHost) ?: return null
        return "$site##$element"
    }

    /**
     * Whether a rule can be handed to the engine as-is, whether the user typed it, imported it or
     * picked it on the page.
     *
     * The first guard is a contract with [FilterListFormat.validate]: every rule this accepts must
     * be one that validate counts. A line it does not count would make the payload the hand-written
     * rules travel in uncountable, which raises "No filter rules" and leaves the engine on its
     * previous snapshot. The two are not otherwise the same test — validate counts any line that
     * could be a rule in a subscribed list, including shapes this app will never write for a user.
     *
     * Nothing is refused for what it hides: a selector naming the document is the user's own
     * choice, and nothing asks about it. Everything that would break the rule file or be dropped by
     * the engine is still refused, because such a rule cannot work.
     */
    fun isValidUserRule(rule: String): Boolean {
        val line = rule.trim()
        // The count [FilterListFormat.validate] performs. Control characters (a newline above all)
        // would also end the rule and start another one, so they are refused for every kind. Both
        // the character cap and the native UTF-8 byte cap apply: multi-byte text under the character
        // cap can still exceed 16 KiB and be skipped by the matcher.
        if (line.isEmpty() || line.length > MAX_RULE_LENGTH || FilterController.utf8Bytes(line) > MAX_RULE_BYTES ||
            line.any { it.isISOControl() }) {
            return false
        }
        if (line.startsWith('!') || line.startsWith('[')) return false
        // `#?#` is its own cosmetic form — an `:-abp-properties` scope this engine does not
        // implement. It is refused before the `##` branch below, which would otherwise match the
        // `##` inside `example.com##div#?#span` and then judge only what follows it.
        if (line.contains("#?#") || line.contains("#@?#") || line.contains("#%#") || line.contains("#@%#")) return false
        if (line.contains("##") || line.contains("#@#")) {
            val (site, element) = line.split("##", "#@#", limit = 2).let { it[0] to it.getOrNull(1).orEmpty() }
            if (site != site.trim() || (site.isNotEmpty() && siteHost(site) == null)) return false
            // A cosmetic selector legitimately contains whitespace: it is the descendant
            // combinator, and the picker's path fallback (`A > B > C`) always produces one.
            // Leading/trailing whitespace around the selector is trimmed by cosmetic.rs too.
            return isUsableSelector(element.trim())
        }
        // A plain host or address pattern. Whitespace is not meaningful in one, and braces and
        // parentheses are not part of one, so a rule carrying either is a kind this engine does
        // not implement and must not be stored. A `$` is refused for the same reason: the engine
        // reads it and everything after it as options, so a path that merely contains one comes back
        // from the parser as `Unsupported` and the rule would sit in the list doing nothing.
        if (line.any { it.isWhitespace() }) return false
        if (line.any { it == '{' || it == '}' || it == '(' || it == ')' }) return false
        if (line.contains('$')) return false
        val body = line.removePrefix("@@")
        if (body.length > 1 && body.startsWith('/') && body.endsWith('/')) return false
        val prefix = if (body.startsWith("||")) "||" else "|"
        val unanchored = body.removePrefix(prefix).removeSuffix("|")
        if ('|' in unanchored) return false
        if (unanchored.isEmpty()) return false
        // A pattern that is nothing but separators — `/`, `.`, `||/` — is refused: the engine
        // would match it against every http(s) request, which is not a rule the user pointed at.
        if (unanchored.none { it.isLetterOrDigit() }) return false
        if (unanchored.contains('.') || unanchored.contains('/')) return true
        // A dotless host under the domain anchor is legitimate: `||localhost^` and `||adserver^`
        // name a host and everything below it, and the engine keeps exactly those. The same
        // characters without `||` are an unanchored substring pattern, which is a different and
        // far wider rule, so they stay refused.
        return body.startsWith("||") && isPlainHost(unanchored.removeSuffix("^"))
    }

    /** A pattern of hostname characters only; mirrors the engine's own `is_plain_host`. */
    private fun isPlainHost(pattern: String): Boolean = pattern.isNotEmpty() &&
        pattern.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }

    /** The host a rule or a cosmetic scope would name, or null when there is not one. */
    fun hostOf(url: String): String? = if (LocalHtmlDocument.isLocalUrl(url)) null else UrlUtils.hostOf(url)

    private fun parse(url: String): URI? {
        if (url.length > MAX_RULE_LENGTH || LocalHtmlDocument.isLocalUrl(url)) return null
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (parsed.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        if (parsed.host.isNullOrBlank()) return null
        return parsed
    }

    /**
     * A rule is a plain substring pattern only while it holds none of EasyList's meta-characters.
     *
     * `$` is one of them here even though it is a legal character in a path: the engine splits a
     * rule at its last `$` and reads what follows as options, so `.../banner$1.png` becomes options
     * `1.png` and the whole rule is dropped as unsupported. Writing it would show a rule in the
     * user's list that blocks nothing.
     */
    private fun isPlainPattern(pattern: String): Boolean =
        pattern.none {
            it == '*' || it == '^' || it == '|' || it == '$' ||
                it == '{' || it == '}' || it == '(' || it == ')'
        }

    internal fun siteHost(host: String): String? {
        val site = host.trim().lowercase(Locale.ROOT)
        if (site.isEmpty() || site.length > 253) return null
        if (site.none { it in DOMAIN_DOT_SEPARATORS }) return null
        if (site.first() in DOMAIN_DOT_SEPARATORS || site.last() in DOMAIN_DOT_SEPARATORS) return null
        // Keep the established ASCII scope rules intact; Unicode uses the engine's UTS #46 key.
        val normalized = if (site.any { it.code > 0x7f }) UrlUtils.canonicalSiteIdentityHost(site) ?: return null else site
        if (normalized.length > 253) return null
        if (normalized.startsWith('.') || normalized.endsWith('.')) return null
        // The engine refuses a domain pattern carrying its own syntax or non-hostname characters,
        // so these are refused here too rather than written and silently dropped.
        if (!normalized.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }) return null
        return normalized
    }

    private val DOMAIN_DOT_SEPARATORS = setOf('.', '\u3002', '\uff0e', '\uff61')

    /**
     * Whether the engine will keep this selector.
     *
     * Two kinds of otherwise plausible selector are refused because the cosmetic parser drops them
     * wholesale: a style declaration (`##.ad{display:none}`, which is a different rule kind this
     * engine does not implement) and the scripted forms (`##+js(...)`, `:has-text(...)`).
     *
     * What the selector hides is not part of this: `##body` blanks the page, and it is kept like any
     * other selector because the engine keeps it and the user chose it.
     */
    private fun isUsableSelector(selector: String): Boolean {
        if (selector.isEmpty() || selector.length > MAX_SELECTOR_CHARS) return false
        if (selector.startsWith('^') || selector.contains("/*") || selector.endsWith('\\')) return false
        // A marker inside the selector would end the rule early and let whatever follows it be read
        // as another rule: `example.com##a##body` reaches the engine as a rule for `a` plus one
        // for the whole document. Nothing a picker produces contains one.
        if (selector.contains("##") || selector.contains("#@#") || selector.contains("#?#") || selector.contains("#%#")) return false
        if (selector.any { it.isISOControl() || it == '{' || it == '}' || it == '@' }) return false
        if (!isBalancedSelector(selector)) return false
        // Mirrors the cosmetic parser's own unsupported list (rust/adblock/src/cosmetic.rs): a
        // selector it would drop is a rule that looks stored and blocks nothing, which is worse
        // than refusing it.
        val normalizedSelector = selector.lowercase(Locale.ROOT)
        if (UNSUPPORTED_SELECTOR_FORMS.any(normalizedSelector::contains)) return false
        return true
    }

    private fun isBalancedSelector(selector: String): Boolean {
        val stack = ArrayDeque<Char>()
        var quote: Char? = null
        var escaped = false
        for (ch in selector) {
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
                continue
            }
            if (quote != null) {
                if (ch == quote) quote = null
                continue
            }
            when (ch) {
                '"', '\'' -> quote = ch
                '(' -> stack.addLast(')')
                '[' -> stack.addLast(']')
                ')', ']' -> if (stack.removeLastOrNull() != ch) return false
                ';' -> return false
            }
        }
        return !escaped && quote == null && stack.isEmpty()
    }

    /** The forms the cosmetic parser skips wholesale; kept in step with the native engine. */
    private val UNSUPPORTED_SELECTOR_FORMS = listOf(
        "+js(", ":has-text(", ":matches-css", ":matches-attr(", ":matches-path(",
        ":watch-attr(", ":min-text-length(", ":contains(", ":upward(", ":nth-ancestor(",
        ":xpath(", ":remove(", ":style(", ":-abp-",
    )

    /** The selector length the engine counts in characters, in addition to [MAX_RULE_LENGTH]. */
    private const val MAX_SELECTOR_CHARS = 2_048
}
