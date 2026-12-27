package com.purebrowser.userscript

import com.purebrowser.core.TextDownloader
import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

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
    private val includeRules by lazy { includes.map(::compileInclude) }
    private val excludeGlobOrRegex by lazy { excludes.map(::compileInclude) }

    fun matchesUrl(url: String): Boolean {
        val parsed = parseMatchUrl(url) ?: return false
        return (matchRules.any { it.matches(parsed) } || includeRules.any { it.matches(url, parsed) }) &&
            excludeGlobOrRegex.none { it.matches(url, parsed) } && excludeRules.none { it.matches(parsed) }
    }

    companion object {
        const val MAX_REQUIRES = 24
        const val MAX_RESOURCES = 24
        private const val MAX_REGEX_BODY_CHARS = 256
        private const val MAX_REGEX_VARIABLE_QUANTIFIERS = 4
        private const val MAX_REGEX_UNBOUNDED_PER_BRANCH = 1
        private const val MAX_REGEX_BRANCH_COMBINATIONS = 64L
        private const val MAX_REGEX_UNBOUNDED_BRANCH_COMBINATIONS = 8L
        private const val MAX_REGEX_BRANCH_PRODUCT = 32
        private const val MAX_REGEX_REPEAT_BOUND = 32
        private const val MAX_REGEX_CHAR_READS = 50_000
        private const val MAX_IMPLICIT_GRANT_SCAN_CHARS = 512 * 1024

        val STORAGE_GRANTS = setOf(
            "GM_getValue", "GM_setValue", "GM_deleteValue", "GM_listValues",
            "GM.getValue", "GM.setValue", "GM.deleteValue", "GM.listValues",
            "GM_setValues", "GM_getValues", "GM_deleteValues", "GM.setValues", "GM.getValues", "GM.deleteValues",
            "GM_addValueChangeListener", "GM_removeValueChangeListener", "GM.addValueChangeListener", "GM.removeValueChangeListener",
        )
        val BRIDGE_GRANTS = setOf(
            "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM_xmlHttpRequest",
            "GM_setClipboard", "GM.setClipboard",
            "GM_registerMenuCommand", "GM.registerMenuCommand",
            "GM_unregisterMenuCommand", "GM.unregisterMenuCommand",
            "GM_download", "GM.download",
            "GM_notification", "GM.notification",
            "window.close", "window.focus",
        )
        val SUPPORTED_GRANTS = STORAGE_GRANTS + BRIDGE_GRANTS + setOf(
            "none", "unsafeWindow", "GM_info", "GM.info",
            "GM_addStyle", "GM.addStyle", "GM_log", "GM.log", "GM_openInTab", "GM.openInTab",
            "GM_getResourceText", "GM.getResourceText", "GM_getResourceURL", "GM.getResourceURL", "GM.getResourceUrl",
            "GM_addElement", "GM.addElement", "window.onurlchange",
        )
        /** Low-privilege legacy APIs eligible for automatic inference when `@grant` is completely omitted. */
        private val SAFE_IMPLICIT_GRANTS = setOf(
            "GM_addStyle", "GM_getValue", "GM_setValue", "GM_deleteValue", "GM_listValues",
            "GM_log", "GM_openInTab", "GM_getResourceText", "GM_getResourceURL", "unsafeWindow",
        )
        private val CANONICAL_STORAGE_GRANTS = STORAGE_GRANTS.mapTo(HashSet(), ::canonicalGrant)
        private val CANONICAL_BRIDGE_GRANTS = BRIDGE_GRANTS.mapTo(HashSet(), ::canonicalGrant)
        private val CHANGE_LISTENER_GRANTS = setOf("GM_addValueChangeListener", "GM_removeValueChangeListener")
        private val PATTERN = Regex("^(\\*|https?)://(\\*|\\*\\.[a-zA-Z0-9.-]+|[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::(\\*|[0-9]{1,5}))?(/.*)$")
        /** Shared with `userscript-runtime.js` so Kotlin and JS `.tld` matching stay identical. */
        private val COMMON_SECOND_LEVEL_DOMAINS = setOf(
            "co", "com", "org", "net", "gov", "gouv", "gob", "edu", "ac", "or", "ne", "go",
            "gr", "ad", "ed", "lg", "id", "web", "mil", "sch", "nom", "plc", "ltd", "me", "int",
        )
        private val REGEX_BEFORE_KEYWORDS = setOf(
            "return", "case", "throw", "typeof", "in", "of", "yield", "await", "else", "do", "new", "delete", "void",
        )
        private val CONTROL_PAREN_KEYWORDS = setOf("if", "while", "for", "with")
        private val IMPLICIT_TOKEN = Regex("(GM[_.]\\w+|unsafeWindow)")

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
            val clean = source.removePrefix("\uFEFF")
            val lines = clean.lineSequence().take(20 + 512 + 1).toList()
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
            (includes + excludes).filterNot(::validIncludeOrExclude)
                .forEach { problems += "@include / @exclude " + it }
            val explicitGrants = list("grant")
            val grants = if (explicitGrants.isNotEmpty()) explicitGrants else {
                // Slice strictly after the exact closing header line so a metadata value containing
                // "// ==/UserScript==" cannot shift the implicit-grant scan into the header.
                val bodyStart = findBodyOffsetAfterLine(clean, end)
                inferSafeLegacyGrants(clean.substring(bodyStart))
            }
            val supportedGrants = SUPPORTED_GRANTS.mapTo(HashSet(), ::canonicalGrant)
            grants.filterNot { canonicalGrant(it) in supportedGrants }.forEach { problems += "@grant " + it }
            if ("none" in grants && grants.size > 1) problems += "@grant none + GM"
            val runAt = first("run-at").ifEmpty { "document-idle" }
            if (runAt !in setOf("document-start", "document-body", "document-end", "document-idle")) {
                problems += "@run-at " + runAt
            }
            val requires = list("require")
            if (requires.size > MAX_REQUIRES || requires.any { !TextDownloader.isHttpUrl(it) }) problems += "@require URL"
            val resources = linkedMapOf<String, String>()
            for (value in list("resource")) {
                val pair = value.split(Regex("\\s+"), limit = 2)
                if (pair.size != 2 || !Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}").matches(pair[0]) ||
                    !TextDownloader.isHttpUrl(pair.getOrElse(1) { "" }) || resources.containsKey(pair[0])
                ) problems += "@resource"
                else resources[pair[0]] = pair[1]
            }
            if (resources.size > MAX_RESOURCES) problems += "@resource limit"
            listOf("unwrap", "top-level-await", "run-in", "sandbox", "webRequest")
                .filter { fields.containsKey(it) }
                .forEach { problems += "@" + it }
            return UserScriptMetadata(
                name, first("namespace").take(256), first("version").take(64),
                first("description").take(2048), matches, includes, excludes, excludeMatches, grants,
                requires, runAt, fields.containsKey("noframes"), problems.distinct(), resources, list("connect"),
            )
        }

        /**
         * Infers only low-privilege legacy grants when `@grant` is completely omitted.
         * High-privilege APIs (`GM_xmlhttpRequest`, `GM_download`, `GM_setClipboard`, menu,
         * notification, `window.close`/`focus`) always require an explicit `@grant`.
         */
        internal fun inferSafeLegacyGrants(body: String): List<String> {
            val code = stripJsCommentsAndLiterals(body.take(MAX_IMPLICIT_GRANT_SCAN_CHARS))
            val inferred = linkedSetOf<String>()
            for (match in IMPLICIT_TOKEN.findAll(code)) {
                val start = match.range.first
                val end = match.range.last + 1
                if (start > 0 && (code[start - 1].isLetterOrDigit() || code[start - 1] == '_' || code[start - 1] == '$' || code[start - 1] == '.')) {
                    continue
                }
                if (end < code.length && (code[end].isLetterOrDigit() || code[end] == '_' || code[end] == '$')) {
                    continue
                }
                val canonical = canonicalGrant(match.value)
                if (canonical in SAFE_IMPLICIT_GRANTS) inferred += canonical
            }
            return if (inferred.isEmpty()) listOf("none") else inferred.toList()
        }

        /**
         * Strips JS comments and blanks out string/regex literal interiors so identifiers inside
         * comments or string literals never trigger false implicit grants, and regex literals
         * containing slashes or stars never corrupt comment scanning.
         */
        internal fun stripJsCommentsAndLiterals(input: String): String {
            val out = StringBuilder(input.length)
            var i = 0
            var canStartRegex = true
            var atStatementStart = true
            var lastWord = ""
            val word = StringBuilder()
            val templateBraces = ArrayDeque<Int>()
            val controlParens = ArrayDeque<Boolean>()
            // Tracks whether each `{` was opened in expression position (object literal -> `}` ends
            // an expression so `/` is division) vs statement position (block -> `}` allows regex).
            val braceIsExpression = ArrayDeque<Boolean>()

            fun flushWord() {
                if (word.isEmpty()) return
                lastWord = word.toString()
                word.setLength(0)
                canStartRegex = lastWord in REGEX_BEFORE_KEYWORDS
            }

            fun consumeTemplateChunk() {
                out.append(' ')
                while (i < input.length) {
                    val tc = input[i]
                    if (tc == '\\' && i + 1 < input.length) {
                        i += 2
                        continue
                    }
                    if (tc == '`') {
                        i++
                        canStartRegex = false
                        lastWord = ""
                        return
                    }
                    if (tc == '$' && i + 1 < input.length && input[i + 1] == '{') {
                        i += 2
                        templateBraces.addLast(0)
                        canStartRegex = true
                        lastWord = ""
                        return
                    }
                    if (tc == '\n') out.append('\n')
                    i++
                }
            }

            while (i < input.length) {
                val c = input[i]
                if (c.isLetterOrDigit() || c == '_' || c == '$') {
                    word.append(c)
                    out.append(c)
                    atStatementStart = false
                    i++
                    continue
                }
                if (!c.isWhitespace()) flushWord()
                when {
                    c == '\'' || c == '"' -> {
                        val quote = c
                        out.append(' ')
                        i++
                        while (i < input.length) {
                            val sc = input[i]
                            if (sc == '\\' && i + 1 < input.length) {
                                i += 2
                                continue
                            }
                            if (sc == quote) {
                                i++
                                break
                            }
                            if (sc == '\n') out.append('\n')
                            i++
                        }
                        canStartRegex = false
                        atStatementStart = false
                        lastWord = ""
                    }
                    c == '`' -> {
                        i++
                        consumeTemplateChunk()
                        atStatementStart = false
                    }
                    c == '{' && templateBraces.isNotEmpty() -> {
                        templateBraces.addLast(templateBraces.removeLast() + 1)
                        braceIsExpression.addLast(canStartRegex && !atStatementStart)
                        out.append(c)
                        canStartRegex = true
                        atStatementStart = true
                        lastWord = ""
                        i++
                    }
                    c == '}' && templateBraces.isNotEmpty() -> {
                        val depth = templateBraces.removeLast()
                        if (depth == 0) {
                            i++
                            consumeTemplateChunk()
                            atStatementStart = false
                        } else {
                            templateBraces.addLast(depth - 1)
                            val wasExpr = braceIsExpression.removeLastOrNull() ?: true
                            out.append(c)
                            canStartRegex = !wasExpr
                            atStatementStart = !wasExpr
                            lastWord = ""
                            i++
                        }
                    }
                    c == '{' -> {
                        braceIsExpression.addLast(canStartRegex && !atStatementStart)
                        out.append(c)
                        canStartRegex = true
                        atStatementStart = true
                        lastWord = ""
                        i++
                    }
                    c == '}' -> {
                        val wasExpr = braceIsExpression.removeLastOrNull() ?: true
                        out.append(c)
                        canStartRegex = !wasExpr
                        atStatementStart = !wasExpr
                        lastWord = ""
                        i++
                    }
                    c == '(' -> {
                        controlParens.addLast(lastWord in CONTROL_PAREN_KEYWORDS)
                        out.append(c)
                        canStartRegex = true
                        atStatementStart = false
                        lastWord = ""
                        i++
                    }
                    c == ')' -> {
                        val wasControl = controlParens.removeLastOrNull() ?: false
                        out.append(c)
                        canStartRegex = wasControl
                        atStatementStart = wasControl
                        lastWord = ""
                        i++
                    }
                    (c == '+' && i + 1 < input.length && input[i + 1] == '+') ||
                        (c == '-' && i + 1 < input.length && input[i + 1] == '-') -> {
                        // Postfix `++`/`--` ends an expression (`i++ / 2` is division); prefix keeps regex possible.
                        out.append(c).append(c)
                        atStatementStart = false
                        lastWord = ""
                        i += 2
                    }
                    c == '/' && i + 1 < input.length && input[i + 1] == '/' -> {
                        i += 2
                        while (i < input.length && input[i] != '\n' && input[i] != '\r') i++
                        out.append('\n')
                    }
                    c == '/' && i + 1 < input.length && input[i + 1] == '*' -> {
                        i += 2
                        while (i + 1 < input.length && !(input[i] == '*' && input[i + 1] == '/')) i++
                        i = (i + 2).coerceAtMost(input.length)
                        out.append(' ')
                    }
                    c == '/' && canStartRegex -> {
                        out.append(' ')
                        i++
                        var inClass = false
                        while (i < input.length) {
                            val rc = input[i]
                            if (rc == '\n' || rc == '\r') break
                            if (rc == '\\' && i + 1 < input.length) {
                                i += 2
                                continue
                            }
                            if (rc == '[') inClass = true
                            else if (rc == ']') inClass = false
                            else if (rc == '/' && !inClass) {
                                i++
                                while (i < input.length && input[i].isLetter()) i++
                                break
                            }
                            i++
                        }
                        canStartRegex = false
                        atStatementStart = false
                        lastWord = ""
                    }
                    else -> {
                        out.append(c)
                        if (!c.isWhitespace()) {
                            canStartRegex = c in "([,{;:!=?&|^+-%~<>"
                            atStatementStart = c == ';'
                            lastWord = ""
                        }
                        i++
                    }
                }
            }
            return out.toString()
        }

        fun validPattern(pattern: String): Boolean {
            if (pattern == "<all_urls>") return true
            if (pattern.length > 1024) return false
            val match = PATTERN.matchEntire(pattern) ?: return false
            val port = match.groupValues[3]
            if (port.isNotEmpty() && port != "*") {
                val value = port.toIntOrNull() ?: return false
                if (value !in 1..65535) return false
            }
            return true
        }

        fun validIncludeOrExclude(pattern: String): Boolean {
            if (pattern.isEmpty() || pattern.length > 1024) return false
            if (!pattern.startsWith('/')) return true
            return parseSafeRegex(pattern) != null
        }

        /**
         * Parses a `/pattern/` or `/pattern/i` `@include`/`@exclude` regex only when it passes
         * strict linear-safety checks preventing catastrophic backtracking in both Java `Pattern`
         * and V8 `RegExp`:
         * - No backreferences, lookarounds, inline flags, or named groups.
         * - No nested quantifiers or nested quantified alternations.
         * - Bounded global variable-length quantifier count (`<= 4`), per-branch unbounded count
         *   (`<= 1`), per-branch bounded-quantifier combination product (`<= 64`, or `<= 8` when
         *   combined with an unbounded quantifier), repeat bound (`<= 32`), and multiplicative
         *   branch product (`<= 32`).
         */
        internal fun parseSafeRegex(pattern: String): Pattern? {
            if (!pattern.startsWith('/') || pattern.length < 3) return null
            val ignoreCase = pattern.endsWith("/i")
            val endSlash = if (ignoreCase) pattern.length - 2 else pattern.length - 1
            if (endSlash <= 1 || pattern[endSlash] != '/') return null
            val body = pattern.substring(1, endSlash)
            if (!isSafeLinearRegex(body)) return null
            val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE else 0
            return runCatching { Pattern.compile(body, flags) }.getOrNull()
        }

        private fun findBodyOffsetAfterLine(text: String, lineIndex: Int): Int {
            var currentLine = 0
            var idx = 0
            while (idx < text.length) {
                val c = text[idx]
                if (c == '\n') {
                    if (currentLine == lineIndex) return idx + 1
                    currentLine++
                } else if (c == '\r') {
                    if (idx + 1 < text.length && text[idx + 1] == '\n') idx++
                    if (currentLine == lineIndex) return idx + 1
                    currentLine++
                }
                idx++
            }
            return text.length
        }

        internal fun isSafeLinearRegex(body: String): Boolean {
            if (body.isEmpty() || body.length > MAX_REGEX_BODY_CHARS) return false
            class GroupState(
                var hasQuantifier: Boolean = false,
                var hasInnerGroup: Boolean = false,
                var branches: Int = 1,
                var currentBranchUnbounded: Int = 0,
                var maxBranchUnbounded: Int = 0,
                var currentBranchCombos: Long = 1L,
                var maxBranchCombos: Long = 1L,
            )
            fun withinBranchBudget(state: GroupState): Boolean {
                if (state.currentBranchUnbounded > MAX_REGEX_UNBOUNDED_PER_BRANCH) return false
                val limit = if (state.currentBranchUnbounded > 0) MAX_REGEX_UNBOUNDED_BRANCH_COMBINATIONS
                else MAX_REGEX_BRANCH_COMBINATIONS
                return state.currentBranchCombos <= limit
            }
            fun multiplyBranchCombos(state: GroupState, factor: Long): Boolean {
                if (factor > MAX_REGEX_BRANCH_COMBINATIONS) return false
                state.currentBranchCombos *= factor
                return withinBranchBudget(state)
            }
            val groups = ArrayDeque<GroupState>()
            // Root synthetic frame tracks alternation branches at the top level.
            groups.addLast(GroupState())
            var inClass = false
            var lastAtomHasQuantifier = false
            var lastAtomWasNestedGroup = false
            var lastAtomBranches = 1
            var lastWasQuantifier = false
            var totalVariableQuantifiers = 0
            var branchProduct = 1
            var i = 0
            while (i < body.length) {
                val ch = body[i]
                if (inClass) {
                    if (ch == '\\') {
                        if (i + 1 >= body.length) return false
                        val next = body[i + 1]
                        if (next == 'Q' || next == 'E') return false
                        i += 2
                    } else if (ch == ']') {
                        inClass = false
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i++
                    } else {
                        i++
                    }
                    continue
                }
                when (ch) {
                    '\\' -> {
                        if (i + 1 >= body.length) return false
                        val next = body[i + 1]
                        if (next in '1'..'9' || next == 'k' || next == 'Q' || next == 'E') return false
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i += 2
                    }
                    '[' -> {
                        inClass = true
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i++
                    }
                    '(' -> {
                        if (i + 1 < body.length && body[i + 1] == '?') {
                            if (i + 2 >= body.length || body[i + 2] != ':') return false
                            i += 3
                        } else {
                            i++
                        }
                        if (groups.size > 1) groups.last().hasInnerGroup = true
                        groups.addLast(GroupState())
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                    }
                    ')' -> {
                        if (groups.size <= 1) return false
                        val popped = groups.removeLast()
                        val groupMaxUnbounded = maxOf(popped.maxBranchUnbounded, popped.currentBranchUnbounded)
                        val groupMaxCombos = maxOf(popped.maxBranchCombos, popped.currentBranchCombos)
                        if (popped.branches > 1) {
                            branchProduct *= popped.branches
                            if (branchProduct > MAX_REGEX_BRANCH_PRODUCT) return false
                        }
                        val parent = groups.last()
                        parent.currentBranchUnbounded += groupMaxUnbounded
                        if (!multiplyBranchCombos(parent, groupMaxCombos)) return false
                        if (popped.hasQuantifier) parent.hasQuantifier = true
                        if (groups.size > 1) parent.hasInnerGroup = true
                        lastAtomHasQuantifier = popped.hasQuantifier
                        lastAtomWasNestedGroup = popped.hasInnerGroup
                        lastAtomBranches = popped.branches
                        lastWasQuantifier = false
                        i++
                    }
                    '|' -> {
                        val current = groups.last()
                        current.maxBranchUnbounded = maxOf(current.maxBranchUnbounded, current.currentBranchUnbounded)
                        current.currentBranchUnbounded = 0
                        current.maxBranchCombos = maxOf(current.maxBranchCombos, current.currentBranchCombos)
                        current.currentBranchCombos = 1L
                        current.branches++
                        if (current.branches > MAX_REGEX_BRANCH_PRODUCT) return false
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i++
                    }
                    '*', '+', '?' -> {
                        if (ch == '?' && lastWasQuantifier) {
                            // Lazy modifier (`.*?`, `.+?`).
                            lastWasQuantifier = false
                            i++
                            continue
                        }
                        if (lastWasQuantifier) return false
                        val unbounded = ch == '*' || ch == '+'
                        if (lastAtomHasQuantifier || lastAtomWasNestedGroup) return false
                        if (lastAtomBranches > 1) {
                            if (unbounded) return false
                            branchProduct *= 2
                            if (branchProduct > MAX_REGEX_BRANCH_PRODUCT) return false
                        }
                        totalVariableQuantifiers++
                        if (totalVariableQuantifiers > MAX_REGEX_VARIABLE_QUANTIFIERS) return false
                        val current = groups.last()
                        if (unbounded) {
                            current.currentBranchUnbounded++
                            if (!withinBranchBudget(current)) return false
                        } else {
                            if (!multiplyBranchCombos(current, 2L)) return false
                        }
                        current.hasQuantifier = true
                        lastWasQuantifier = true
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        i++
                    }
                    '{' -> {
                        val close = body.indexOf('}', i + 1)
                        if (close > i + 1) {
                            val spec = body.substring(i + 1, close)
                            val bounds = Regex("^([0-9]{1,4})(?:,([0-9]{0,4}))?$").matchEntire(spec)
                            if (bounds != null) {
                                if (lastWasQuantifier) return false
                                val min = bounds.groupValues[1].toIntOrNull() ?: return false
                                val hasComma = spec.contains(',')
                                val maxStr = bounds.groupValues[2]
                                val max = if (!hasComma) min else if (maxStr.isEmpty()) Int.MAX_VALUE else maxStr.toIntOrNull() ?: return false
                                if (min > MAX_REGEX_REPEAT_BOUND || (max != Int.MAX_VALUE && (max > MAX_REGEX_REPEAT_BOUND || max < min))) {
                                    return false
                                }
                                if (lastAtomHasQuantifier || lastAtomWasNestedGroup) return false
                                if (lastAtomBranches > 1 && max > 1) return false
                                val current = groups.last()
                                if (max != min) {
                                    totalVariableQuantifiers++
                                    if (totalVariableQuantifiers > MAX_REGEX_VARIABLE_QUANTIFIERS) return false
                                }
                                if (max == Int.MAX_VALUE) {
                                    current.currentBranchUnbounded++
                                    if (!withinBranchBudget(current)) return false
                                } else if (max > min) {
                                    if (!multiplyBranchCombos(current, (max - min + 1).toLong())) return false
                                }
                                current.hasQuantifier = true
                                lastWasQuantifier = true
                                lastAtomHasQuantifier = false
                                lastAtomWasNestedGroup = false
                                lastAtomBranches = 1
                                i = close + 1
                                continue
                            }
                        }
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i++
                    }
                    else -> {
                        lastAtomHasQuantifier = false
                        lastAtomWasNestedGroup = false
                        lastAtomBranches = 1
                        lastWasQuantifier = false
                        i++
                    }
                }
            }
            if (inClass || groups.size != 1) return false
            val root = groups.last()
            if (root.branches > 1 && branchProduct * root.branches > MAX_REGEX_BRANCH_PRODUCT) return false
            return true
        }

        private data class ParsedUrl(val scheme: String, val host: String, val port: Int, val pathAndQuery: String)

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
            val scheme = authorityUri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = authorityUri.host?.lowercase(Locale.ROOT) ?: return null
            val port = if (authorityUri.port != -1) authorityUri.port else if (scheme == "https") 443 else 80
            val rest = withoutFragment.substring(authorityEnd)
            val pathAndQuery = when {
                rest.isEmpty() -> "/"
                rest.startsWith("?") -> "/$rest"
                else -> rest
            }
            return ParsedUrl(scheme, host, port, pathAndQuery)
        }

        private data class MatchRule(val scheme: String, val host: String, val port: Int?, val path: String) {
            fun matches(url: ParsedUrl): Boolean {
                if (scheme != "*" && !scheme.equals(url.scheme, true)) return false
                val actual = url.host
                if (host != "*" && host != actual &&
                    !(host.startsWith("*.") && (actual == host.drop(2) || actual.endsWith(host.drop(1))))
                ) return false
                if (port != null && url.port != port) return false
                return glob(path, url.pathAndQuery)
            }
        }

        private fun compilePattern(pattern: String): MatchRule? {
            if (pattern == "<all_urls>") return MatchRule("*", "*", null, "*")
            val match = PATTERN.matchEntire(pattern) ?: return null
            val portStr = match.groupValues[3]
            val port = if (portStr.isEmpty() || portStr == "*") null else portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return MatchRule(match.groupValues[1], match.groupValues[2].lowercase(Locale.ROOT), port, match.groupValues[4])
        }

        private class RegexBudgetExceeded : RuntimeException()

        /** Caps total character reads during regex evaluation so `matchesUrl` can never stall Main. */
        private class BudgetedCharSequence(
            private val delegate: CharSequence,
            private val limit: Int = MAX_REGEX_CHAR_READS,
            private val reads: IntArray = IntArray(1),
        ) : CharSequence {
            override val length: Int get() = delegate.length
            override fun get(index: Int): Char {
                if (++reads[0] > limit) throw RegexBudgetExceeded()
                return delegate[index]
            }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                BudgetedCharSequence(delegate.subSequence(startIndex, endIndex), limit, reads)
            override fun toString(): String = delegate.toString()
        }

        private sealed interface IncludeRule {
            fun matches(url: String, parsed: ParsedUrl): Boolean
        }

        private class RegexInclude(private val compiled: Pattern) : IncludeRule {
            override fun matches(url: String, parsed: ParsedUrl): Boolean = try {
                compiled.matcher(BudgetedCharSequence(url)).find()
            } catch (_: RegexBudgetExceeded) {
                false
            }
        }

        /**
         * Structural `.tld` matcher: `.tld` is only treated as magic when it sits at the exact end
         * of the host component (before `/`, `:`, `?`, `#`, or end of pattern). Matching host and
         * path separately prevents origin spoofing like `https://google.com.evil.com/` or
         * `https://evil.com/x/.google.com/`.
         */
        private data class MagicTldInclude(
            val schemePattern: String,
            val hostPrefix: String,
            val portPattern: String?,
            val pathPattern: String,
        ) : IncludeRule {
            override fun matches(url: String, parsed: ParsedUrl): Boolean {
                if (!glob(schemePattern, parsed.scheme)) return false
                val cleanHost = parsed.host.trimEnd('.')
                val tld = tldForHost(cleanHost) ?: return false
                val expectedHost = "$hostPrefix.$tld"
                if (!glob(expectedHost, cleanHost)) return false
                if (portPattern != null && portPattern != "*" && portPattern != parsed.port.toString()) return false
                return glob(pathPattern, parsed.pathAndQuery)
            }
        }

        private class GlobInclude(private val pattern: String) : IncludeRule {
            override fun matches(url: String, parsed: ParsedUrl): Boolean = glob(pattern, url)
        }

        private fun compileInclude(pattern: String): IncludeRule {
            if (pattern.startsWith('/')) {
                val compiled = parseSafeRegex(pattern)
                if (compiled != null) return RegexInclude(compiled)
            }
            parseMagicTldPattern(pattern)?.let { return it }
            return GlobInclude(pattern)
        }

        private fun parseMagicTldPattern(pattern: String): MagicTldInclude? {
            val schemeEnd = pattern.indexOf("://")
            if (schemeEnd <= 0) return null
            val schemePattern = pattern.substring(0, schemeEnd).lowercase(Locale.ROOT)
            val authorityStart = schemeEnd + 3
            val authorityEnd = pattern.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
                .let { if (it < 0) pattern.length else it }
            val authority = pattern.substring(authorityStart, authorityEnd)
            if (authority.contains('@')) return null
            val colon = authority.indexOf(':')
            val hostPart = (if (colon >= 0) authority.substring(0, colon) else authority).lowercase(Locale.ROOT)
            val portPart = if (colon >= 0) authority.substring(colon + 1) else null
            // Magic `.tld` must terminate the host component cleanly (never `.tld*` or `.tld.evil`).
            if (!hostPart.endsWith(".tld") || hostPart.length <= 4) return null
            val hostPrefix = hostPart.removeSuffix(".tld")
            val rest = pattern.substring(authorityEnd)
            val pathPattern = when {
                rest.isEmpty() -> "/*"
                rest.startsWith("?") -> "/$rest"
                else -> rest
            }
            return MagicTldInclude(schemePattern, hostPrefix, portPart, pathPattern)
        }

        internal fun tldForHost(host: String): String? {
            val clean = host.trimEnd('.').lowercase(Locale.ROOT)
            if (clean.isEmpty() || clean.startsWith('[')) return null
            val labels = clean.split('.')
            if (labels.size < 2 || labels.any { it.isEmpty() }) return null
            val last = labels.last()
            if (last.all { it.isDigit() }) return null
            return if (labels.size >= 3 && last.length == 2 && labels[labels.size - 2] in COMMON_SECOND_LEVEL_DOMAINS) {
                "${labels[labels.size - 2]}.$last"
            } else {
                last
            }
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
