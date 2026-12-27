package com.purebrowser.filter

import java.io.IOException

/** Validation rejects error pages and empty updates before replacing a working snapshot. */
object FilterListFormat {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 32 * 1024 * 1024
    const val MAX_LINES = 200_000

    /**
     * How many lists may be loaded at once: every preset list, every custom subscription, and the
     * one local list of rules the user wrote by hand. A payload beyond this is refused outright,
     * which leaves the engine holding its previous snapshot — so the number has to track the lists
     * the app can actually produce rather than being a round figure. [FilterSubscriptions] holds
     * the two counts this adds up, and `UserRuleStoreTest` asserts the sum.
     */
    const val MAX_LISTS = 40

    fun validate(text: String): Int = inspect(text).rules

    internal fun inspect(text: String): ValidatedPayload {
        val bytes = FilterController.utf8Bytes(text)
        if (bytes > MAX_BYTES || text.contains('\u0000')) throw IOException("Invalid filter list")
        val start = text.trimStart().take(512).lowercase()
        if (start.startsWith("<") || start.startsWith("{") || (start.startsWith("[") && !start.startsWith("[adblock")) ||
            HTML_PREFIX.containsMatchIn(text.take(65_536).lineSequence()
                .filterNot { it.trimStart().startsWith('!') }.joinToString("\n"))) {
            throw IOException("Not an Adblock filter list")
        }
        var breaks = 0
        for (i in text.indices) {
            val c = text[i]
            if (c == '\n' || c == '\r' && text.getOrNull(i + 1) != '\n') {
                if (++breaks >= MAX_LINES) throw IOException("Too many filter lines")
            }
        }
        // Let the Rust parser decide what a rule is; the Kotlin copy below is the JVM-test
        // fallback and would otherwise be a second, drifting grammar.
        if (NativeFilter.isAvailable) {
            val stats = NativeFilter.listStats(text)
            if (stats < 0) throw IOException("No filter rules")
            val network = (stats ushr 32).toInt()
            val cosmetic = (stats and 0xFFFF_FFFFL).toInt()
            if (network + cosmetic == 0) throw IOException("No filter rules")
            return ValidatedPayload(text, network + cosmetic, bytes.toInt())
        }
        var count = 0
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isNotEmpty() && line.length <= BlockRules.MAX_RULE_LENGTH &&
                FilterController.utf8Bytes(line) <= BlockRules.MAX_RULE_BYTES &&
                !line.startsWith('!') && !line.startsWith('[')) {
                // The counting rule this app writes its own rules against: a line with a separator,
                // an anchor, or a cosmetic marker is a rule. What it deliberately does not do is
                // demand one of those characters from the *anchored* text — `||ads^` is a host
                // pattern, and a test for a separator on the stripped body misses it.
                // Extended cosmetic `#?#` / `#@?#` rules are accepted only when domain-scoped and
                // using `:has(`, `:style(`, or `:has-text(` (matching native `CosmeticMatcher`).
                val extIdx = line.indexOf("#@?#").takeIf { it >= 0 } ?: line.indexOf("#?#")
                if (extIdx >= 0) {
                    val lower = line.lowercase()
                    if (extIdx > 0 && !lower.contains(":-abp-") &&
                        (lower.contains(":has(") || lower.contains(":style(") || lower.contains(":has-text("))
                    ) {
                        count++
                    }
                    return@forEach
                }
                if (line.contains("##") || line.contains("#@#")) {
                    count++
                    return@forEach
                }
                if (line.any(Char::isWhitespace)) return@forEach
                val body = line.removePrefix("@@")
                val pattern = if (body.startsWith("||")) body.substring(2) else body.removePrefix("|")
                val unanchored = pattern.removeSuffix("|")
                // A body that only repeats separators (`|`, `||`, `/`, `.`) names nothing: the
                // engine refuses it for having an empty pattern, so counting it would let a payload
                // of bare anchors pass as a list with rules in it.
                if (unanchored.none { it.isLetterOrDigit() }) return@forEach
                if (unanchored.contains('.') || unanchored.contains('/') || line.contains('|')) count++
            }
        }
        if (count == 0) throw IOException("No filter rules")
        return ValidatedPayload(text, count, bytes.toInt())
    }

    /** Compiled once: every downloaded list is validated, and most are megabytes. */
    private val HTML_PREFIX = Regex("(?i)<(?:!doctype\\s+html|html\\b|head\\b|body\\b)")
}

/** Immutable snapshot metadata follows the exact text checked by the parser or digest cache. */
internal class ValidatedPayload(val text: String, val rules: Int, val bytes: Int)

/** Preserve the wire map while sharing parser results between preview, apply and export. */
class FilterSnapshots internal constructor(private val payloads: Map<String, ValidatedPayload>) : AbstractMap<String, String>() {
    override val entries = payloads.mapValues { it.value.text }.entries
    val bytes = payloads.values.sumOf { it.bytes.toLong() }
    internal fun payload(url: String): ValidatedPayload? = payloads[url]
}
