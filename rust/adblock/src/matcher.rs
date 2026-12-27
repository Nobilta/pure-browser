//! Domain and required-literal indices for network blocking rules and exceptions.
//! Only candidates whose host or three-byte literal occurs in the request reach the
//! wildcard matcher. Unanchored wildcards use one bounded dynamic-programming pass.

use crate::rule::{
    canonicalize_url_host, Anchor, RedirectResource, RemoveParam, ResourceType, Rule, SkipReason,
};
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;
use std::{borrow::Cow, cell::OnceCell};

/// DNS permits a final root dot. Keep the original spelling of the rest of the URL for match-case.
fn without_root_dot(url: &str) -> Cow<'_, str> {
    let Some((_, rest)) = url.split_once("://") else {
        return Cow::Borrowed(url);
    };
    let authority = &rest[..rest.find(['/', '?', '#']).unwrap_or(rest.len())];
    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    let host = host_port.split(':').next().unwrap_or("");
    if host.len() <= 1 || !host.ends_with('.') || repeated_root_dot(host) {
        return Cow::Borrowed(url);
    }
    let dot = url.len() - rest.len() + authority.len() - host_port.len() + host.len() - 1;
    let mut normalized = url.to_owned();
    normalized.remove(dot);
    Cow::Owned(normalized)
}

fn lowercase(value: &str) -> Cow<'_, str> {
    if value.is_ascii() && !value.bytes().any(|byte| byte.is_ascii_uppercase()) {
        Cow::Borrowed(value)
    } else {
        Cow::Owned(value.to_lowercase())
    }
}

#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum MatchAction {
    Allow,
    Block,
    Redirect(RedirectResource),
}

impl MatchAction {
    pub fn to_jni_code(self) -> i32 {
        match self {
            MatchAction::Allow => 0,
            MatchAction::Block => 1,
            MatchAction::Redirect(resource) => resource as i32,
        }
    }
}

#[derive(Default)]
pub struct Matcher {
    blocking: RuleSet,
    exceptions: RuleSet,
    redirect_only: RuleSet,
    removeparam: RuleSet,
    removeparam_exceptions: RuleSet,
    badfilters: HashSet<Rule>,
}

#[derive(Debug)]
pub struct DocumentContext {
    host: String,
    site: Option<site_identity::SiteKey>,
    url: String,
    /// Computed on the first request for this document and shared by every later subresource.
    policy: OnceLock<PagePolicy>,
}

fn canonical_extracted_host(lower: &str) -> std::borrow::Cow<'_, str> {
    let raw = extract_host(lower).unwrap_or("");
    if raw.is_empty() || raw.is_ascii() {
        return std::borrow::Cow::Borrowed(raw);
    }
    site_identity::canonical_host(raw).unwrap_or(std::borrow::Cow::Borrowed(raw))
}

impl DocumentContext {
    pub fn new(url: &str) -> Self {
        let rootless = without_root_dot(url);
        let normalized = canonicalize_url_host(&rootless);
        let lower = lowercase(&normalized);
        let host = canonical_extracted_host(&lower).into_owned();
        let site = site_identity::SiteKey::new(&host);
        Self {
            host,
            site,
            // page_policy reconstructs both canonical and raw views for legacy host wildcards.
            url: url.to_owned(),
            policy: OnceLock::new(),
        }
    }
}

/// Page-level exceptions that change filtering beyond the request that matched them.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct PagePolicy {
    /// `@@...$document`: no network request on the page is filtered.
    pub document: bool,
    /// `@@...$generichide`: generic cosmetic rules are suppressed.
    pub generichide: bool,
    /// `@@...$elemhide`: CSS and procedural element hiding rules are suppressed (scriptlets follow `$document`).
    pub elemhide: bool,
}

/// An index is only a prefilter: complete patterns and options always decide the result.
#[derive(Default)]
struct RuleSet {
    domains: HashMap<String, Bucket<Rule>>,
    tokens: HashMap<[u8; 3], Bucket<TokenRule>>,
    /// Unanchored match-all rules (`*` from empty patterns like `$removeparam=utm_source`),
    /// evaluated by options only without allocating wildcard tables or consuming fallback quota.
    match_all: Vec<Rule>,
    fallback: Vec<Rule>,
    fallback_bytes: usize,
    count: usize,
    has_redirect: bool,
    /// Length of the longest `domains` key, so the suffix probe can stop early.
    max_domain_key: usize,
}

// A very common index key can hit on nearly every request. Cap the expensive
// wildcard work per key at load time; exact rules don't allocate a wildcard row.
struct Bucket<T> {
    rules: Vec<T>,
    wildcard_bytes: usize,
}

impl<T> Default for Bucket<T> {
    fn default() -> Self {
        Self {
            rules: Vec::new(),
            wildcard_bytes: 0,
        }
    }
}

impl<T> Bucket<T> {
    fn reserve_pattern(&mut self, pattern: &str) -> Result<(), Refusal> {
        if pattern.contains('*') {
            if self.wildcard_bytes + pattern.len() > MAX_INDEXED_WILDCARD_BYTES {
                return Err(Refusal::Limit);
            }
            self.wildcard_bytes += pattern.len();
        }
        Ok(())
    }
}

struct TokenRule {
    rule: Rule,
    literal: String,
}

struct RawUrl<'a> {
    original: &'a str,
    lower: &'a str,
}

struct Request<'a> {
    original: &'a str,
    lower: &'a str,
    /// Rules whose wildcard/legacy host could not be canonicalized still see the original host.
    raw: Option<RawUrl<'a>>,
    host: &'a str,
    first_party_host: &'a str,
    resource_type: ResourceType,
    site: Option<&'a site_identity::SiteKey>,
    is_third_party: OnceCell<bool>,
    /// Page-policy probes may read cosmetic-only exception rules; ordinary request matching must
    /// not let `$generichide`/`$elemhide` turn into a broad network exception.
    page_policy_probe: bool,
}

impl Request<'_> {
    fn matches_options(&self, rule: &Rule) -> bool {
        if !self.page_policy_probe
            && rule.options.types == 0
            && rule.options.excluded_types == 0
            && (rule.options.generichide || rule.options.elemhide)
        {
            return false;
        }
        let third_party = rule.options.third_party.is_some()
            && *self.is_third_party.get_or_init(|| {
                !self.page_policy_probe
                    && !self.first_party_host.is_empty()
                    && !self.site.is_some_and(|site| site.contains(self.host))
            });
        if self.page_policy_probe {
            rule.page_options_apply(self.first_party_host, third_party)
        } else {
            rule.options_apply(self.resource_type, self.first_party_host, third_party)
        }
    }

    fn matches(&self, rule: &Rule) -> bool {
        self.matches_options(rule)
            && (pattern_matches(
                &rule.pattern,
                rule.anchor,
                rule.anchor_end,
                self.url_for(rule),
            ) || self.raw_url_for(rule).is_some_and(|url| {
                pattern_matches(&rule.pattern, rule.anchor, rule.anchor_end, url)
            }))
    }

    fn url_for(&self, rule: &Rule) -> &str {
        // IDN canonicalization is scoped to domain anchors. Other rule forms retain their
        // original URL bytes, including the path, query and match-case behavior.
        if rule.anchor != Anchor::Domain {
            if let Some(raw) = self.raw.as_ref() {
                return if rule.options.match_case {
                    raw.original
                } else {
                    raw.lower
                };
            }
        }
        if rule.options.match_case {
            self.original
        } else {
            self.lower
        }
    }

    fn raw_url_for(&self, rule: &Rule) -> Option<&str> {
        if rule.anchor != Anchor::Domain {
            return None;
        }
        self.raw.as_ref().map(|raw| {
            if rule.options.match_case {
                raw.original
            } else {
                raw.lower
            }
        })
    }
}

/// Why a rule could not enter a rule set.
#[derive(Debug, PartialEq, Eq)]
enum Refusal {
    /// A capacity cap refused it. Kept apart from unsupported syntax because the two need
    /// different answers: a truncated subscription is fixed by trimming lists, not by finding a
    /// rule the engine cannot express.
    Limit,
    /// Nothing in the pattern can be looked up by; no valid rule reaches this.
    Unplaceable,
}

