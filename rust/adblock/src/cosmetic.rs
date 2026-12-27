//! Indexed, bounded element-hiding rules. The network and cosmetic engines share a
//! native lifetime, so Kotlin no longer parses or retains a second rule object graph.
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex};

const MAX_SELECTOR_BYTES: usize = 8_192;
const MAX_STYLE_BYTES: usize = 512;
// Shared across subscriptions, like the network rule cap. Short selectors must not
// expand a byte-bounded subscription snapshot into millions of retained entries.
const MAX_RULES: usize = 200_000;
const MAX_SCRIPTLET_RULES: usize = 20_000;
const MAX_PROCEDURAL_RULES: usize = 10_000;
const MAX_SCRIPTLETS_PER_PAGE: usize = 64;
const MAX_PROCEDURAL_PER_PAGE: usize = 32;
pub(crate) const MAX_COSMETIC_URL_BYTES: usize = 8_192;
const MAX_CSS_BYTES: usize = 2 * 1024 * 1024;
const MAX_CACHE_BYTES: usize = 8 * 1024 * 1024;
const MAX_CACHE_HOSTS: usize = 32;

#[derive(Debug)]
struct Entry {
    exclude: Vec<String>,
    selector: usize,
    style: Option<usize>,
    exception: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct ScriptletSpec {
    name: &'static str,
    args: Vec<String>,
}

#[derive(Debug)]
struct ScriptletEntry {
    exclude: Vec<String>,
    spec: ScriptletSpec,
    exception: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct ProceduralSpec {
    selector: String,
    text: String,
}

#[derive(Debug)]
struct ProceduralEntry {
    exclude: Vec<String>,
    spec: ProceduralSpec,
    exception: bool,
}

#[derive(Default)]
struct Cache {
    entries: VecDeque<(String, Arc<str>)>,
    bytes: usize,
}

#[derive(Default)]
pub struct CosmeticMatcher {
    entries: Vec<Entry>,
    selectors: Vec<Arc<str>>,
    selector_ids: HashMap<Arc<str>, usize>,
    styles: Vec<Arc<str>>,
    style_ids: HashMap<Arc<str>, usize>,
    generic: Vec<usize>,
    domains: HashMap<String, Vec<usize>>,
    scriptlets: Vec<ScriptletEntry>,
    scriptlet_domains: HashMap<String, Vec<usize>>,
    procedural: Vec<ProceduralEntry>,
    procedural_domains: HashMap<String, Vec<usize>>,
    cache: Mutex<Cache>,
}

impl CosmeticMatcher {
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns valid rules refused because the combined subscriptions reached capacity.
    pub fn load(&mut self, text: &str) -> usize {
        let mut refused = 0;
        for line in crate::filter_lines(text).map(str::trim) {
            if line.starts_with('!') || line.len() > 16 * 1024 {
                continue;
            }
            let Some(marker) = line.find('#') else {
                continue;
            };
            let (domains, tail) = line.split_at(marker);
            let (selector, exception, is_extended) = if let Some(value) = tail.strip_prefix("#@#") {
                (value, true, false)
            } else if let Some(value) = tail.strip_prefix("##") {
                (value, false, false)
            } else if let Some(value) = tail.strip_prefix("#@?#") {
                (value, true, true)
            } else if let Some(value) = tail.strip_prefix("#?#") {
                (value, false, true)
            } else {
                continue;
            };
            let selector = selector.trim();
            if selector.is_empty()
                || selector.starts_with('^')
                || selector.contains("/*")
                || selector.ends_with('\\')
                || selector.len() > MAX_SELECTOR_BYTES
                || selector.chars().count() > 2_048
                || selector.chars().any(|c| c.is_control())
            {
                continue;
            }
            let raw_domains: Vec<&str> = domains.split(',').filter(|s| !s.is_empty()).collect();
            let mut normalized_domains: Vec<(bool, String)> = Vec::with_capacity(raw_domains.len());
            let mut valid_domains = true;
            for raw in raw_domains {
                let (neg, host) = match raw.strip_prefix('~') {
                    Some(rest) => (true, rest),
                    None => (false, raw),
                };
                if host.is_empty() {
                    valid_domains = false;
                    break;
                }
                let canonical = if host.is_ascii() {
                    let lower = host.to_ascii_lowercase();
                    if !lower
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
                    {
                        valid_domains = false;
                        break;
                    }
                    lower
                } else {
                    match site_identity::canonical_host(host) {
                        Some(name) => name.into_owned(),
                        None => {
                            valid_domains = false;
                            break;
                        }
                    }
                };
                normalized_domains.push((neg, canonical));
            }
            if !valid_domains {
                continue;
            }
            let mut include: Vec<String> = normalized_domains
                .iter()
                .filter(|(neg, _)| !neg)
                .map(|(_, host)| host.clone())
                .collect();
            include.sort_unstable();
            include.dedup();
            let exclude: Vec<String> = normalized_domains
                .into_iter()
                .filter(|(neg, _)| *neg)
                .map(|(_, host)| host)
                .collect();

            // 1. Safe built-in scriptlets (`example.com##+js(...)`, domain-scoped only).
            if !is_extended {
                if let Some(rest) = selector.strip_prefix("+js(") {
                    if include.is_empty() {
                        continue;
                    }
                    let Some(spec) = parse_scriptlet(rest) else {
                        continue;
                    };
                    if self.scriptlets.len() >= MAX_SCRIPTLET_RULES {
                        refused += 1;
                        continue;
                    }
                    let index = self.scriptlets.len();
                    self.scriptlets.push(ScriptletEntry {
                        exclude,
                        spec,
                        exception,
                    });
                    for domain in include {
                        self.scriptlet_domains
                            .entry(domain)
                            .or_default()
                            .push(index);
                    }
                    continue;
                }
            }

            // 2. Domain-scoped literal `:has-text(...)` procedural hiding (`##` or `#?#`).
            if selector.contains(":has-text(") {
                if include.is_empty() {
                    continue;
                }
                let Some(spec) = parse_has_text(selector) else {
                    continue;
                };
                if self.procedural.len() >= MAX_PROCEDURAL_RULES {
                    refused += 1;
                    continue;
                }
                let index = self.procedural.len();
                self.procedural.push(ProceduralEntry {
                    exclude,
                    spec,
                    exception,
                });
                for domain in include {
                    self.procedural_domains
                        .entry(domain)
                        .or_default()
                        .push(index);
                }
                continue;
            }

            // 3. `:style(...)` custom CSS declarations and native CSS selectors (including `:has(...)`).
            // Extended `#?#` / `#@?#` syntax must be domain-scoped and carry `:style(` or native `:has(`.
            if is_extended && include.is_empty() {
                continue;
            }
            let (base_selector, custom_style) = if selector.contains(":style(") {
                let Some((sel, decl)) = parse_style_rule(selector) else {
                    continue;
                };
                (sel, Some(decl))
            } else {
                if is_extended && !selector.to_ascii_lowercase().contains(":has(") {
                    continue;
                }
                (selector, None)
            };

            if base_selector.is_empty()
                || base_selector
                    .chars()
                    .any(|c| c.is_control() || "{}@".contains(c))
                || !is_balanced_selector(base_selector)
                || has_unsupported_cosmetic_pseudo(base_selector)
            {
                continue;
            }
            if self.entries.len() >= MAX_RULES {
                refused += 1;
                continue;
            }
            let index = self.entries.len();
            // Intern once while loading. Queries mark integer IDs instead of hashing
            // every long generic CSS selector again for each newly visited host.
            let selector_id = match self.selector_ids.get(base_selector) {
                Some(&id) => id,
                None => {
                    let id = self.selectors.len();
                    let text: Arc<str> = base_selector.into();
                    self.selectors.push(Arc::clone(&text));
                    self.selector_ids.insert(text, id);
                    id
                }
            };
            let style_id = custom_style.map(|decl| match self.style_ids.get(decl) {
                Some(&id) => id,
                None => {
                    let id = self.styles.len();
                    let text: Arc<str> = decl.into();
                    self.styles.push(Arc::clone(&text));
                    self.style_ids.insert(text, id);
                    id
                }
            });
            self.entries.push(Entry {
                exclude,
                selector: selector_id,
                style: style_id,
                exception,
            });
            if include.is_empty() {
                self.generic.push(index);
            } else {
                for domain in include {
                    self.domains.entry(domain).or_default().push(index);
                }
            }
        }
        *self
            .cache
            .get_mut()
            .unwrap_or_else(|error| error.into_inner()) = Cache::default();
        refused
    }

