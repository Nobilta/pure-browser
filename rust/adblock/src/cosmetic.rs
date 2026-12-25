//! Indexed, bounded element-hiding rules. The network and cosmetic engines share a
//! native lifetime, so Kotlin no longer parses or retains a second rule object graph.
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex};

const MAX_SELECTOR_BYTES: usize = 8_192;
// Shared across subscriptions, like the network rule cap. Short selectors must not
// expand a byte-bounded subscription snapshot into millions of retained entries.
const MAX_RULES: usize = 200_000;
pub(crate) const MAX_COSMETIC_URL_BYTES: usize = 8_192;
const MAX_CSS_BYTES: usize = 2 * 1024 * 1024;
const MAX_CACHE_BYTES: usize = 8 * 1024 * 1024;
const MAX_CACHE_HOSTS: usize = 32;

#[derive(Debug)]
struct Entry {
    exclude: Vec<String>,
    selector: usize,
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
    generic: Vec<usize>,
    domains: HashMap<String, Vec<usize>>,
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
            let (selector, exception) = if let Some(value) = tail.strip_prefix("#@#") {
                (value, true)
            } else if let Some(value) = tail.strip_prefix("##") {
                (value, false)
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
                || selector
                    .chars()
                    .any(|c| c.is_control() || "{}@".contains(c))
                || !is_balanced_selector(selector)
                || [
                    "+js(",
                    ":has-text(",
                    ":matches-css",
                    ":xpath(",
                    ":remove(",
                    ":style(",
                    ":-abp-",
                ]
                .iter()
                .any(|unsupported| selector.contains(unsupported))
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
            if self.entries.len() >= MAX_RULES {
                refused += 1;
                continue;
            }
            let mut include: Vec<String> = normalized_domains
                .iter()
                .filter(|(neg, _)| !neg)
                .map(|(_, host)| host.clone())
                .collect();
            include.sort_unstable();
            include.dedup();
            let exclude = normalized_domains
                .into_iter()
                .filter(|(neg, _)| *neg)
                .map(|(_, host)| host)
                .collect();
            let index = self.entries.len();
            // Intern once while loading. Queries mark integer IDs instead of hashing
            // every long generic CSS selector again for each newly visited host.
            let selector = match self.selector_ids.get(selector) {
                Some(&id) => id,
                None => {
                    let id = self.selectors.len();
                    let text: Arc<str> = selector.into();
                    self.selectors.push(Arc::clone(&text));
                    self.selector_ids.insert(text, id);
                    id
                }
            };
            self.entries.push(Entry {
                exclude,
                selector,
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
        self.entries.len()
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
        let mut suppressed = vec![0u64; self.selectors.len().div_ceil(64)];
        for &index in &selected {
            let entry = &self.entries[index];
            if entry.exception {
                suppressed[entry.selector / 64] |= 1 << (entry.selector % 64);
            }
        }
        let mut css = String::new();
        for index in selected {
            let entry = &self.entries[index];
            if entry.exception
                || suppressed[entry.selector / 64] & (1 << (entry.selector % 64)) != 0
            {
                continue;
            }
            suppressed[entry.selector / 64] |= 1 << (entry.selector % 64);
            let selector = &*self.selectors[entry.selector];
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
        css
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
}