impl RuleSet {
    /// Adds a rule, or reports why it could not be placed, so the caller can count the shortfall
    /// instead of silently dropping filters.
    ///
    /// When `cap_match_all` is true (all subresource-evaluated sets: `blocking`, `exceptions`,
    /// `redirect_only`), wildcard-only `*` rules share the `MAX_FALLBACK_RULES` budget so a
    /// crafted list cannot force an unbounded linear scan on every subresource request.
    /// Document-only `$removeparam` sets pass `cap_match_all = false` and are bounded by
    /// `MAX_REMOVEPARAM_RULES` at the caller.
    fn add(&mut self, rule: Rule, cap_match_all: bool) -> Result<(), Refusal> {
        if self.count >= MAX_RULES {
            return Err(Refusal::Limit);
        }
        let has_redirect = rule.options.redirect.is_some();
        if rule.pattern == "*" && rule.anchor == Anchor::None && !rule.anchor_end {
            if cap_match_all && self.match_all.len() + self.fallback.len() >= MAX_FALLBACK_RULES {
                return Err(Refusal::Limit);
            }
            self.match_all.push(rule);
            self.count += 1;
            self.has_redirect |= has_redirect;
            return Ok(());
        }
        if rule.anchor == Anchor::Domain {
            let host = rule
                .pattern
                .split(['/', '^'])
                .next()
                .unwrap_or(&rule.pattern);
            if is_indexable_domain_host(host) {
                // Case-sensitive paths still need a lowercase key for the host lookup.
                let key = host.to_ascii_lowercase();
                let bucket = self.domains.entry(key).or_default();
                bucket.reserve_pattern(&rule.pattern)?;
                self.max_domain_key = self.max_domain_key.max(host.len());
                bucket.rules.push(rule);
                self.count += 1;
                self.has_redirect |= has_redirect;
                return Ok(());
            }
        }
        if let Some(literal) = extract_token(&rule.pattern) {
            // Pick the least populated triplet, avoiding common prefixes such as "http".
            // Every triplet in this literal is necessary, including when it occurs inside
            // a longer URL word. Splitting the URL into words would miss such matches.
            let rarest = literal
                .as_bytes()
                .windows(3)
                .map(|bytes| {
                    [
                        bytes[0].to_ascii_lowercase(),
                        bytes[1].to_ascii_lowercase(),
                        bytes[2].to_ascii_lowercase(),
                    ]
                })
                .min_by_key(|key| self.tokens.get(key).map_or(0, |bucket| bucket.rules.len()));
            if let Some(key) = rarest {
                let bucket = self.tokens.entry(key).or_default();
                bucket.reserve_pattern(&rule.pattern)?;
                bucket.rules.push(TokenRule { rule, literal });
                self.count += 1;
                self.has_redirect |= has_redirect;
                return Ok(());
            }
            // No triplet means nothing to look the rule up by. The engine is loaded inside
            // the app process, so an impossible invariant must not take the process down;
            // tests still fail loudly if token extraction ever starts returning short
            // literals.
            debug_assert!(false, "extracted tokens have at least three bytes");
            return Err(Refusal::Unplaceable);
        }
        let linear_count = if cap_match_all {
            self.match_all.len() + self.fallback.len()
        } else {
            self.fallback.len()
        };
        if linear_count >= MAX_FALLBACK_RULES
            || self.fallback_bytes + rule.pattern.len() > MAX_FALLBACK_PATTERN_BYTES
        {
            return Err(Refusal::Limit);
        }
        self.fallback_bytes += rule.pattern.len();
        self.fallback.push(rule);
        self.count += 1;
        self.has_redirect |= has_redirect;
        Ok(())
    }

    fn matches(&self, request: &Request<'_>) -> bool {
        self.any_matching(request, |_| true)
    }