    pub fn rule_count(&self) -> usize {
        self.entries.len() + self.scriptlets.len() + self.procedural.len()
    }

    /// Host input is validated here; a malformed or non-web URL never receives CSS.
    /// Only the host affects selection, so paths and queries cannot fill the cache.
    pub fn css_for(&self, url: &str) -> Arc<str> {
        self.css_for_policy(url, false, false)
    }

    /// [elemhide] suppresses every selector; [generichide] keeps only domain-scoped rules.
    /// Policy variants bypass the host cache because the cache key intentionally ignores them.
    pub fn css_for_policy(&self, url: &str, elemhide: bool, generichide: bool) -> Arc<str> {
        if elemhide {
            return Arc::from("");
        }
        if url.len() > MAX_COSMETIC_URL_BYTES
            || url.chars().any(|c| c.is_control() || c.is_whitespace())
        {
            return Arc::from("");
        }
        let lower = url.to_ascii_lowercase();
        let Some(raw_host) = crate::matcher::extract_host(&lower).filter(|h| !h.is_empty()) else {
            return Arc::from("");
        };
        let host_cow = if raw_host.is_ascii() {
            std::borrow::Cow::Borrowed(raw_host)
        } else {
            match site_identity::canonical_host(raw_host) {
                Some(canonical) => canonical,
                None => return Arc::from(""),
            }
        };
        let host = host_cow.as_ref();
        if generichide {
            return self.select(host, false).into();
        }
        {
            let mut cache = self.cache.lock().unwrap_or_else(|error| error.into_inner());
            if let Some(index) = cache.entries.iter().position(|(key, _)| key == host) {
                if let Some(entry) = cache.entries.remove(index) {
                    let css = Arc::clone(&entry.1);
                    cache.entries.push_front(entry);
                    return css;
                }
            }
        }
        let css: Arc<str> = self.select(host, true).into();
        let mut cache = self.cache.lock().unwrap_or_else(|error| error.into_inner());
        // Concurrent readers can select the same new host. Keep one cache entry.
        if !cache.entries.iter().any(|(key, _)| key == host) {
            while cache.entries.len() >= MAX_CACHE_HOSTS
                || cache.bytes + css.len() > MAX_CACHE_BYTES
            {
                let Some((_, old)) = cache.entries.pop_back() else {
                    break;
                };
                cache.bytes -= old.len();
            }
            cache.bytes += css.len();
            cache
                .entries
                .push_front((host.to_owned(), Arc::clone(&css)));
        }
        css
    }

