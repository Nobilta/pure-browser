package com.purebrowser.userscript

import com.purebrowser.core.TextDownloader
import java.net.URI

data class UserScriptMetadata(
    val name: String,
    val namespace: String,
    val version: String,
    val description: String,
    val matches: List<String>,
    val includes: List<String>,
    val excludes: List<String>,
    val excludeMatches: List<String>,
    val grants: List<String>,
    val requires: List<String>,
    val runAt: String,
    val noframes: Boolean,
    val unsupported: List<String>,
    val resources: Map<String, String> = emptyMap(),
    val connects: List<String> = emptyList(),
) {
    val id: String = TextDownloader.sha256(namespace + "\n" + name).take(32)
    val supported: Boolean get() = unsupported.isEmpty()
    /**
     * Whether the script declared [api], in either of the two spellings managers use.
     *
     * `@grant` is written both ways in the wild — the legacy `GM_setValue` and the modern
     * `GM.setValue` — and a script that declared one used to be refused the other purely because
     * the lookup only normalised in one direction. Both are normalised to the underscore form, and
     * the resource-URL trio (`GM_getResourceURL` / `GM.getResourceURL` / `GM.getResourceUrl`) is
     * folded into one name because they are the same API under three spellings.
     */
    fun grants(api: String): Boolean = canonicalGrant(api) in declaredGrants

    private val declaredGrants: Set<String> by lazy { grants.mapTo(HashSet(), ::canonicalGrant) }
    val needsStorage: Boolean get() = grants.any { canonicalGrant(it) in CANONICAL_STORAGE_GRANTS }
    val needsModernBridge: Boolean get() = grants.any { canonicalGrant(it) in CANONICAL_BRIDGE_GRANTS || canonicalGrant(it) in CHANGE_LISTENER_GRANTS }
    val needsBridge: Boolean get() = needsStorage || grants.any { canonicalGrant(it) in CANONICAL_BRIDGE_GRANTS }
    private val matchRules by lazy { matches.mapNotNull(::compilePattern) }
    private val excludeRules by lazy { excludeMatches.mapNotNull(::compilePattern) }

    fun matchesUrl(url: String): Boolean {
        val parsed = parseMatchUrl(url) ?: return false
        return (matchRules.any { it.matches(parsed) } || includes.any { glob(it, url) }) &&
            excludes.none { glob(it, url) } && excludeRules.none { it.matches(parsed) }
    }

    companion object {
        const val MAX_REQUIRES = 8
        const val MAX_RESOURCES = 8

        val STORAGE_GRANTS = setOf("GM_getValue", "GM_setValue", "GM_deleteValue", "GM_listValues",
            "GM.getValue", "GM.setValue", "GM.deleteValue", "GM.listValues",
            "GM_setValues", "GM_getValues", "GM_deleteValues", "GM.setValues", "GM.getValues", "GM.deleteValues",
            "GM_addValueChangeListener", "GM_removeValueChangeListener", "GM.addValueChangeListener", "GM.removeValueChangeListener")
        val BRIDGE_GRANTS = setOf("GM_xmlhttpRequest", "GM_setClipboard", "GM_registerMenuCommand", "GM_unregisterMenuCommand")
        val SUPPORTED_GRANTS = STORAGE_GRANTS + setOf("none", "unsafeWindow", "GM_info", "GM.info",
            "GM_addStyle", "GM.addStyle", "GM_log", "GM.log", "GM_openInTab", "GM.openInTab",
            "GM_getResourceText", "GM.getResourceText", "GM_getResourceURL", "GM.getResourceURL", "GM.getResourceUrl",
            "GM_addElement", "GM.addElement", "GM_xmlhttpRequest", "GM.xmlHttpRequest",
            "GM_setClipboard", "GM.setClipboard", "GM_registerMenuCommand", "GM.registerMenuCommand",
            "GM_unregisterMenuCommand", "GM.unregisterMenuCommand")
        private val CANONICAL_STORAGE_GRANTS = STORAGE_GRANTS.mapTo(HashSet(), ::canonicalGrant)
        private val CANONICAL_BRIDGE_GRANTS = BRIDGE_GRANTS.mapTo(HashSet(), ::canonicalGrant)
        private val CHANGE_LISTENER_GRANTS = setOf("GM_addValueChangeListener", "GM_removeValueChangeListener")
        private val PATTERN = Regex("^(\\*|https?)://(\\*|\\*\\.[a-zA-Z0-9.-]+|[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(/.*)$")

        /**
         * One name per API, whatever the three spellings a `@grant` may use.
         *
         * Both halves normalise to the underscore form, so a lookup never depends on which
         * spelling the script happened to declare, and the resource-URL spellings are one name.
         */
        fun canonicalGrant(api: String): String {
            val underscore = api.replace("GM.", "GM_").replace("GM-", "GM_")
            return when (underscore) {
                "GM_getResourceUrl", "GM_getResourceURL" -> "GM_getResourceURL"
                "GM_xmlHttpRequest" -> "GM_xmlhttpRequest"
                else -> underscore
            }
        }

        fun parse(source: String): UserScriptMetadata {
            require(!source.contains('\u0000')) { "Invalid script source" }
            // Only the header can contain metadata; do not split a large script body into lines.
            val lines = source.removePrefix("\uFEFF").lineSequence().take(20 + 512 + 1).toList()
            val start = lines.indexOfFirst { it.trim() == "// ==UserScript==" }
            val end = lines.indexOfFirst { it.trim() == "// ==/UserScript==" }
            require(start in 0..20 && end > start && end - start <= 512) { "Missing UserScript metadata" }
            require(lines.take(start).all { it.isBlank() || it.trimStart().startsWith("//") }) { "Code before metadata" }
            val fields = linkedMapOf<String, MutableList<String>>()
            val metadataLine = Regex("^\\s*//\\s*@([\\w-]+)(?:\\s+(.*))?\\s*$")
            for (line in lines.subList(start + 1, end)) {
                val match = metadataLine.matchEntire(line) ?: continue
                val value = match.groupValues[2].trim()
                require(value.length <= 2048) { "Metadata too long" }
                fields.getOrPut(match.groupValues[1]) { mutableListOf() }.add(value)
            }
            fun list(key: String) = fields[key]?.distinct().orEmpty()
            fun first(key: String) = fields[key]?.firstOrNull().orEmpty()
            val name = first("name")
            require(name.isNotBlank() && name.length <= 128) { "Missing script name" }
            val problems = mutableListOf<String>()
            val matches = list("match")
            val includes = list("include")
            val excludes = list("exclude")
            val excludeMatches = list("exclude-match")
            if (matches.isEmpty() && includes.isEmpty()) problems += "@match / @include"
            (matches + excludeMatches).filterNot(::validPattern).forEach { problems += "@match " + it }
            (includes + excludes).filter { it.startsWith('/') || it.length > 1024 }
                .forEach { problems += "@include / @exclude " + it }
            val grants = list("grant").ifEmpty { listOf("none") }
            val supportedGrants = SUPPORTED_GRANTS.mapTo(HashSet(), ::canonicalGrant)
            grants.filterNot { canonicalGrant(it) in supportedGrants }.forEach { problems += "@grant " + it }
            if ("none" in grants && grants.size > 1) problems += "@grant none + GM"
            val runAt = first("run-at").ifEmpty { "document-idle" }
            if (runAt !in setOf("document-start", "document-end", "document-idle")) problems += "@run-at " + runAt
            val requires = list("require")
            if (requires.size > MAX_REQUIRES || requires.any { !TextDownloader.isHttpUrl(it) }) problems += "@require URL"
            val resources = linkedMapOf<String, String>()
            for (value in list("resource")) {
                val pair = value.split(Regex("\\s+"), limit = 2)
                if (pair.size != 2 || !Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}").matches(pair[0]) ||
                    !TextDownloader.isHttpUrl(pair.getOrElse(1) { "" }) || resources.containsKey(pair[0])) problems += "@resource"
                else resources[pair[0]] = pair[1]
            }
            if (resources.size > MAX_RESOURCES) problems += "@resource limit"
            listOf("unwrap", "top-level-await", "run-in", "sandbox", "webRequest").filter { fields.containsKey(it) }.forEach { problems += "@" + it }
            return UserScriptMetadata(name, first("namespace").take(256), first("version").take(64),
                first("description").take(2048), matches, includes, excludes, excludeMatches, grants,
                requires, runAt, fields.containsKey("noframes"), problems.distinct(), resources, list("connect"))
        }

        fun validPattern(pattern: String): Boolean = pattern == "<all_urls>" ||
            (pattern.length <= 1024 && PATTERN.matches(pattern))

        private data class ParsedUrl(val scheme: String, val host: String, val pathAndQuery: String)

        private fun parseMatchUrl(url: String): ParsedUrl? {
            if (url.isEmpty() || url.length > 8192 || url.any { it.isWhitespace() || it.isISOControl() }) return null
            val withoutFragment = url.substringBefore('#')
            val schemeSeparator = withoutFragment.indexOf("://")
            if (schemeSeparator <= 0) return null
            val authorityStart = schemeSeparator + 3
            var authorityEnd = withoutFragment.length
            for (index in authorityStart until withoutFragment.length) {
                if (withoutFragment[index] == '/' || withoutFragment[index] == '?') {
                    authorityEnd = index
                    break
                }
            }
            if (authorityEnd == authorityStart) return null
            val authorityUri = runCatching { URI(withoutFragment.substring(0, authorityEnd)) }.getOrNull() ?: return null
            val scheme = authorityUri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = authorityUri.host?.lowercase() ?: return null
            val rest = withoutFragment.substring(authorityEnd)
            val pathAndQuery = when {
                rest.isEmpty() -> "/"
                rest.startsWith("?") -> "/$rest"
                else -> rest
            }
            return ParsedUrl(scheme, host, pathAndQuery)
        }

        private data class MatchRule(val scheme: String, val host: String, val path: String) {
            fun matches(url: ParsedUrl): Boolean {
                if (scheme != "*" && !scheme.equals(url.scheme, true)) return false
                val actual = url.host
                if (host != "*" && host != actual &&
                    !(host.startsWith("*.") && (actual == host.drop(2) || actual.endsWith(host.drop(1))))) return false
                return glob(path, url.pathAndQuery)
            }
        }
        private fun compilePattern(pattern: String): MatchRule? {
            if (pattern == "<all_urls>") return MatchRule("*", "*", "*")
            val match = PATTERN.matchEntire(pattern) ?: return null
            return MatchRule(match.groupValues[1], match.groupValues[2].lowercase(), match.groupValues[3])
        }

        /** Constant-space wildcard matching; worst-case work is pattern length × value length. */
        fun glob(pattern: String, value: String): Boolean {
            var p = 0
            var v = 0
            var star = -1
            var mark = 0
            while (v < value.length) {
                if (p < pattern.length && pattern[p] == '*') { star = p++; mark = v }
                else if (p < pattern.length && pattern[p] == value[v]) { p++; v++ }
                else if (star >= 0) { p = star + 1; v = ++mark }
                else return false
            }
            while (p < pattern.length && pattern[p] == '*') p++
            return p == pattern.length
        }
    }
}

data class InstalledUserScript(
    val metadata: UserScriptMetadata,
    val source: String,
    val sourceUrl: String? = null,
    val requiredCode: List<String> = emptyList(),
    val enabled: Boolean = true,
    val values: String = "{}",
    val resources: Map<String, ScriptResource> = emptyMap(),
)