    /// Walks only the buckets this request can reach, stopping at the first rule that matches and
    /// satisfies `predicate`. Page-policy exceptions use the predicate to read options without a
    /// second, duplicate scan.
    fn any_matching(
        &self,
        request: &Request<'_>,
        mut predicate: impl FnMut(&Rule) -> bool,
    ) -> bool {
        let host = request.host;
        for offset in host
            .match_indices('.')
            .map(|(offset, _)| offset + 1)
            .rev()
            .chain(std::iter::once(0))
        {
            let suffix = &host[offset..];
            if suffix.len() > self.max_domain_key {
                break;
            }
            if let Some(bucket) = self.domains.get(suffix) {
                for rule in &bucket.rules {
                    if request.matches(rule) && predicate(rule) {
                        return true;
                    }
                }
            }
        }
        let mut visited = [[0u8; 3]; 16];
        let mut count = 0;
        let mut overflow = HashSet::new();
        for lower in std::iter::once(request.lower).chain(request.raw.as_ref().map(|raw| raw.lower))
        {
            for bytes in lower.as_bytes().windows(3) {
                let key = [bytes[0], bytes[1], bytes[2]];
                if let Some(bucket) = self.tokens.get(&key) {
                    let fresh = if visited[..count].contains(&key) {
                        false
                    } else if count < visited.len() {
                        visited[count] = key;
                        count += 1;
                        true
                    } else {
                        overflow.insert(key)
                    };
                    if fresh {
                        for entry in &bucket.rules {
                            let literal_found =
                                request.url_for(&entry.rule).contains(&entry.literal)
                                    || request
                                        .raw_url_for(&entry.rule)
                                        .is_some_and(|url| url.contains(&entry.literal));
                            if literal_found
                                && request.matches(&entry.rule)
                                && predicate(&entry.rule)
                            {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        if self
            .match_all
            .iter()
            .any(|rule| request.matches_options(rule) && predicate(rule))
        {
            return true;
        }
        self.fallback
            .iter()
            .any(|rule| request.matches(rule) && predicate(rule))
    }
}

#[derive(Default, Debug)]
pub struct LoadStats {
    pub total_lines: usize,
    pub blocking_rules: usize,
    pub exceptions: usize,
    pub skipped_blank: usize,
    pub skipped_comment: usize,
    pub skipped_cosmetic: usize,
    pub skipped_unsupported: usize,
    /// Rules refused because a rule set was full. Separate from [Self::skipped_unsupported]: this
    /// one means the list was longer than the engine holds, which trimming subscriptions fixes.
    pub refused_by_limit: usize,
}

impl Matcher {
    pub fn new() -> Self {
        Self::default()
    }

    /// Appends validated rules, allowing several subscriptions to share one snapshot.
    pub fn load(&mut self, content: &str) -> LoadStats {
        self.load_matching(content, |_| true)
    }

    pub(crate) fn load_matching(
        &mut self,
        content: &str,
        accept: impl Fn(&Rule) -> bool,
    ) -> LoadStats {
        let mut stats = LoadStats::default();
        for line in crate::filter_lines(content) {
            stats.total_lines += 1;
            if line.len() > MAX_RULE_LENGTH {
                stats.skipped_unsupported += 1;
                continue;
            }
            match Rule::parse(line) {
                Ok(rule) if !accept(&rule) => stats.skipped_unsupported += 1,
                Ok(mut rule) if rule.options.badfilter => {
                    rule.options.badfilter = false;
                    if self.badfilters.contains(&rule) {
                        continue;
                    }
                    if self.badfilters.len() >= MAX_BADFILTER_RULES {
                        stats.refused_by_limit += 1;
                    } else {
                        self.badfilters.insert(rule);
                        stats.exceptions += 1;
                    }
                }
                Ok(rule) if rule.options.removeparam.is_some() => {
                    let is_exception = rule.is_exception;
                    let target = if is_exception {
                        &mut self.removeparam_exceptions
                    } else {
                        &mut self.removeparam
                    };
                    if target.count >= MAX_REMOVEPARAM_RULES {
                        stats.refused_by_limit += 1;
                    } else {
                        match target.add(rule, false) {
                            Ok(()) => {
                                if is_exception {
                                    stats.exceptions += 1;
                                } else {
                                    stats.blocking_rules += 1;
                                }
                            }
                            Err(Refusal::Limit) => stats.refused_by_limit += 1,
                            Err(Refusal::Unplaceable) => stats.skipped_unsupported += 1,
                        }
                    }
                }
                Ok(rule) if rule.options.redirect_rule_only => {
                    match self.redirect_only.add(rule, true) {
                        Ok(()) => stats.blocking_rules += 1,
                        Err(Refusal::Limit) => stats.refused_by_limit += 1,
                        Err(Refusal::Unplaceable) => stats.skipped_unsupported += 1,
                    }
                }
                Ok(rule) if rule.is_exception => match self.exceptions.add(rule, true) {
                    Ok(()) => stats.exceptions += 1,
                    Err(Refusal::Limit) => stats.refused_by_limit += 1,
                    Err(Refusal::Unplaceable) => stats.skipped_unsupported += 1,
                },
                Ok(rule) => match self.blocking.add(rule, true) {
                    Ok(()) => stats.blocking_rules += 1,
                    Err(Refusal::Limit) => stats.refused_by_limit += 1,
                    Err(Refusal::Unplaceable) => stats.skipped_unsupported += 1,
                },
                Err(SkipReason::Blank) => stats.skipped_blank += 1,
                Err(SkipReason::Comment) => stats.skipped_comment += 1,
                Err(SkipReason::Cosmetic) => stats.skipped_cosmetic += 1,
                Err(SkipReason::Unsupported) => stats.skipped_unsupported += 1,
            }
        }
        stats
    }

    #[inline]
    fn is_badfiltered(&self, rule: &Rule) -> bool {
        !self.badfilters.is_empty() && self.badfilters.contains(rule)
    }

    /// Exceptions that apply to the document itself rather than to one subresource.
    pub fn page_policy(&self, document_url: &str) -> PagePolicy {
        if !is_http_url(document_url) {
            return PagePolicy::default();
        }
        let rootless = without_root_dot(document_url);
        let normalized = canonicalize_url_host(&rootless);
        let document_url = normalized.as_ref();
        let lower = lowercase(document_url);
        let raw_lower = (document_url != rootless.as_ref()).then(|| lowercase(&rootless));
        let host_cow = canonical_extracted_host(&lower);
        let host = host_cow.as_ref();
        if host.is_empty() {
            return PagePolicy::default();
        }
        let request = Request {
            original: document_url,
            lower: &lower,
            raw: raw_lower.as_ref().map(|raw_lower| RawUrl {
                original: &rootless,
                lower: raw_lower,
            }),
            host,
            first_party_host: host,
            resource_type: ResourceType::Document,
            site: None,
            is_third_party: OnceCell::new(),
            page_policy_probe: true,
        };
        let mut policy = PagePolicy::default();
        self.exceptions.any_matching(&request, |rule| {
            if self.is_badfiltered(rule) {
                return false;
            }
            policy.document |=
                rule.options.document && rule.options_apply(ResourceType::Document, host, false);
            policy.generichide |= rule.options.generichide;
            policy.elemhide |= rule.options.elemhide;
            policy.document && policy.generichide && policy.elemhide
        });
        policy
    }

    pub fn should_block(&self, url: &str, first_party: &str, resource_type: ResourceType) -> bool {
        self.should_block_context(url, &DocumentContext::new(first_party), resource_type)
    }

    pub fn should_block_context(
        &self,
        url: &str,
        document: &DocumentContext,
        resource_type: ResourceType,
    ) -> bool {
        self.match_action_context(url, document, resource_type) != MatchAction::Allow
    }

    pub fn match_action(
        &self,
        url: &str,
        first_party: &str,
        resource_type: ResourceType,
    ) -> MatchAction {
        self.match_action_context(url, &DocumentContext::new(first_party), resource_type)
    }

    pub fn match_action_context(
        &self,
        url: &str,
        document: &DocumentContext,
        resource_type: ResourceType,
    ) -> MatchAction {
        if !is_http_url(url) {
            return MatchAction::Allow;
        }
        if document
            .policy
            .get_or_init(|| self.page_policy(&document.url))
            .document
        {
            return MatchAction::Allow;
        }
        let rootless = without_root_dot(url);
        let normalized = canonicalize_url_host(&rootless);
        let url = normalized.as_ref();
        let lower = lowercase(url);
        let raw_lower = (url != rootless.as_ref()).then(|| lowercase(&rootless));
        let host_cow = canonical_extracted_host(&lower);
        let host = host_cow.as_ref();
        let first_party_host = document.host.as_str();
        let request = Request {
            original: url,
            lower: &lower,
            raw: raw_lower.as_ref().map(|raw_lower| RawUrl {
                original: &rootless,
                lower: raw_lower,
            }),
            host,
            first_party_host,
            resource_type,
            site: document.site.as_ref(),
            is_third_party: OnceCell::new(),
            page_policy_probe: false,
        };
        let mut blocked = false;
        let mut redirect: Option<RedirectResource> = None;
        if self.blocking.has_redirect {
            self.blocking.any_matching(&request, |rule| {
                if self.is_badfiltered(rule) {
                    return false;
                }
                blocked = true;
                if let Some(res) = rule.options.redirect {
                    redirect = Some(res);
                    return true;
                }
                false
            });
        } else if !self.badfilters.is_empty() {
            blocked = self
                .blocking
                .any_matching(&request, |rule| !self.is_badfiltered(rule));
        } else {
            blocked = self.blocking.matches(&request);
        }
        let excepted = if !blocked {
            false
        } else if !self.badfilters.is_empty() {
            self.exceptions
                .any_matching(&request, |rule| !self.is_badfiltered(rule))
        } else {
            self.exceptions.matches(&request)
        };
        if !blocked || excepted {
            return MatchAction::Allow;
        }
        if redirect.is_none() && self.redirect_only.count > 0 {
            self.redirect_only.any_matching(&request, |rule| {
                if self.is_badfiltered(rule) {
                    return false;
                }
                if let Some(res) = rule.options.redirect {
                    redirect = Some(res);
                    return true;
                }
                false
            });
        }
        match redirect {
            Some(res) => MatchAction::Redirect(res),
            None => MatchAction::Block,
        }
    }

    /// Strips query parameters matched by `$removeparam` rules. Returns `Some(cleaned)` only
    /// when at least one query parameter was removed.
    pub fn clean_url(
        &self,
        url: &str,
        document: &DocumentContext,
        resource_type: ResourceType,
    ) -> Option<String> {
        if self.removeparam.count == 0 || !url.contains('?') || !is_http_url(url) {
            return None;
        }
        if document
            .policy
            .get_or_init(|| self.page_policy(&document.url))
            .document
        {
            return None;
        }
        let rootless = without_root_dot(url);
        let normalized = canonicalize_url_host(&rootless);
        let normalized_url = normalized.as_ref();
        let lower = lowercase(normalized_url);
        let raw_lower = (normalized_url != rootless.as_ref()).then(|| lowercase(&rootless));
        let host_cow = canonical_extracted_host(&lower);
        let host = host_cow.as_ref();
        let first_party_host = document.host.as_str();
        let request = Request {
            original: normalized_url,
            lower: &lower,
            raw: raw_lower.as_ref().map(|raw_lower| RawUrl {
                original: &rootless,
                lower: raw_lower,
            }),
            host,
            first_party_host,
            resource_type,
            site: document.site.as_ref(),
            is_third_party: OnceCell::new(),
            page_policy_probe: false,
        };
        let mut remove_all = false;
        let mut to_remove: HashSet<String> = HashSet::new();
        self.removeparam.any_matching(&request, |rule| {
            if self.is_badfiltered(rule) {
                return false;
            }
            match &rule.options.removeparam {
                Some(RemoveParam::All) => remove_all = true,
                Some(RemoveParam::Exact(name)) => {
                    to_remove.insert(name.clone());
                }
                None => {}
            }
            false
        });
        if !remove_all && to_remove.is_empty() {
            return None;
        }
        let mut exempt_all = false;
        let mut exempt: HashSet<String> = HashSet::new();
        if self.removeparam_exceptions.count > 0 {
            self.removeparam_exceptions.any_matching(&request, |rule| {
                if self.is_badfiltered(rule) {
                    return false;
                }
                match &rule.options.removeparam {
                    Some(RemoveParam::All) => {
                        exempt_all = true;
                        return true;
                    }
                    Some(RemoveParam::Exact(name)) => {
                        exempt.insert(name.clone());
                    }
                    None => {}
                }
                false
            });
        }
        if exempt_all {
            return None;
        }
        let (without_fragment, fragment) = match url.split_once('#') {
            Some((head, frag)) => (head, Some(frag)),
            None => (url, None),
        };
        let (base, query) = without_fragment.split_once('?')?;
        if query.is_empty() {
            return None;
        }
        let mut kept = Vec::new();
        let mut removed_any = false;
        let mut stripped_prev = false;
        for part in query.split('&') {
            if part.is_empty() {
                // Drop empty segments left directly adjacent to a stripped parameter (`?a=1&&id=2`).
                if !stripped_prev {
                    kept.push(part);
                }
                continue;
            }
            let raw_key = part.split_once('=').map_or(part, |(k, _)| k);
            let decoded_key = percent_decode_param_key(raw_key);
            let should_strip = if exempt.contains(raw_key) || exempt.contains(decoded_key.as_ref())
            {
                false
            } else {
                remove_all
                    || to_remove.contains(raw_key)
                    || to_remove.contains(decoded_key.as_ref())
            };
            if should_strip {
                // Also drop any immediately preceding empty segments (`?id=1&&&a=2` -> `?id=1`,
                // `?&&a=1&&` -> no trailing `?`).
                while kept.last().is_some_and(|last: &&str| last.is_empty()) {
                    kept.pop();
                }
                removed_any = true;
                stripped_prev = true;
            } else {
                kept.push(part);
                stripped_prev = false;
            }
        }
        if !removed_any {
            return None;
        }
        let mut out = String::with_capacity(url.len());
        out.push_str(base);
        if !kept.is_empty() {
            out.push('?');
            for (idx, part) in kept.iter().enumerate() {
                if idx > 0 {
                    out.push('&');
                }
                out.push_str(part);
            }
        }
        if let Some(frag) = fragment {
            out.push('#');
            out.push_str(frag);
        }
        Some(out)
    }

    pub fn rule_count(&self) -> usize {
        self.blocking.count
            + self.exceptions.count
            + self.redirect_only.count
            + self.removeparam.count
            + self.removeparam_exceptions.count
            + self.badfilters.len()
    }

    /// Only used on explicit diagnosis; no explanation strings are allocated by requests.
    pub fn explain(
        content: &str,
        url: &str,
        page: &str,
        resource_type: ResourceType,
    ) -> (Option<String>, Option<String>) {
        if !is_http_url(url) {
            return (None, None);
        }
        let rootless = without_root_dot(url);
        let normalized = canonicalize_url_host(&rootless);
        let url = normalized.as_ref();
        let lower = lowercase(url);
        let raw_lower = (url != rootless.as_ref()).then(|| lowercase(&rootless));
        let document = DocumentContext::new(page);
        let host_cow = canonical_extracted_host(&lower);
        let host = host_cow.as_ref();
        let request = Request {
            original: url,
            lower: &lower,
            raw: raw_lower.as_ref().map(|raw_lower| RawUrl {
                original: &rootless,
                lower: raw_lower,
            }),
            host,
            first_party_host: &document.host,
            resource_type,
            site: document.site.as_ref(),
            is_third_party: OnceCell::new(),
            page_policy_probe: false,
        };
        // A reference scan over the list text, not a query of a loaded engine: this call takes no
        // handle, so it cannot know what a cap refused. Callers pair the answer with
        // `LoadStats::refused_by_limit` and say so when that count is not zero — a rule the engine
        // dropped must never be presented as one that should have blocked.
        let rootless_page = without_root_dot(page);
        let normalized_page = canonicalize_url_host(&rootless_page);
        let page = normalized_page.as_ref();
        let page_lower = lowercase(page);
        let raw_page_lower = (page != rootless_page.as_ref()).then(|| lowercase(&rootless_page));
        let page_request = Request {
            original: page,
            lower: &page_lower,
            raw: raw_page_lower.as_ref().map(|raw_lower| RawUrl {
                original: &rootless_page,
                lower: raw_lower,
            }),
            host: &document.host,
            first_party_host: &document.host,
            resource_type: ResourceType::Document,
            site: None,
            is_third_party: OnceCell::new(),
            page_policy_probe: true,
        };
        let mut badfilters: HashSet<Rule> = HashSet::new();
        if content
            .as_bytes()
            .windows(b"badfilter".len())
            .any(|w| w.eq_ignore_ascii_case(b"badfilter"))
        {
            for line in crate::filter_lines(content).filter(|line| line.len() <= MAX_RULE_LENGTH) {
                if let Ok(mut rule) = Rule::parse(line) {
                    if rule.options.badfilter {
                        rule.options.badfilter = false;
                        if badfilters.len() < MAX_BADFILTER_RULES {
                            badfilters.insert(rule);
                        }
                    }
                }
            }
        }
        let mut blocking = None;
        let mut exception = None;
        for line in crate::filter_lines(content).filter(|line| line.len() <= MAX_RULE_LENGTH) {
            if let Ok(rule) = Rule::parse(line) {
                if rule.options.badfilter
                    || rule.options.redirect_rule_only
                    || rule.options.removeparam.is_some()
                    || (!badfilters.is_empty() && badfilters.contains(&rule))
                {
                    continue;
                }
                let page_exception = rule.is_exception
                    && rule.options.document
                    && rule.options_apply(ResourceType::Document, &document.host, false)
                    && is_http_url(page)
                    && !document.host.is_empty()
                    && page_request.matches(&rule);
                if request.matches(&rule) || page_exception {
                    if rule.is_exception {
                        exception.get_or_insert_with(|| line.trim().to_owned());
                    } else {
                        blocking.get_or_insert_with(|| line.trim().to_owned());
                    }
                    if blocking.is_some() && exception.is_some() {
                        break;
                    }
                }
            }
        }
        (blocking, exception)
    }
}

fn percent_decode_param_key(raw: &str) -> Cow<'_, str> {
    if !raw.contains('%') {
        return Cow::Borrowed(raw);
    }
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    match String::from_utf8(out) {
        Ok(decoded) => Cow::Owned(decoded),
        Err(_) => Cow::Borrowed(raw),
    }
}

/// True if `pattern` (with EasyList wildcards `*` and separator `^`) matches `url`.
///
/// `^` means "an ASCII byte that is neither a letter, a digit, nor one of `.`, `-`, `_`, `%`" —
/// typically `/`, `?`, `&`, `:` — so it anchors at boundaries without naming the exact character.
/// `%` is excluded because Adblock Plus does not treat it as a separator: a percent-encoded path
/// is still one path segment. A byte of a multi-byte character is not a separator either; the
/// class stops at `\x7F`.
fn pattern_matches(pattern: &str, anchor: Anchor, anchor_end: bool, url: &str) -> bool {
    let pat = pattern.as_bytes();
    let bytes = url.as_bytes();
    match anchor {
        Anchor::Start => wildcard_at(pat, bytes, 0, anchor_end),
        Anchor::None => {
            if pat == b"*" && !anchor_end {
                return true;
            }
            if !pat.contains(&b'*') {
                if !pat.contains(&b'^') {
                    return if anchor_end {
                        url.ends_with(pattern)
                    } else {
                        url.contains(pattern)
                    };
                }
                return (0..=bytes.len()).any(|start| literal_at(pat, bytes, start, anchor_end));
            }
            wildcard_match(pat, bytes, anchor_end, true)
        }
        Anchor::Domain => {
            let after_scheme = if url
                .get(..7)
                .is_some_and(|v| v.eq_ignore_ascii_case("http://"))
            {
                &url[7..]
            } else if url
                .get(..8)
                .is_some_and(|v| v.eq_ignore_ascii_case("https://"))
            {
                &url[8..]
            } else {
                return false;
            };
            let authority_end = after_scheme
                .find(['/', '?', '#'])
                .unwrap_or(after_scheme.len());
            let authority = &after_scheme[..authority_end];
            let host_port = authority.rsplit('@').next().unwrap_or(authority);
            let host_offset = authority.len() - host_port.len();
            let host = host_port
                .strip_prefix('[')
                .and_then(|v| v.find(']').map(|end| &host_port[..end + 2]))
                .unwrap_or_else(|| host_port.split(':').next().unwrap_or(host_port));
            let authority_offset = url.len() - after_scheme.len();
            // Run the wildcard program once, then read it at each host-label boundary.
            // The full pattern determines where matching ends: `*` may span into the
            // path, while `^`, `/` and explicit ports enforce their own boundaries.
            let pattern_row = pat
                .contains(&b'*')
                .then(|| wildcard_row(pat, bytes, anchor_end));
            for pos in std::iter::once(0).chain(
                host.bytes()
                    .enumerate()
                    .filter_map(|(i, b)| (b == b'.').then_some(i + 1)),
            ) {
                let start = authority_offset + host_offset + pos;
                let matched = match &pattern_row {
                    Some(row) => row.get(start).copied().unwrap_or(false),
                    None => wildcard_at(pat, bytes, start, anchor_end),
                };
                if matched {
                    return true;
                }
            }
            false
        }
    }
}

/// Literal/separator patterns need no allocation. `^` can consume zero bytes only at EOF.
fn literal_at(pat: &[u8], url: &[u8], start: usize, anchor_end: bool) -> bool {
    let mut position = start;
    for &token in pat {
        if token == b'^' {
            if position == url.len() {
                continue;
            }
            if !is_separator(url[position]) {
                return false;
            }
        } else if url.get(position) != Some(&token) {
            return false;
        }
        position += 1;
    }
    !anchor_end || position == url.len()
}

/// Adblock Plus compiles `^` to the character class
/// `/[\x00-\x24\x26-\x2C\x2F\x3A-\x40\x5B-\x5E\x60\x7B-\x7F]/` — every ASCII byte except a
/// letter, a digit, `_`, `.`, `%` and `-`. Two details matter and both were wrong here: leaving
/// `%` out made `^` match inside percent-encoded paths, so `/ads^` blocked `/ads%20foo`; and the
/// class stops at `\x7F`, so a byte of a multi-byte character is not a separator either.
fn is_separator(byte: u8) -> bool {
    byte.is_ascii() && !byte.is_ascii_alphanumeric() && !matches!(byte, b'.' | b'-' | b'_' | b'%')
}

fn wildcard_at(pat: &[u8], url: &[u8], start: usize, anchor_end: bool) -> bool {
    if start > url.len() {
        return false;
    }
    if !pat.contains(&b'*') {
        return literal_at(pat, url, start, anchor_end);
    }
    wildcard_match(pat, &url[start..], anchor_end, false)
}

/// O(pattern × URL) time and one O(URL) row, including unanchored patterns. The old
/// unanchored path rebuilt this table at every URL offset, becoming quadratic in URL
/// length and allocating a fresh row for every pattern byte at every offset.
fn wildcard_match(pat: &[u8], url: &[u8], anchor_end: bool, anywhere: bool) -> bool {
    let row = wildcard_row(pat, url, anchor_end);
    if anywhere {
        row.into_iter().any(|matched| matched)
    } else {
        row[0]
    }
}

/// The full row behind [`wildcard_match`]: `row[i]` is true when `pat` matches `url[i..]`,
/// consuming all of it when `anchor_end`, or any prefix of it otherwise. Callers that need
/// the answer for many start offsets read the row once instead of re-running the program
/// per offset.
fn wildcard_row(pat: &[u8], url: &[u8], anchor_end: bool) -> Vec<bool> {
    let width = url.len();
    let mut row = vec![!anchor_end; width + 1];
    row[width] = true;
    for &token in pat.iter().rev() {
        match token {
            b'*' => {
                for position in (0..width).rev() {
                    row[position] = row[position] || row[position + 1];
                }
            }
            b'^' => {
                for position in 0..width {
                    row[position] = is_separator(url[position]) && row[position + 1];
                }
                // At EOF the separator is zero-width, so row[width] is unchanged.
            }
            literal => {
                for position in 0..width {
                    row[position] = url[position] == literal && row[position + 1];
                }
                row[width] = false;
            }
        }
    }
    row
}

fn repeated_root_dot(host: &str) -> bool {
    let dots = ['.', '\u{3002}', '\u{ff0e}', '\u{ff61}'];
    host.strip_suffix(dots)
        .is_some_and(|prefix| prefix.ends_with(dots))
}

pub(crate) fn extract_host(url: &str) -> Option<&str> {
    let after = url
        .strip_prefix("http://")
        .or_else(|| url.strip_prefix("https://"))?;
    let end = after.find(&['/', '?', '#'][..]).unwrap_or(after.len());
    let authority = after[..end].rsplit('@').next().unwrap_or(&after[..end]);
    if authority.starts_with('[') {
        let close = authority.find(']')?;
        let ip = &authority[1..close];
        let tail = &authority[close + 1..];
        if !tail.is_empty() && !tail.starts_with(':') {
            return None;
        }
        ip.parse::<std::net::Ipv6Addr>().ok().map(|_| ip)
    } else {
        let host = authority.split(':').next().unwrap_or(authority);
        if repeated_root_dot(host) {
            return None;
        }
        Some(host.strip_suffix('.').unwrap_or(host))
    }
}

fn is_http_url(url: &str) -> bool {
    url.get(..7)
        .map(|prefix| prefix.eq_ignore_ascii_case("http://"))
        .unwrap_or(false)
        || url
            .get(..8)
            .map(|prefix| prefix.eq_ignore_ascii_case("https://"))
            .unwrap_or(false)
}

const MAX_RULE_LENGTH: usize = 16 * 1024;

/// Rules one rule set may hold. The byte caps live on the Kotlin side, but they bound the
/// list text, not the rule count, and several subscriptions share one engine — so the
/// engine bounds its own memory here. Loads past the cap report the shortfall as skipped
/// instead of growing without limit.
const MAX_RULES: usize = 200_000;
const MAX_REMOVEPARAM_RULES: usize = 20_000;
const MAX_BADFILTER_RULES: usize = 20_000;

/// Rules the token and domain indices cannot place go to this fallback bucket and are
/// scanned for every request, so the bucket is capped separately from indexed buckets.
const MAX_FALLBACK_RULES: usize = 1_024;

/// Total pattern text the fallback bucket may hold.
///
/// This is what actually bounds the fallback scan. A `^`-only pattern is retried at every URL
/// offset, so it costs pattern length x URL length, and a wildcard costs the same; bounding the
/// bucket's pattern bytes keeps fallback scans bounded against the app's 8,192 UTF-16 character
/// `FilterController.MAX_URL_LENGTH` gate. Past the cap, rules are reported through the load
/// statistics instead of quietly ceasing to block at request time.
const MAX_FALLBACK_PATTERN_BYTES: usize = 2 * 1024;
const MAX_INDEXED_WILDCARD_BYTES: usize = 2 * 1024;

fn is_indexable_domain_host(host: &str) -> bool {
    !host.is_empty()
        && host.split('.').all(|label| {
            !label.is_empty() && label.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
        })
}

fn is_token_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-' | b'.' | b'%')
}

/// Longest literal token used by callers that want to build an index.
pub fn extract_token(pattern: &str) -> Option<String> {
    let bytes = pattern.as_bytes();
    let mut best: Option<&[u8]> = None;
    let mut start = 0;
    while start < bytes.len() {
        while start < bytes.len() && !is_token_byte(bytes[start]) {
            start += 1;
        }
        let mut end = start;
        while end < bytes.len() && is_token_byte(bytes[end]) {
            end += 1;
        }
        if end - start >= 3
            && best
                .map(|current| end - start > current.len())
                .unwrap_or(true)
        {
            best = Some(&bytes[start..end]);
        }
        start = end;
    }
    best.and_then(|slice| std::str::from_utf8(slice).ok().map(ToOwned::to_owned))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn combined_resource_and_cosmetic_exceptions_keep_both_scopes() {
        for flag in ["generichide", "elemhide"] {
            let mut matcher = Matcher::new();
            matcher.load(&format!(
                "||news.example^\n@@||news.example^$script,{flag},domain=news.example"
            ));
            let page = "https://news.example/article";
            assert!(!matcher.should_block(
                "https://news.example/app.js",
                page,
                ResourceType::Script
            ));
            assert!(matcher.should_block(
                "https://news.example/image.png",
                page,
                ResourceType::Image
            ));
            assert!(matcher.should_block(
                "https://news.example/app.js",
                "https://other.example/",
                ResourceType::Script
            ));
            let policy = matcher.page_policy(page);
            assert_eq!(policy.generichide, flag == "generichide");
            assert_eq!(policy.elemhide, flag == "elemhide");
            assert!(!policy.document);
        }
        let mut contradictory = Matcher::new();
        contradictory.load("@@||news.example^$document,~document,generichide");
        assert!(!contradictory.page_policy("https://news.example/").document);
        assert!(
            contradictory
                .page_policy("https://news.example/")
                .generichide
        );
        let mut matcher = Matcher::new();
        matcher.load("||news.example^\n@@||news.example^$generichide");
        assert!(matcher.should_block(
            "https://news.example/app.js",
            "https://news.example/",
            ResourceType::Script
        ));
        assert!(matcher.page_policy("https://news.example/").generichide);
    }

    #[test]
    fn root_dots_match_network_and_page_rules_but_paths_are_unchanged() {
        let mut matcher = Matcher::new();
        matcher.load("||ads.example^$domain=publisher.example\r||cdn.example/banner.\r@@||allow.example^$document");
        assert!(matcher.should_block(
            "https://ads.example.:443/x",
            "https://publisher.example./",
            ResourceType::Image
        ));
        assert!(matcher.should_block(
            "https://cdn.example./banner.",
            "https://other.example/",
            ResourceType::Image
        ));
        assert!(!matcher.should_block(
            "https://cdn.example./banner.",
            "https://allow.example./",
            ResourceType::Image
        ));
    }

    #[test]
    fn multiple_root_dots_do_not_become_a_valid_host() {
        let mut matcher = Matcher::new();
        matcher
            .load("||ads.example^\n||cdn.example^$domain=ads.example\n@@||ads.example^$document");
        for dots in ["..", "...", "。.", ".。", "。．"] {
            let url = format!("https://ads.example{dots}:8080/path");
            assert!(
                !matcher.should_block(&url, "", ResourceType::Image),
                "{url}"
            );
            assert!(!matcher.page_policy(&url).document, "{url}");
            assert!(
                !matcher.should_block("https://cdn.example/a", &url, ResourceType::Image),
                "{url}"
            );
            assert_eq!(
                Matcher::explain("||ads.example^", &url, "", ResourceType::Image),
                (None, None)
            );
            assert!(DocumentContext::new(&url).site.is_none());
        }
    }

    #[test]
    fn unsupported_scriptlets_and_empty_domains_cannot_become_network_rules() {
        let mut matcher = Matcher::new();
        matcher.load("||example.test^$domain=\nexample.test#%#test\nexample.test#@%#test");
        assert_eq!(matcher.rule_count(), 0);
    }

    #[test]
    fn negative_resource_types_still_define_a_network_exception() {
        for flag in ["generichide", "elemhide"] {
            let mut matcher = Matcher::new();
            matcher.load(&format!("||ads.example^\n@@||ads.example^$~script,{flag}"));
            let url = "https://ads.example/banner";
            let page = "https://publisher.example/";
            assert!(matcher.should_block(url, page, ResourceType::Script));
            assert!(!matcher.should_block(url, page, ResourceType::Image));
        }
    }

    #[test]
    fn explanation_includes_document_exception_from_its_own_list() {
        let url = "https://ads.example/ad.js";
        let page = "https://news.example.org/article";
        let rule = "@@||news.example.org^$document";
        assert_eq!(
            Matcher::explain(rule, url, page, ResourceType::Script),
            (None, Some(rule.into()))
        );
        assert_eq!(
            Matcher::explain(rule, url, "https://other.example/", ResourceType::Script),
            (None, None)
        );
        assert_eq!(
            Matcher::explain(
                "@@||news.example.org^$generichide",
                url,
                page,
                ResourceType::Script
            ),
            (None, None)
        );
        assert_eq!(
            Matcher::explain(
                &format!("||ads.example^\n{rule}"),
                url,
                page,
                ResourceType::Script
            ),
            (Some("||ads.example^".into()), Some(rule.into()))
        );
    }

    fn reference(pat: &[u8], url: &[u8], end: bool) -> bool {
        match pat.split_first() {
            None => !end || url.is_empty(),
            Some((b'*', rest)) => (0..=url.len()).any(|n| reference(rest, &url[n..], end)),
            Some((b'^', rest)) if url.is_empty() => reference(rest, url, end),
            // Adblock Plus' own character class, transcribed as ranges rather than derived
            // from a predicate, so that redefining `is_separator` cannot silently redefine what
            // this oracle expects. Sharing the definition is how the missing `%` stayed
            // invisible, and a shared predicate would equally hide a wrong one.
            Some((b'^', rest)) => {
                let byte = url[0];
                matches!(byte,
                    0x00..=0x24 | 0x26..=0x2C | 0x2F | 0x3A..=0x40 | 0x5B..=0x5E | 0x60 | 0x7B..=0x7F)
                    && reference(rest, &url[1..], end)
            }
            Some((literal, rest)) => {
                url.first() == Some(literal) && reference(rest, &url[1..], end)
            }
        }
    }

    fn words(alphabet: &[char], depth: usize) -> Vec<String> {
        let mut all = vec![String::new()];
        let mut level = vec![String::new()];
        for _ in 0..depth {
            level = level
                .iter()
                .flat_map(|word| alphabet.iter().map(move |letter| format!("{word}{letter}")))
                .collect();
            all.extend(level.clone());
        }
        all
    }

    /// The fallback bucket is scanned for every request, so it is bounded when a list loads.
    /// These assertions are the calibration: if a change makes the shipped lists approach
    /// either cap, the next list to load would start losing rules.
    #[test]
    fn preset_fixtures_stay_well_inside_the_fallback_caps() {
        let mut matcher = Matcher::new();
        for list in [
            include_str!("../../../validation/fixtures/filter-lists/easylist.txt"),
            include_str!("../../../validation/fixtures/filter-lists/easyprivacy.txt"),
            include_str!("../../../validation/fixtures/filter-lists/easylist-china.txt"),
            include_str!("../../../validation/fixtures/filter-lists/cjx-annoyance.txt"),
            include_str!("../../../validation/fixtures/filter-lists/adguard-mobile-ads.txt"),
            include_str!(
                "../../../validation/fixtures/filter-lists/adguard-mobile-app-banners.txt"
            ),
            include_str!("../../../validation/fixtures/filter-lists/easylist-cookie.txt"),
        ] {
            let stats = matcher.load(list);
            assert_eq!(stats.refused_by_limit, 0);
        }
        let fallback = &matcher.blocking.fallback;
        assert!(
            !fallback.is_empty(),
            "the shipped lists must reach the fallback bucket"
        );
        assert!(
            fallback.len() * 8 < MAX_FALLBACK_RULES,
            "shipped fallback rules: {} of {MAX_FALLBACK_RULES}",
            fallback.len()
        );
        assert!(
            matcher.blocking.fallback_bytes * 8 < MAX_FALLBACK_PATTERN_BYTES,
            "shipped fallback bytes: {} of {MAX_FALLBACK_PATTERN_BYTES}",
            matcher.blocking.fallback_bytes
        );
    }

    /// Anything past a cap is refused while loading and counted, rather than kept and then
    /// skipped for some requests depending on the order the lists happened to load in.
    ///
    /// The count lands in its own field: these rules are refused because the list is longer than
    /// the engine holds, which is a subscription the user can trim, and reporting them as
    /// unsupported syntax would send a bug report looking for a rule the engine cannot express.
    #[test]
    fn wildcard_budgets_are_charged_per_index_key_and_per_rule_set() {
        for prefix in ["||cdn.example/*", "abc*"] {
            let line = format!("{prefix}{}", "0~".repeat(600));
            let mut matcher = Matcher::new();
            let stats = matcher.load(&format!(
                "{line}\n{line}\n@@{line}\ndef*ghi\n||cdn.example^"
            ));
            assert_eq!(stats.refused_by_limit, 1);
            assert_eq!(stats.blocking_rules, 3);
            assert_eq!(stats.exceptions, 1);
        }
    }

    #[test]
    fn fallback_rules_past_a_cap_are_refused_at_load_and_counted_apart_from_syntax() {
        let list: String = (0..500).map(|_| format!("{}\n", "^".repeat(64))).collect();
        let mut matcher = Matcher::new();
        let stats = matcher.load(&list);
        assert!(
            matcher.blocking.fallback_bytes <= MAX_FALLBACK_PATTERN_BYTES,
            "the byte cap must hold: {}",
            matcher.blocking.fallback_bytes
        );
        assert!(stats.refused_by_limit > 0, "the refusal must be reported");
        assert_eq!(
            stats.skipped_unsupported, 0,
            "a capacity refusal is not unsupported syntax"
        );
        assert!(matcher.rule_count() < 500, "refused rules are not retained");
    }

    #[test]
    fn wildcard_pass_agrees_with_exhaustive_reference() {
        let urls = words(&['a', 'b', '/', '.', '%'], 3);
        for pattern in words(&['a', 'b', '*', '^'], 4) {
            for url in &urls {
                for end in [false, true] {
                    assert_eq!(
                        pattern_matches(&pattern, Anchor::Start, end, url),
                        reference(pattern.as_bytes(), url.as_bytes(), end),
                        "start {pattern:?} {url:?} {end}"
                    );
                    let anywhere = (0..=url.len())
                        .any(|start| reference(pattern.as_bytes(), &url.as_bytes()[start..], end));
                    assert_eq!(
                        pattern_matches(&pattern, Anchor::None, end, url),
                        anywhere,
                        "anywhere {pattern:?} {url:?} {end}"
                    );
                }
            }
        }
    }

    /// Compare the optimized row lookup against a brute-force match at each label.
    #[test]
    fn domain_anchor_agrees_with_a_per_boundary_reference() {
        fn reference_domain(pattern: &str, url: &str) -> bool {
            let rest = url
                .strip_prefix("http://")
                .or_else(|| url.strip_prefix("https://"));
            let Some(after_scheme) = rest else {
                return false;
            };
            let authority_end = after_scheme
                .find(['/', '?', '#'])
                .unwrap_or(after_scheme.len());
            let authority = &after_scheme[..authority_end];
            let host_port = authority.rsplit('@').next().unwrap_or(authority);
            let host = host_port
                .strip_prefix('[')
                .and_then(|value| value.find(']').map(|end| &host_port[..end + 2]))
                .unwrap_or_else(|| host_port.split(':').next().unwrap_or(host_port));
            let scheme_len = url.len() - after_scheme.len();
            let host_offset = authority.len() - host_port.len();
            for pos in std::iter::once(0).chain(
                host.bytes()
                    .enumerate()
                    .filter_map(|(i, b)| (b == b'.').then_some(i + 1)),
            ) {
                if reference(
                    pattern.as_bytes(),
                    &url.as_bytes()[scheme_len + host_offset + pos..],
                    false,
                ) {
                    return true;
                }
            }
            false
        }

        let hosts = [
            "example.com",
            "a.example.com",
            "example.com.evil.net",
            "a.a.a.example.com",
            "example.com.",
            "a..b.com",
            "adx.example.com",
            "example.comm",
            // Include host-label starts beyond position zero.
            "adx.com",
            "sub.adx.com",
            "deep.sub.adx.com",
        ];
        let patterns = [
            "example.com",
            "example.com^",
            "example.com/ads",
            "example.com*tracking",
            "example.com*",
            "*example.com^",
            "example.com:8443/ads",
            "ad*.com^",
            "example.comm^",
        ];
        for pattern in patterns {
            // Through the parser, so the pattern under test is the one the engine would hold;
            // the plain-host rewrite that `parse` applies is covered by the ABP cases above.
            let rule = Rule::parse(&format!("||{pattern}")).expect("test pattern must parse");
            assert_eq!(rule.anchor, Anchor::Domain);
            for host in hosts {
                let url = format!("https://{host}/ads/tracking.gif");
                assert_eq!(
                    pattern_matches(&rule.pattern, rule.anchor, rule.anchor_end, &url),
                    reference_domain(&rule.pattern, &url),
                    "domain {:?} (from {pattern:?}) {url:?}",
                    rule.pattern
                );
            }
        }
    }

    #[test]
    fn domain_wildcards_can_end_inside_the_host_or_continue_into_the_path() {
        for (rule, url) in [
            ("||sax*.sina.", "https://sax.sina.com.cn/a.js"),
            ("||adx-*.dbankcloud.", "https://adx-cn.dbankcloud.com/a.js"),
            ("||107.167.16.*.gif", "https://107.167.16.10/ad.gif"),
            (
                "||example.com*tracking",
                "https://example.com.evil.net/path/tracking",
            ),
        ] {
            let mut matcher = Matcher::new();
            matcher.load(rule);
            assert!(
                matcher.should_block(url, "https://news.test/", ResourceType::Image),
                "{rule} must match {url}"
            );
        }
        let mut matcher = Matcher::new();
        matcher.load("||example.com^\n||ad*.test/ads\n||port.test:8443/ads");
        for url in [
            "https://example.com.evil.net/",
            "https://badexample.com/",
            "https://ads.test.evil.net/ads",
            "https://port.test:8444/ads",
            "https://safe.test/?next=https://example.com/",
        ] {
            assert!(
                !matcher.should_block(url, "https://news.test/", ResourceType::Image),
                "must not match {url}"
            );
        }
    }

    /// The separator class stops at `\x7F`, so a byte of a multi-byte character is not one.
    #[test]
    fn a_non_ascii_byte_is_not_a_separator() {
        let mut e = crate::engine::Engine::new();
        e.add_list("/ads^");
        assert!(
            !e.should_block(
                "https://x.example/ads網",
                "https://x.example/",
                ResourceType::Image
            ),
            "`^` must not consume a multi-byte character"
        );
        assert!(e.should_block(
            "https://x.example/ads/",
            "https://x.example/",
            ResourceType::Image
        ));
    }

    #[test]
    fn token_and_domain_indices_agree_with_a_linear_rule_scan() {
        let list = "||example.com^\n||EXAMPLE.com/Case$match-case\n||example.com:8443/ads\n||ad*.test^\n/track*pixel^\nABCdef$match-case\nabc%20def\n*/a*b*c^\n/a^\n@@/allowed*pixel\n@@||safe.example.com^\n@@ABCdef$match-case\n/track$domain=page.test\n";
        let rules: Vec<_> = list
            .lines()
            .filter_map(|line| Rule::parse(line).ok())
            .collect();
        let mut matcher = Matcher::new();
        matcher.load(list);
        for host in [
            "example.com",
            "safe.example.com",
            "EXAMPLE.com",
            "example.com:8443",
            "notexample.com",
            "ads.test",
            "other.test",
        ] {
            for path in [
                "/",
                "/Case",
                "/case",
                "/ads",
                "/prefixABCdefsuffix",
                "/prefixabcdefsuffix",
                "/abc%20def",
                "/tracking-pixel/",
                "/allowed-track-pixel/",
                "/a/b/c/",
                "/a",
                "/track",
            ] {
                let url = format!("https://{host}{path}");
                let normalized_url = canonicalize_url_host(&url);
                let lower = lowercase(&normalized_url);
                for resource in [
                    ResourceType::Script,
                    ResourceType::Image,
                    ResourceType::Media,
                ] {
                    for page in ["https://page.test/", "https://other.test/", ""] {
                        let first_party = extract_host(page).unwrap_or("");
                        let host = extract_host(&lower).unwrap_or("");
                        let third =
                            !first_party.is_empty() && !site_identity::same_site(host, first_party);
                        let matches = |rule: &&Rule| {
                            rule.options_apply(resource, first_party, third)
                                && pattern_matches(
                                    &rule.pattern,
                                    rule.anchor,
                                    rule.anchor_end,
                                    if rule.options.match_case {
                                        normalized_url.as_ref()
                                    } else {
                                        &lower
                                    },
                                )
                        };
                        let expected = rules
                            .iter()
                            .filter(|r| !r.is_exception)
                            .any(|r| matches(&r))
                            && !rules.iter().filter(|r| r.is_exception).any(|r| matches(&r));
                        assert_eq!(
                            matcher.should_block(&url, page, resource),
                            expected,
                            "{url} {page}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn case_sensitive_domain_rules_remain_reachable() {
        let mut matcher = Matcher::new();
        matcher.load("||EXAMPLE.com/Case$match-case");
        assert!(matcher.should_block("https://EXAMPLE.com/Case", "", ResourceType::Script));
        assert!(!matcher.should_block("https://example.com/Case", "", ResourceType::Script));
        assert!(!matcher.should_block("https://EXAMPLE.com/case", "", ResourceType::Script));
    }

    #[test]
    fn idn_url_and_domain_rules_match_all_four_host_spellings() {
        const UNICODE: &str = "例子.测试";
        const PUNYCODE: &str = "xn--fsqu00a.xn--0zwm56d";
        for rule_host in [UNICODE, PUNYCODE] {
            for request_host in [UNICODE, PUNYCODE] {
                let mut domain = Matcher::new();
                domain.load(&format!("||{rule_host}^"));
                assert!(domain.should_block(
                    &format!("https://sub.{request_host}.:8443/banner"),
                    "https://news.test/",
                    ResourceType::Image,
                ));

                let mut paths = Matcher::new();
                paths.load(&format!("||{rule_host}:8443/Case*?Q=值$match-case"));
                assert!(paths.should_block(
                    &format!("https://{request_host}.:8443/CasePath?Q=值"),
                    "https://news.test/",
                    ResourceType::Image,
                ));
                assert!(!paths.should_block(
                    &format!("https://{request_host}:8443/casePath?Q=值"),
                    "https://news.test/",
                    ResourceType::Image,
                ));
                assert!(!paths.should_block(
                    &format!("https://{request_host}:8444/CasePath?Q=值"),
                    "https://news.test/",
                    ResourceType::Image,
                ));
            }
        }
    }

    #[test]
    fn non_domain_patterns_keep_their_previous_host_matching_semantics() {
        let mut matcher = Matcher::new();
        matcher.load("|https://例子.测试/Case$match-case\nhttps://例子.测试/banner.*");
        assert!(matcher.should_block(
            "https://例子.测试/Case",
            "https://news.test/",
            ResourceType::Image,
        ));
        assert!(matcher.should_block(
            "https://例子.测试/banner.js",
            "https://news.test/",
            ResourceType::Image,
        ));
        for url in [
            "https://xn--fsqu00a.xn--0zwm56d/Case",
            "https://xn--fsqu00a.xn--0zwm56d/banner.js",
        ] {
            assert!(!matcher.should_block(url, "https://news.test/", ResourceType::Image));
        }
    }

    #[test]
    fn idn_exceptions_and_page_policy_use_the_same_canonical_host() {
        const UNICODE: &str = "例子.测试";
        const PUNYCODE: &str = "xn--fsqu00a.xn--0zwm56d";
        let mut matcher = Matcher::new();
        matcher.load(&format!(
            "||{UNICODE}:8443/ads/*\n@@||{PUNYCODE}:8443/ads/allow*"
        ));
        for request_host in [UNICODE, PUNYCODE] {
            assert!(matcher.should_block(
                &format!("https://{request_host}.:8443/ads/banner.js"),
                "https://news.test/",
                ResourceType::Image,
            ));
            assert!(!matcher.should_block(
                &format!("https://{request_host}:8443/ads/allow.js"),
                "https://news.test/",
                ResourceType::Image,
            ));
            assert!(!matcher.should_block(
                &format!("https://{request_host}:8444/ads/banner.js"),
                "https://news.test/",
                ResourceType::Image,
            ));
        }
        let mut document = Matcher::new();
        document.load(&format!("@@||{UNICODE}^$document"));
        assert!(
            document
                .page_policy(&format!("https://{PUNYCODE}./"))
                .document
        );
        assert_eq!(
            Matcher::explain(
                &format!("||{UNICODE}^"),
                &format!("https://{PUNYCODE}./banner"),
                "https://news.test/",
                ResourceType::Image,
            )
            .0,
            Some(format!("||{UNICODE}^"))
        );
    }

    #[test]
    fn noncanonical_host_wildcards_keep_the_raw_url_match_view() {
        let mut matcher = Matcher::new();
        matcher.load("||ads例*.测试^$match-case");
        assert!(matcher.should_block(
            "https://ads例x.测试/path",
            "https://news.test/",
            ResourceType::Image,
        ));
        assert!(!matcher.should_block(
            "https://other.测试/path",
            "https://news.test/",
            ResourceType::Image,
        ));
    }

    #[test]
    fn idn_domain_options_match_both_unicode_and_punycode_documents() {
        let mut matcher = Matcher::new();
        matcher.load(
            "||ads.example/banner.js$domain=例子.测试|~例外.测试\n\
             ||tracker.example/pixel.js$domain=~例外.测试\n\
             @@||allow.example^$document,domain=例子.测试",
        );
        // Positive $domain= matches both Unicode and punycode document URLs.
        assert!(matcher.should_block(
            "https://ads.example/banner.js",
            "https://例子.测试/article",
            ResourceType::Script,
        ));
        assert!(matcher.should_block(
            "https://ads.example/banner.js",
            "https://xn--fsqu00a.xn--0zwm56d/article",
            ResourceType::Script,
        ));
        assert!(!matcher.should_block(
            "https://ads.example/banner.js",
            "https://other.example/article",
            ResourceType::Script,
        ));
        // Negated ~$domain= excludes both Unicode and punycode document URLs (no false block).
        assert!(!matcher.should_block(
            "https://tracker.example/pixel.js",
            "https://例外.测试/",
            ResourceType::Script,
        ));
        assert!(!matcher.should_block(
            "https://tracker.example/pixel.js",
            "https://xn--fsq95u.xn--0zwm56d/",
            ResourceType::Script,
        ));
        assert!(matcher.should_block(
            "https://tracker.example/pixel.js",
            "https://example.org/",
            ResourceType::Script,
        ));
        // Document-level page_policy matches Unicode document URL with punycode $domain=.
        assert!(!matcher.page_policy("https://allow.example/").document);
        let mut doc_matcher = Matcher::new();
        doc_matcher.load("@@/page$document,domain=例子.测试");
        assert!(doc_matcher.page_policy("https://例子.测试/page").document);
        assert!(
            doc_matcher
                .page_policy("https://xn--fsqu00a.xn--0zwm56d/page")
                .document
        );
        assert!(
            !doc_matcher
                .page_policy("https://other.example/page")
                .document
        );
    }

    #[test]
    fn redirect_and_redirect_rule_return_stubs_and_honor_exceptions() {
        let mut matcher = Matcher::new();
        matcher.load(
            "||ads.example/sdk.js$script,redirect=noopjs\n\
             ||tracker.example/pixel.gif$image\n\
             ||tracker.example/pixel.gif$image,redirect-rule=1x1.gif\n\
             ||unblocked.example/a.js$script,redirect-rule=noopjs\n\
             @@||ads.example/sdk.js$domain=allowed.example",
        );
        assert_eq!(
            matcher.match_action(
                "https://ads.example/sdk.js",
                "https://news.example/",
                ResourceType::Script,
            ),
            MatchAction::Redirect(crate::rule::RedirectResource::NoopJs)
        );
        assert_eq!(
            matcher.match_action(
                "https://ads.example/sdk.js",
                "https://allowed.example/",
                ResourceType::Script,
            ),
            MatchAction::Allow
        );
        assert_eq!(
            matcher.match_action(
                "https://tracker.example/pixel.gif",
                "https://news.example/",
                ResourceType::Image,
            ),
            MatchAction::Redirect(crate::rule::RedirectResource::PixelGif)
        );
        // redirect-rule alone never blocks an otherwise allowed request.
        assert_eq!(
            matcher.match_action(
                "https://unblocked.example/a.js",
                "https://news.example/",
                ResourceType::Script,
            ),
            MatchAction::Allow
        );
        // $redirect=empty maps to NoopText (empty body), not NoopJs.
        let mut empty_matcher = Matcher::new();
        empty_matcher.load("||beacon.example/x$xhr,redirect=empty");
        assert_eq!(
            empty_matcher.match_action(
                "https://beacon.example/x",
                "https://news.example/",
                ResourceType::XmlHttpRequest,
            ),
            MatchAction::Redirect(crate::rule::RedirectResource::NoopText)
        );
    }

    #[test]
    fn bare_removeparam_rules_scale_past_fallback_cap() {
        let list: String = (0..1200)
            .map(|i| format!("$removeparam=track_{i}\n"))
            .collect();
        let mut matcher = Matcher::new();
        let stats = matcher.load(&list);
        assert_eq!(stats.refused_by_limit, 0);
        assert_eq!(matcher.rule_count(), 1200);
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/p?id=1&track_1199=abc&track_0=xyz",
                &DocumentContext::new("https://shop.example/p"),
                ResourceType::Document,
            ),
            Some("https://shop.example/p?id=1".to_owned())
        );
    }

    #[test]
    fn removeparam_strips_named_or_all_params_and_honors_exceptions() {
        let mut matcher = Matcher::new();
        matcher.load(
            "||shop.example^$removeparam=utm_source\n\
             ||shop.example^$removeparam=fbclid\n\
             ||clean.example^$removeparam\n\
             @@||shop.example/keep^$removeparam=utm_source",
        );
        let ctx = DocumentContext::new("https://shop.example/");
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/item?id=42&utm_source=ad&fbclid=xyz#top",
                &ctx,
                ResourceType::Document,
            ),
            Some("https://shop.example/item?id=42#top".to_owned())
        );
        // Percent-encoded parameter name matches literal $removeparam target.
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/item?id=42&utm%5Fsource=ad",
                &ctx,
                ResourceType::Document,
            ),
            Some("https://shop.example/item?id=42".to_owned())
        );
        // Exception keeps utm_source on /keep while fbclid is still stripped.
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/keep?utm_source=ref&fbclid=xyz",
                &ctx,
                ResourceType::Document,
            ),
            Some("https://shop.example/keep?utm_source=ref".to_owned())
        );
        // Bare $removeparam strips entire query string.
        assert_eq!(
            matcher.clean_url(
                "https://clean.example/p?a=1&b=2#sec",
                &DocumentContext::new("https://clean.example/"),
                ResourceType::Document,
            ),
            Some("https://clean.example/p#sec".to_owned())
        );
        // Non-matching query returns None.
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/item?id=42",
                &ctx,
                ResourceType::Document,
            ),
            None
        );
    }

    #[test]
    fn blocking_match_all_rules_share_fallback_cap_while_removeparam_scales() {
        let mut matcher = Matcher::new();
        let blocking_lines = (0..1_200)
            .map(|i| format!("*$script,domain=site{i}.example"))
            .collect::<Vec<_>>()
            .join("\n");
        let stats = matcher.load(&blocking_lines);
        assert_eq!(stats.blocking_rules, MAX_FALLBACK_RULES);
        assert_eq!(stats.refused_by_limit, 1_200 - MAX_FALLBACK_RULES);

        let mut rp_matcher = Matcher::new();
        let mut rp_lines = (0..1_200)
            .map(|i| format!("$removeparam=track_{i},domain=shop.example"))
            .collect::<Vec<_>>();
        rp_lines.push("/a$removeparam=short_fallback,domain=shop.example".to_owned());
        let rp_stats = rp_matcher.load(&rp_lines.join("\n"));
        assert_eq!(rp_stats.blocking_rules, 1_201);
        assert_eq!(rp_stats.refused_by_limit, 0);
    }

    #[test]
    fn badfilter_disables_matching_rules_in_any_order_and_cleans_adjacent_amp() {
        let mut matcher = Matcher::new();
        // Load $badfilter both before and after its targets, with reordered $domain lists,
        // uppercase option casing, and a duplicate entry that must not inflate exception counts.
        let list = "\
            ||cdn.example/app.js$SCRIPT,domain=b.example|a.example,BADFILTER\n\
            ||cdn.example/app.js$script,domain=a.example|b.example,badfilter\n\
            ||cdn.example/app.js$script,domain=a.example|b.example\n\
            ||tracker.example/ad.js$script,redirect=noopjs\n\
            ||tracker.example/ad.js$script,redirect=noopjs,badfilter\n\
            ||ads.example/banner.png\n\
            @@||ads.example/banner.png\n\
            @@||ads.example/banner.png$badfilter\n\
            ||shop.example^$removeparam=utm_source\n\
            ||shop.example^$removeparam=fbclid\n\
            ||shop.example^$removeparam=fbclid,badfilter";
        let stats = matcher.load(list);
        // 4 unique $badfilter rules + 1 @@ exception = 5 exceptions (duplicate ignored).
        assert_eq!(stats.exceptions, 5);
        let a_ctx = DocumentContext::new("https://a.example/");
        assert_eq!(
            matcher.match_action_context(
                "https://cdn.example/app.js",
                &a_ctx,
                ResourceType::Script
            ),
            MatchAction::Allow
        );
        assert_eq!(
            matcher.match_action_context(
                "https://tracker.example/ad.js",
                &a_ctx,
                ResourceType::Script
            ),
            MatchAction::Allow
        );
        // Exception rule was disabled by @@...$badfilter, so blocking rule applies again.
        assert_eq!(
            matcher.match_action_context(
                "https://ads.example/banner.png",
                &a_ctx,
                ResourceType::Image
            ),
            MatchAction::Block
        );
        // explain honors $BADFILTER (case-insensitive) as well.
        assert_eq!(
            Matcher::explain(
                list,
                "https://cdn.example/app.js",
                "https://a.example/",
                ResourceType::Script
            ),
            (None, None)
        );
        // fbclid was badfiltered while utm_source still strips cleanly without leaving `?`, `?&`, or trailing `&`.
        let shop = DocumentContext::new("https://shop.example/");
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/p?utm_source=ad&&fbclid=1&id=2",
                &shop,
                ResourceType::Document
            ),
            Some("https://shop.example/p?fbclid=1&id=2".to_owned())
        );
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/p?id=2&&&utm_source=ad",
                &shop,
                ResourceType::Document
            ),
            Some("https://shop.example/p?id=2".to_owned())
        );
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/p?&&utm_source=ad&&",
                &shop,
                ResourceType::Document
            ),
            Some("https://shop.example/p".to_owned())
        );
        assert_eq!(
            matcher.clean_url(
                "https://shop.example/p?&&utm_source=ad&&id=2",
                &shop,
                ResourceType::Document
            ),
            Some("https://shop.example/p?id=2".to_owned())
        );
    }
}