    fn candidates(&self, host: &str) -> Vec<usize> {
        let mut selected = self.generic.clone();
        let mut suffix = host;
        loop {
            if let Some(indices) = self.domains.get(suffix) {
                selected.extend_from_slice(indices);
            }
            let Some(dot) = suffix.find('.') else { break };
            suffix = &suffix[dot + 1..];
        }
        selected
    }

    fn select(&self, host: &str, include_generic: bool) -> String {
        let mut selected = if include_generic {
            self.candidates(host)
        } else {
            // Generic hiding rules are suppressed by `$generichide`, but generic exceptions
            // (`#@#.ad`) must survive to suppress domain-scoped hiding rules. Excluding the whole
            // generic bucket made generic whitelists ineffective exactly when a site needed them.
            let mut selected = Vec::new();
            for &index in &self.generic {
                if self.entries[index].exception {
                    selected.push(index);
                }
            }
            let mut suffix = host;
            loop {
                if let Some(indices) = self.domains.get(suffix) {
                    selected.extend_from_slice(indices);
                }
                let Some(dot) = suffix.find('.') else { break };
                suffix = &suffix[dot + 1..];
            }
            selected
        };
        selected.retain(|&i| {
            self.entries[i]
                .exclude
                .iter()
                .all(|d| !matches_domain(host, d))
        });
        selected.sort_unstable();
        selected.dedup();
        let mut suppressed_hide = vec![0u64; self.selectors.len().div_ceil(64)];
        let mut suppressed_styles: std::collections::HashSet<(usize, usize)> =
            std::collections::HashSet::new();
        for &index in &selected {
            let entry = &self.entries[index];
            if entry.exception {
                match entry.style {
                    None => suppressed_hide[entry.selector / 64] |= 1 << (entry.selector % 64),
                    Some(style_id) => {
                        suppressed_styles.insert((entry.selector, style_id));
                    }
                }
            }
        }
        let mut css = String::new();
        for index in selected {
            let entry = &self.entries[index];
            if entry.exception {
                continue;
            }
            let selector = &*self.selectors[entry.selector];
            match entry.style {
                None => {
                    if suppressed_hide[entry.selector / 64] & (1 << (entry.selector % 64)) != 0 {
                        continue;
                    }
                    suppressed_hide[entry.selector / 64] |= 1 << (entry.selector % 64);
                    const DECLARATION: &str = "{display:none!important;}";
                    if css.len() + selector.len() + DECLARATION.len() + 1 > MAX_CSS_BYTES {
                        break;
                    }
                    if !css.is_empty() {
                        css.push('\n');
                    }
                    css.push_str(selector);
                    css.push_str(DECLARATION);
                }
                Some(style_id) => {
                    if !suppressed_styles.insert((entry.selector, style_id)) {
                        continue;
                    }
                    let decl = &*self.styles[style_id];
                    if css.len() + selector.len() + decl.len() + 3 > MAX_CSS_BYTES {
                        break;
                    }
                    if !css.is_empty() {
                        css.push('\n');
                    }
                    css.push_str(selector);
                    css.push('{');
                    css.push_str(decl);
                    css.push('}');
                }
            }
        }
        css
    }

    pub fn scriptlets_json(&self, url: &str, disabled: bool) -> String {
        if disabled || self.scriptlets.is_empty() {
            return String::new();
        }
        let Some(host) = extract_canonical_host(url) else {
            return String::new();
        };
        let mut selected = Vec::new();
        let mut suffix = host.as_str();
        loop {
            if let Some(indices) = self.scriptlet_domains.get(suffix) {
                selected.extend_from_slice(indices);
            }
            let Some(dot) = suffix.find('.') else { break };
            suffix = &suffix[dot + 1..];
        }
        selected.retain(|&i| {
            self.scriptlets[i]
                .exclude
                .iter()
                .all(|d| !matches_domain(&host, d))
        });
        selected.sort_unstable();
        selected.dedup();
        let mut suppressed: std::collections::HashSet<&ScriptletSpec> =
            std::collections::HashSet::new();
        for &i in &selected {
            if self.scriptlets[i].exception {
                suppressed.insert(&self.scriptlets[i].spec);
            }
        }
        let mut out = String::new();
        let mut count = 0;
        for i in selected {
            let entry = &self.scriptlets[i];
            if entry.exception || !suppressed.insert(&entry.spec) {
                continue;
            }
            if count >= MAX_SCRIPTLETS_PER_PAGE {
                break;
            }
            if out.is_empty() {
                out.push('[');
            } else {
                out.push(',');
            }
            out.push_str("{\"name\":");
            push_json_string(&mut out, entry.spec.name);
            out.push_str(",\"args\":[");
            for (idx, arg) in entry.spec.args.iter().enumerate() {
                if idx > 0 {
                    out.push(',');
                }
                push_json_string(&mut out, arg);
            }
            out.push_str("]}");
            count += 1;
        }
        if !out.is_empty() {
            out.push(']');
        }
        out
    }

    pub fn procedural_json(&self, url: &str, disabled: bool) -> String {
        if disabled || self.procedural.is_empty() {
            return String::new();
        }
        let Some(host) = extract_canonical_host(url) else {
            return String::new();
        };
        let mut selected = Vec::new();
        let mut suffix = host.as_str();
        loop {
            if let Some(indices) = self.procedural_domains.get(suffix) {
                selected.extend_from_slice(indices);
            }
            let Some(dot) = suffix.find('.') else { break };
            suffix = &suffix[dot + 1..];
        }
        selected.retain(|&i| {
            self.procedural[i]
                .exclude
                .iter()
                .all(|d| !matches_domain(&host, d))
        });
        selected.sort_unstable();
        selected.dedup();
        let mut suppressed: std::collections::HashSet<&ProceduralSpec> =
            std::collections::HashSet::new();
        for &i in &selected {
            if self.procedural[i].exception {
                suppressed.insert(&self.procedural[i].spec);
            }
        }
        let mut out = String::new();
        let mut count = 0;
        for i in selected {
            let entry = &self.procedural[i];
            if entry.exception || !suppressed.insert(&entry.spec) {
                continue;
            }
            if count >= MAX_PROCEDURAL_PER_PAGE {
                break;
            }
            if out.is_empty() {
                out.push('[');
            } else {
                out.push(',');
            }
            out.push_str("{\"selector\":");
            push_json_string(&mut out, &entry.spec.selector);
            out.push_str(",\"text\":");
            push_json_string(&mut out, &entry.spec.text);
            out.push('}');
            count += 1;
        }
        if !out.is_empty() {
            out.push(']');
        }
        out
    }
}

fn extract_canonical_host(url: &str) -> Option<String> {
    if url.len() > MAX_COSMETIC_URL_BYTES
        || url.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return None;
    }
    let lower = url.to_ascii_lowercase();
    let raw_host = crate::matcher::extract_host(&lower).filter(|h| !h.is_empty())?;
    if raw_host.is_ascii() {
        Some(raw_host.to_owned())
    } else {
        site_identity::canonical_host(raw_host).map(|c| c.into_owned())
    }
}

fn push_json_string(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if c.is_control() => {
                use std::fmt::Write;
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

fn parse_style_rule(selector: &str) -> Option<(&str, &str)> {
    let idx = selector.rfind(":style(")?;
    if !selector.ends_with(')') {
        return None;
    }
    let base = selector[..idx].trim();
    let decl = selector[idx + ":style(".len()..selector.len() - 1].trim();
    if base.is_empty() || decl.is_empty() || decl.len() > MAX_STYLE_BYTES {
        return None;
    }
    let lower = decl.to_ascii_lowercase();
    if decl.contains("/*")
        || decl.contains('\\')
        || decl.chars().any(|c| c.is_control() || "{}@".contains(c))
        || lower.contains("url(")
        || lower.contains("image-set(")
        || lower.contains("src(")
        || lower.contains("cross-fade(")
        || lower.contains("://")
        || lower.contains("data:")
        || lower.contains("expression(")
        || lower.contains("-moz-binding")
        || lower.contains("behavior")
        || !is_balanced_style_declaration(decl)
    {
        return None;
    }
    Some((base, decl))
}

fn is_balanced_style_declaration(decl: &str) -> bool {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut escaped = false;
    for ch in decl.chars() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(q) = quote {
            if ch == q {
                quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => quote = Some(ch),
            '(' => depth += 1,
            ')' => {
                depth -= 1;
                if depth < 0 {
                    return false;
                }
            }
            _ => {}
        }
    }
    !escaped && quote.is_none() && depth == 0
}

fn has_unsupported_cosmetic_pseudo(selector: &str) -> bool {
    if !selector.contains(':') && !selector.contains('+') {
        return false;
    }
    let lower = selector.to_ascii_lowercase();
    [
        "+js(",
        ":has-text(",
        ":matches-css",
        ":matches-attr(",
        ":matches-path(",
        ":watch-attr(",
        ":min-text-length(",
        ":contains(",
        ":upward(",
        ":nth-ancestor(",
        ":xpath(",
        ":remove(",
        ":style(",
        ":-abp-",
    ]
    .iter()
    .any(|unsupported| lower.contains(unsupported))
}

fn parse_has_text(selector: &str) -> Option<ProceduralSpec> {
    let idx = selector.rfind(":has-text(")?;
    if !selector.ends_with(')') {
        return None;
    }
    let base = selector[..idx].trim();
    let raw_needle = &selector[idx + ":has-text(".len()..selector.len() - 1];
    if base.is_empty()
        || base == "*"
        || raw_needle.trim().is_empty()
        || raw_needle.len() > 128
        || raw_needle.trim_start().starts_with('/')
        || base.chars().any(|c| c.is_control() || "{}@".contains(c))
        || !is_balanced_selector(base)
        || has_unsupported_cosmetic_pseudo(base)
    {
        return None;
    }
    let text = unescape_has_text(raw_needle)?;
    Some(ProceduralSpec {
        selector: base.to_owned(),
        text,
    })
}

fn unescape_has_text(text: &str) -> Option<String> {
    let mut out = String::with_capacity(text.len());
    let mut escaped = false;
    for ch in text.chars() {
        if escaped {
            match ch {
                '(' | ')' | '\\' => out.push(ch),
                other => {
                    out.push('\\');
                    out.push(other);
                }
            }
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if ch == ')' {
            return None;
        }
        out.push(ch);
    }
    if escaped {
        return None;
    }
    Some(out)
}

fn is_forbidden_js_segment(seg: &str) -> bool {
    matches!(seg, "__proto__" | "prototype" | "constructor")
}

fn is_valid_js_prop_path(path: &str) -> bool {
    if path.is_empty() || path.len() > 128 || path.starts_with('.') || path.ends_with('.') {
        return false;
    }
    path.split('.').all(|seg| {
        !seg.is_empty()
            && !is_forbidden_js_segment(seg)
            && seg.bytes().enumerate().all(|(i, b)| match b {
                b'a'..=b'z' | b'A'..=b'Z' | b'_' | b'$' => true,
                b'0'..=b'9' => i > 0,
                _ => false,
            })
    })
}

fn parse_scriptlet(rest_after_open: &str) -> Option<ScriptletSpec> {
    let inner = rest_after_open.strip_suffix(')')?.trim();
    if inner.is_empty() || inner.len() > 512 {
        return None;
    }
    let mut parts: Vec<String> = Vec::new();
    let mut cur = String::new();
    let mut escaped = false;
    for ch in inner.chars() {
        if escaped {
            cur.push(ch);
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if ch == ',' {
            parts.push(cur.trim().to_owned());
            cur.clear();
        } else {
            cur.push(ch);
        }
    }
    if escaped {
        return None;
    }
    parts.push(cur.trim().to_owned());
    let raw_name = parts.first()?.trim().trim_end_matches(".js");
    let args = parts[1..].to_vec();
    match raw_name {
        "abort-on-property-read" | "aopr" => {
            if args.len() != 1 || !is_valid_js_prop_path(&args[0]) {
                return None;
            }
            Some(ScriptletSpec {
                name: "abort-on-property-read",
                args,
            })
        }
        "abort-on-property-write" | "aopw" => {
            if args.len() != 1 || !is_valid_js_prop_path(&args[0]) {
                return None;
            }
            Some(ScriptletSpec {
                name: "abort-on-property-write",
                args,
            })
        }
        "set-constant" | "set" => {
            if args.len() != 2 || !is_valid_js_prop_path(&args[0]) {
                return None;
            }
            let val = args[1].as_str();
            let valid_val = matches!(
                val,
                "true"
                    | "false"
                    | "undefined"
                    | "null"
                    | "noopFunc"
                    | "trueFunc"
                    | "falseFunc"
                    | "emptyObj"
                    | "emptyArr"
                    | "''"
            ) || val
                .parse::<i32>()
                .is_ok_and(|n| (-32768..=32767).contains(&n));
            if !valid_val {
                return None;
            }
            Some(ScriptletSpec {
                name: "set-constant",
                args,
            })
        }
        "no-setTimeout-if" | "nostif" | "no-setInterval-if" | "nosiif" => {
            if args.is_empty() || args.len() > 2 || args[0].is_empty() || args[0].len() > 128 {
                return None;
            }
            if args[0].starts_with('/') {
                return None;
            }
            if args.len() == 2
                && !args[1].is_empty()
                && !args[1].parse::<u32>().is_ok_and(|d| d <= 600_000)
            {
                return None;
            }
            let canonical = if raw_name == "no-setInterval-if" || raw_name == "nosiif" {
                "no-setInterval-if"
            } else {
                "no-setTimeout-if"
            };
            Some(ScriptletSpec {
                name: canonical,
                args,
            })
        }
        "json-prune" => {
            if args.len() != 1 || args[0].is_empty() || args[0].len() > 256 {
                return None;
            }
            let paths: Vec<&str> = args[0].split_whitespace().collect();
            if paths.is_empty() || paths.len() > 8 {
                return None;
            }
            if !paths.iter().all(|p| {
                !p.is_empty()
                    && p.len() <= 128
                    && p.split('.')
                        .all(|seg| !seg.is_empty() && !is_forbidden_js_segment(seg))
                    && p.bytes().all(|b| {
                        b.is_ascii_alphanumeric() || matches!(b, b'_' | b'$' | b'.' | b'-')
                    })
            }) {
                return None;
            }
            Some(ScriptletSpec {
                name: "json-prune",
                args: vec![paths.join(" ")],
            })
        }
        _ => None,
    }
}

/// Reject unbalanced quotes, brackets, parentheses, or unquoted semicolons so one
/// malformed selector cannot swallow `{display:none!important;}` and corrupt later rules.
fn is_balanced_selector(selector: &str) -> bool {
    let mut stack: Vec<char> = Vec::new();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    for ch in selector.chars() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(q) = quote {
            if ch == q {
                quote = None;
            }
            continue;
        }
        match ch {
            '"' | '\'' => quote = Some(ch),
            '(' => stack.push(')'),
            '[' => stack.push(']'),
            ')' | ']' => {
                if stack.pop() != Some(ch) {
                    return false;
                }
            }
            ';' => return false,
            _ => {}
        }
    }
    !escaped && quote.is_none() && stack.is_empty()
}

fn matches_domain(host: &str, domain: &str) -> bool {
    host == domain
        || host
            .strip_suffix(domain)
            .is_some_and(|prefix| prefix.ends_with('.'))
}

#[cfg(test)]
mod tests {
    #[test]
    fn combined_lists_report_capacity_refusals_and_keep_loaded_exceptions() {
        let mut matcher = super::CosmeticMatcher::new();
        assert_eq!(matcher.load("##.ad\nexample.com#@#.ad"), 0);
        let rules = "##.ad\n".repeat(super::MAX_RULES - 3);
        assert_eq!(matcher.load(&rules), 0);
        assert_eq!(
            matcher.load("##.last\n##.overflow\n! comment\n##:has-text(unsupported)"),
            1
        );
        assert_eq!(matcher.rule_count(), super::MAX_RULES);
        assert_eq!(matcher.load("##.another"), 1);
        assert_eq!(matcher.rule_count(), super::MAX_RULES);
        let css = matcher.css_for("https://example.com/");
        assert!(!css.contains(".ad"));
        assert!(css.contains(".last"));
        assert!(!css.contains(".overflow"));
        assert!(matcher.css_for("https://other.com/").contains(".ad"));
    }
    use super::*;

    fn matcher(lists: &[&str]) -> CosmeticMatcher {
        let mut result = CosmeticMatcher::new();
        for list in lists {
            result.load(list);
        }
        result
    }

    #[test]
    fn domain_exceptions_override_generic_and_domain_hiding() {
        let m = matcher(&["##.advert\nexample.com##.sponsor\nexample.com#@#.advert"]);
        assert_eq!(
            &*m.css_for("https://sub.example.com/news"),
            ".sponsor{display:none!important;}"
        );
        assert!(m.css_for("https://other.test/").contains(".advert"));
        assert!(!m.css_for("https://notexample.com/").contains(".sponsor"));
    }

    #[test]
    fn invalid_selectors_cannot_swallow_the_next_rule() {
        let m = matcher(&[r"##.open/*
##^script
##.slash\
##.ok"]);
        assert_eq!(
            &*m.css_for("https://news.example/"),
            ".ok{display:none!important;}"
        );
    }

    #[test]
    fn generichide_keeps_generic_exceptions() {
        let m = matcher(&["example.com##.ad\n#@#.ad"]);
        assert!(m.css_for("https://example.com/news").is_empty());
        assert!(m
            .css_for_policy("https://example.com/news", false, true)
            .is_empty());
    }

    #[test]
    fn page_policies_suppress_generic_or_all_selectors() {
        let m = matcher(&["##.generic\nexample.com##.specific"]);
        let generic_only = m.css_for_policy("https://example.com/news", false, true);
        assert!(generic_only.contains(".specific"));
        assert!(!generic_only.contains(".generic"));
        assert!(m
            .css_for_policy("https://example.com/news", true, false)
            .is_empty());
        assert!(m.css_for("https://example.com/news").contains(".generic"));
    }

    #[test]
    fn exclusions_invalid_domains_and_unsupported_syntax() {
        let m = matcher(&["~private.test##.ad\nexample.com,~safe.example.com##.extra\nbad*host##.invalid\n##+js(alert)\n##div:has-text(ad)\n##.x{color:red}"]);
        assert_eq!(m.rule_count(), 2);
        assert!(!m.css_for("https://private.test/").contains(".ad"));
        assert!(m.css_for("https://example.com/").contains(".extra"));
        assert!(!m.css_for("https://safe.example.com/").contains(".extra"));
    }

    #[test]
    fn cross_list_exceptions_duplicates_case_and_cache_invalidation() {
        let mut m = matcher(&["##.ad\n##.ad\nsite.test,sub.site.test##.local"]);
        assert!(m.css_for("HTTPS://SITE.TEST/a").contains(".ad"));
        m.load("site.test#@#.ad");
        assert_eq!(
            &*m.css_for("https://sub.site.test/b"),
            ".local{display:none!important;}"
        );
        assert_eq!(
            &*m.css_for("https://other.test/"),
            ".ad{display:none!important;}"
        );
        assert!(m.css_for("file://site.test/a").is_empty());
        assert!(m.css_for("https://").is_empty());
    }

    #[test]
    fn invalid_root_dots_and_bracketed_hosts_never_receive_css() {
        let m = matcher(&["##.generic\nexample.org##.local"]);
        for host in [
            "example.org..",
            "example.org。.",
            "example.org.。",
            "[127.0.0.1]",
            "[bad]",
        ] {
            assert!(m.css_for(&format!("https://{host}/")).is_empty(), "{host}");
        }
        for host in ["example.org.", "example.org。", "[::1]"] {
            assert!(
                m.css_for(&format!("https://{host}/")).contains(".generic"),
                "{host}"
            );
        }
    }

    #[test]
    fn indexed_domain_selection_and_cache_are_bounded() {
        let mut m = CosmeticMatcher::new();
        for i in 0..200 {
            m.load(&format!("site{i}.test,sub.site{i}.test##.item{i}\n~private.test##.generic{i}\nsite{i}.test#@#.generic{i}"));
        }
        for i in 0..200 {
            let host = format!("sub.site{i}.test");
            let css = m.css_for(&format!("https://{host}/"));
            assert!(css.contains(&format!(".item{i}{{")));
            assert!(!css.contains(&format!(".generic{i}{{")));
            assert_eq!(css.lines().count(), 200);
        }
        let cache = m.cache.lock().unwrap();
        assert!(cache.entries.len() <= MAX_CACHE_HOSTS && cache.bytes <= MAX_CACHE_BYTES);
    }

    #[test]
    fn unbalanced_selectors_and_semicolons_cannot_corrupt_coexisting_rules() {
        let m = matcher(&["##.ad[href=\"unclosed\n\
             ##.ad(unclosed\n\
             ##.ad]extra\n\
             ##.ad;body\n\
             ##.valid[data-x=\"a;b(c)\"]\n\
             ##.survivor"]);
        let css = m.css_for("https://example.com/");
        assert!(css.contains(".valid[data-x=\"a;b(c)\"]{display:none!important;}"));
        assert!(css.contains(".survivor{display:none!important;}"));
        assert!(!css.contains("unclosed"));
        assert!(!css.contains("extra"));
        assert!(!css.contains(".ad;body"));
    }

    #[test]
    fn idn_domain_scopes_and_urls_match_consistently() {
        let m = matcher(&["例子.测试##.cn-ad\n~例外.测试##.global-ad"]);
        assert!(m.css_for("https://例子.测试/page").contains(".cn-ad"));
        assert!(m
            .css_for("https://xn--fsqu00a.xn--0zwm56d/page")
            .contains(".cn-ad"));
        assert!(!m.css_for("https://例外.测试/").contains(".global-ad"));
        assert!(!m
            .css_for("https://xn--fsq95u.xn--0zwm56d/")
            .contains(".global-ad"));
        assert!(m.css_for("https://example.com/").contains(".global-ad"));
    }

    #[test]
    fn style_rules_apply_override_and_reject_unsafe_declarations() {
        let m = matcher(&["example.com##body:style(overflow: auto !important)\n\
             example.com##.overlay:style(background: url(https://evil.test/x.png))\n\
             example.com##.esc:style(background: u\\rl(https://evil.test/x.png))\n\
             example.com##.imgset:style(background-image: image-set(\"https://evil.test/x.png\" 1x))\n\
             example.com##.expr:style(width: expression(alert(1)))\n\
             sub.example.com#@#body:style(overflow: auto !important)"]);
        assert_eq!(
            &*m.css_for("https://example.com/page"),
            "body{overflow: auto !important}"
        );
        assert!(m.css_for("https://sub.example.com/page").is_empty());
        assert!(!m.css_for("https://example.com/page").contains("evil.test"));
        assert!(!m.css_for("https://example.com/page").contains("expression"));
    }

    #[test]
    fn domain_scoped_scriptlets_and_exceptions_ignore_generic_and_invalid_rules() {
        let m = matcher(&["##+js(set-constant, ad, false)\n\
             example.com##+js(set, ads.flag, false)\n\
             example.com##+js(aopr, antiAd.check)\n\
             example.com##+js(nostif, showWall, 1000)\n\
             example.com##+js(json-prune, adSlots meta.sponsor)\n\
             example.com##+js(unknown-scriptlet, foo)\n\
             example.com##+js(set-constant, invalid..path, true)\n\
             example.com##+js(set-constant, __proto__.x, true)\n\
             example.com##+js(json-prune, __proto__.hasOwnProperty constructor.prototype)\n\
             sub.example.com#@#+js(set-constant, ads.flag, false)"]);
        // Generic +js() is rejected.
        assert!(m.scriptlets_json("https://other.test/", false).is_empty());
        let json = m.scriptlets_json("https://example.com/article", false);
        assert!(json.contains("\"name\":\"set-constant\""));
        assert!(json.contains("\"name\":\"abort-on-property-read\""));
        assert!(json.contains("\"name\":\"no-setTimeout-if\""));
        assert!(json.contains("\"name\":\"json-prune\""));
        assert!(!json.contains("unknown-scriptlet"));
        assert!(!json.contains("invalid..path"));
        assert!(!json.contains("__proto__"));
        assert!(!json.contains("constructor"));
        // Exception suppresses set-constant on sub.example.com while keeping others.
        let sub = m.scriptlets_json("https://sub.example.com/article", false);
        assert!(!sub.contains("ads.flag"));
        assert!(sub.contains("antiAd.check"));
        // Disabled (e.g. $document) returns empty.
        assert!(m
            .scriptlets_json("https://example.com/article", true)
            .is_empty());
    }

    #[test]
    fn domain_scoped_has_text_rejects_generic_wildcard_and_regex() {
        let m = matcher(&["##div:has-text(Sponsored)\n\
             example.com##*:has-text(Sponsored)\n\
             example.com##div:has-text(/Sponsored/i)\n\
             example.com##div:has-text(Sponsored):upward(2)\n\
             example.com##div:has-text(Ad):not(.keep)\n\
             example.com##article.card:has-text(Sponsored)\n\
             example.com##span.tag:has-text(Ad \\(Beta\\))\n\
             example.com##span.ws:has-text(Ad )\n\
             sub.example.com#@#article.card:has-text(Sponsored)"]);
        assert!(m.procedural_json("https://other.test/", false).is_empty());
        let json = m.procedural_json("https://example.com/", false);
        assert!(json.contains("{\"selector\":\"article.card\",\"text\":\"Sponsored\"}"));
        assert!(json.contains("{\"selector\":\"span.tag\",\"text\":\"Ad (Beta)\"}"));
        assert!(json.contains("{\"selector\":\"span.ws\",\"text\":\"Ad \"}"));
        assert!(!json.contains("upward"));
        assert!(!json.contains(".keep"));
        assert!(m
            .procedural_json("https://sub.example.com/", false)
            .contains("span.tag"));
        assert!(!m
            .procedural_json("https://sub.example.com/", false)
            .contains("article.card"));
        assert!(m.procedural_json("https://example.com/", true).is_empty());
    }

    #[test]
    fn native_css_has_supports_standard_and_domain_extended_syntax_with_exceptions() {
        let m = matcher(&["#?#div:has(.generic-blocked)\n\
             example.com##div.card:has(a[href*=\"promo\"])\n\
             example.com#?#div.feed:has(> span.ad)\n\
             example.com#?#div.upper:HAS(.ad-tag)\n\
             example.com#?#div.styled:has(.badge):style(opacity: 0 !important)\n\
             example.com#?#article.promo:has-text(Sponsored)\n\
             example.com#?#div:contains(ad)\n\
             example.com#?#div:CONTAINS(ad)\n\
             example.com#?#div:has(.ad):upward(2)\n\
             sub.example.com#@?#div.feed:has(> span.ad)\n\
             sub.example.com#@#div.card:has(a[href*=\"promo\"])"]);
        // Generic `#?#` is rejected.
        assert!(!m.css_for("https://other.test/").contains("generic-blocked"));
        let css = m.css_for("https://example.com/");
        assert!(css.contains("div.card:has(a[href*=\"promo\"]){display:none!important;}"));
        assert!(css.contains("div.feed:has(> span.ad){display:none!important;}"));
        assert!(css.contains("div.upper:HAS(.ad-tag){display:none!important;}"));
        assert!(css.contains("div.styled:has(.badge){opacity: 0 !important}"));
        assert!(!css.contains(":contains("));
        assert!(!css.contains(":CONTAINS("));
        assert!(!css.contains(":upward("));
        // `#?#` with `:has-text(` routes cleanly into procedural JSON.
        assert_eq!(
            m.procedural_json("https://example.com/", false),
            "[{\"selector\":\"article.promo\",\"text\":\"Sponsored\"}]"
        );
        // Both `#@#` and `#@?#` suppress matching rules on sub.example.com.
        let sub_css = m.css_for("https://sub.example.com/");
        assert!(!sub_css.contains("div.feed:has(> span.ad)"));
        assert!(!sub_css.contains("div.card:has(a[href*=\"promo\"])"));
        assert!(sub_css.contains("div.styled:has(.badge)"));
    }
}
