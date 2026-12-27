//! A single parsed filter rule.
//!
//! This is an EasyList *subset*: the network-level syntax a WebView can actually act on
//! from `shouldInterceptRequest`. Cosmetic rules (`##selector`) are parsed only far enough
//! to be recognised and skipped -- hiding elements needs CSS injection, not request
//! blocking, so they are out of scope here and are counted as `skipped` rather than
//! silently dropped.

use std::borrow::Cow;

/// Resource type of a request, matched against `$`-options.
///
/// Mirrors the subset of EasyList option names that map onto something WebView reports.
#[derive(Copy, Clone, PartialEq, Eq, Debug)]
pub enum ResourceType {
    Document,
    Subdocument,
    Script,
    Stylesheet,
    Image,
    Font,
    Media,
    XmlHttpRequest,
    Ping,
    WebSocket,
    Other,
}

impl ResourceType {
    /// Bit used in `RuleOptions::types`. One bit per variant keeps the type filter a single
    /// `u16` test instead of a list walk.
    fn bit(self) -> u16 {
        match self {
            ResourceType::Document => 1 << 0,
            ResourceType::Subdocument => 1 << 1,
            ResourceType::Script => 1 << 2,
            ResourceType::Stylesheet => 1 << 3,
            ResourceType::Image => 1 << 4,
            ResourceType::Font => 1 << 5,
            ResourceType::Media => 1 << 6,
            ResourceType::XmlHttpRequest => 1 << 7,
            ResourceType::Ping => 1 << 8,
            ResourceType::WebSocket => 1 << 9,
            ResourceType::Other => 1 << 10,
        }
    }

    pub fn from_option_name(name: &str) -> Option<ResourceType> {
        match name {
            "document" | "doc" => Some(ResourceType::Document),
            "subdocument" | "frame" => Some(ResourceType::Subdocument),
            "script" => Some(ResourceType::Script),
            "stylesheet" | "css" => Some(ResourceType::Stylesheet),
            "image" => Some(ResourceType::Image),
            "font" => Some(ResourceType::Font),
            "media" => Some(ResourceType::Media),
            "xmlhttprequest" | "xhr" => Some(ResourceType::XmlHttpRequest),
            "ping" | "beacon" => Some(ResourceType::Ping),
            "websocket" => Some(ResourceType::WebSocket),
            "other" => Some(ResourceType::Other),
            _ => None,
        }
    }
}

/// Where a rule's pattern is allowed to sit inside the URL.
#[derive(Copy, Clone, PartialEq, Eq, Hash, Debug)]
pub enum Anchor {
    /// `||example.com/x` -- match at a domain boundary.
    Domain,
    /// `|http://x` -- match at the very start of the URL.
    Start,
    /// bare `foo/bar` -- match anywhere.
    None,
}

/// Safe built-in noop responses for `$redirect=` and `$redirect-rule=`.
/// Ordinals 2..=14 match the JNI action codes returned by `nativeMatchAction`.
#[derive(Copy, Clone, PartialEq, Eq, Hash, Debug)]
#[repr(i32)]
pub enum RedirectResource {
    NoopJs = 2,
    NoopText = 3,
    NoopCss = 4,
    NoopHtml = 5,
    PixelGif = 6,
    PixelPng2x2 = 7,
    NoopJson = 8,
    NoopVast3 = 9,
    PixelPng3x2 = 10,
    PixelPng32x32 = 11,
    NoopVast2 = 12,
    NoopVast4 = 13,
    NoopVmap1 = 14,
}

impl RedirectResource {
    pub fn from_name(raw: &str) -> Option<Self> {
        let base = raw.split(':').next().unwrap_or(raw).trim();
        match base {
            "noopjs" | "noop.js" => Some(Self::NoopJs),
            "nooptext" | "noop.txt" | "empty" => Some(Self::NoopText),
            "noopcss" | "noop.css" => Some(Self::NoopCss),
            "noopframe" | "noop.html" | "subdocument" => Some(Self::NoopHtml),
            "1x1.gif" | "1x1-transparent.gif" => Some(Self::PixelGif),
            "2x2.png" | "2x2-transparent.png" => Some(Self::PixelPng2x2),
            "3x2.png" => Some(Self::PixelPng3x2),
            "32x32.png" => Some(Self::PixelPng32x32),
            "noopjson" | "noop.json" => Some(Self::NoopJson),
            "noopvast" | "noopvast-3.0" => Some(Self::NoopVast3),
            "noopvast-2.0" => Some(Self::NoopVast2),
            "noopvast-4.0" => Some(Self::NoopVast4),
            "noopvmap-1.0" => Some(Self::NoopVmap1),
            _ => None,
        }
    }
}

/// Safe literal query-parameter removal for `$removeparam`.
#[derive(Clone, PartialEq, Eq, Hash, Debug)]
pub enum RemoveParam {
    /// `$removeparam` with no argument strips the entire query string.
    All,
    /// `$removeparam=name` strips parameters whose decoded/raw key equals `name`.
    Exact(String),
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
pub struct RuleOptions {
    /// Type bits this rule applies to. 0 means "any type".
    pub types: u16,
    /// Type bits this rule is explicitly excluded from (`$~script`).
    pub excluded_types: u16,
    /// `$domain=a.com|b.com` -- rule only applies on these first-party domains.
    pub domains: Vec<String>,
    /// `$domain=~a.com` -- rule never applies on these.
    pub excluded_domains: Vec<String>,
    /// `$third-party` / `$~third-party`. `None` means "don't care".
    pub third_party: Option<bool>,
    /// `$match-case` -- pattern is case-sensitive. Rare; default is insensitive.
    pub match_case: bool,
    /// `$document` on an exception whitelists the whole document, not only the document request.
    pub document: bool,
    /// `$generichide` on an exception suppresses generic cosmetic rules on the page.
    pub generichide: bool,
    /// `$elemhide` on an exception suppresses CSS and procedural element hiding on the page (scriptlets follow `$document`).
    pub elemhide: bool,
    /// `$redirect=<resource>` or `$redirect-rule=<resource>`.
    pub redirect: Option<RedirectResource>,
    /// True for `$redirect-rule=`: only supplies a stub when another rule blocks the request.
    pub redirect_rule_only: bool,
    /// `$removeparam` or `$removeparam=<name>`.
    pub removeparam: Option<RemoveParam>,
    /// `$badfilter` -- disables an identical blocking or exception rule from any loaded list.
    pub badfilter: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct Rule {
    /// The pattern with anchors and options stripped, lowercased unless `match_case`.
    pub pattern: String,
    pub anchor: Anchor,
    /// Pattern ended with `|`: must reach the end of the URL.
    pub anchor_end: bool,
    /// `@@` exception -- if this matches, the request is explicitly allowed.
    pub is_exception: bool,
    pub options: RuleOptions,
}

/// Why a line produced no rule. Kept distinct so the load stats can tell "this list had
/// cosmetic rules we ignore" from "this list has syntax we failed on".
#[derive(PartialEq, Eq, Debug)]
pub enum SkipReason {
    Blank,
    Comment,
    Cosmetic,
    Unsupported,
}

impl Rule {
    /// Parse one EasyList line.
    ///
    /// Returns `Err(SkipReason)` for lines that are legitimately not network rules, so the
    /// caller can count them rather than treat them as failures.
    pub fn parse(line: &str) -> Result<Rule, SkipReason> {
        let line = line.trim();
        if line.is_empty() {
            return Err(SkipReason::Blank);
        }
        // `!` is the EasyList comment marker; `[Adblock Plus 2.0]` is the header line.
        if line.starts_with('!') || (line.starts_with('[') && line.ends_with(']')) {
            return Err(SkipReason::Comment);
        }
        // Cosmetic rules: `##sel`, `example.com##sel`, `#@#sel`, `#?#sel`, `#@?#sel`.
        // Checked before option splitting because their selectors can contain `$`.
        if line.contains("#%#") || line.contains("#@%#") {
            return Err(SkipReason::Unsupported);
        }
        if line.contains("##")
            || line.contains("#@#")
            || line.contains("#?#")
            || line.contains("#@?#")
        {
            return Err(SkipReason::Cosmetic);
        }

        let (mut body, is_exception) = match line.strip_prefix("@@") {
            Some(rest) => (rest, true),
            None => (line, false),
        };

        // Split trailing `$options`. Regex-literal rules (`/re/`) are unsupported, and their
        // bodies can contain `$`, so bail before splitting on it.
        if body.starts_with('/') && body.ends_with('/') && body.len() > 1 {
            return Err(SkipReason::Unsupported);
        }
        let mut options = RuleOptions::default();
        if let Some(idx) = body.rfind('$') {
            let (pat, opts) = body.split_at(idx);
            options = parse_options(&opts[1..])?;
            body = pat;
        }
        if body.starts_with('/') && body.ends_with('/') && body.len() > 1 {
            return Err(SkipReason::Unsupported);
        }

        let anchor;
        if let Some(rest) = body.strip_prefix("||") {
            anchor = Anchor::Domain;
            body = rest;
        } else if let Some(rest) = body.strip_prefix('|') {
            anchor = Anchor::Start;
            body = rest;
        } else {
            anchor = Anchor::None;
        }

        let anchor_end = body.ends_with('|');
        if anchor_end {
            body = &body[..body.len() - 1];
        }

        if body.is_empty() {
            if options.removeparam.is_some() && anchor == Anchor::None && !anchor_end {
                body = "*";
            } else {
                return Err(SkipReason::Unsupported);
            }
        }

        // A trailing dot on a plain domain pattern is a literal prefix (`||ads.google.` covers
        // other TLDs), not a DNS root label. Preserve it while canonicalizing the other labels.
        let preserve_root_dot = anchor == Anchor::Domain
            && !anchor_end
            && !body.contains(['/', '^', ':', '*', '?', '#', '@'])
            && body.ends_with(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}']);
        let normalized = if anchor == Anchor::Domain {
            canonicalize_authority_host(body, 0, preserve_root_dot)
        } else {
            Cow::Borrowed(body)
        };
        let mut pattern = if options.match_case {
            normalized.into_owned()
        } else {
            normalized.to_lowercase()
        };

        if pattern.contains("**") {
            let mut star = false;
            pattern.retain(|c| {
                let duplicate = star && c == '*';
                star = c == '*';
                !duplicate
            });
        }

        // A domain anchor only constrains where the match starts, so `||host` also covers
        // hosts that merely begin with `host` at a label boundary: Adblock Plus matches
        // `||ads.com` against `ads.com.example.net`, and EasyPrivacy relies on it for the
        // `||adservice.google.` form that stands in for "any TLD". The trailing `*` states
        // that explicitly and keeps the rule reachable from the token index, since the
        // domain index only finds whole host suffixes.
        if anchor == Anchor::Domain && !anchor_end && is_plain_host(&pattern) {
            pattern.push('*');
        }

        if !is_exception && (options.generichide || options.elemhide) {
            return Err(SkipReason::Unsupported);
        }
        if is_exception && (options.redirect.is_some() || options.redirect_rule_only) {
            return Err(SkipReason::Unsupported);
        }
        if options.removeparam.is_some()
            && (options.redirect.is_some()
                || options.document
                || options.generichide
                || options.elemhide)
        {
            return Err(SkipReason::Unsupported);
        }

        Ok(Rule {
            pattern,
            anchor,
            anchor_end,
            is_exception,
            options,
        })
    }

    /// True if this rule's `$`-options permit it to apply to this request at all.
    ///
    /// Separated from pattern matching because the option test is cheap and rejects most
    /// candidate rules before the (more expensive) wildcard walk runs.
    pub fn options_apply(
        &self,
        resource: ResourceType,
        first_party_domain: &str,
        is_third_party: bool,
    ) -> bool {
        let o = &self.options;

        if o.excluded_types & resource.bit() != 0 {
            return false;
        }
        if o.types != 0 && o.types & resource.bit() == 0 {
            return false;
        }
        self.context_applies(first_party_domain, is_third_party)
    }

    /// Cosmetic flags and resource types are independent scopes in combined exceptions.
    pub fn page_options_apply(&self, first_party_domain: &str, is_third_party: bool) -> bool {
        let o = &self.options;
        (o.generichide
            || o.elemhide
            || (o.document && o.excluded_types & ResourceType::Document.bit() == 0))
            && self.context_applies(first_party_domain, is_third_party)
    }

    fn context_applies(&self, first_party_domain: &str, is_third_party: bool) -> bool {
        let o = &self.options;
        if let Some(want_third) = o.third_party {
            if want_third != is_third_party {
                return false;
            }
        }
        if !o.excluded_domains.is_empty()
            && o.excluded_domains
                .iter()
                .any(|d| domain_matches(first_party_domain, d))
        {
            return false;
        }
        if !o.domains.is_empty()
            && !o
                .domains
                .iter()
                .any(|d| domain_matches(first_party_domain, d))
        {
            return false;
        }
        true
    }
}

/// True if `host` is `domain` or a subdomain of it.
///
/// Compares on a label boundary so `notexample.com` does not match `example.com`.
pub fn domain_matches(host: &str, domain: &str) -> bool {
    if host == domain {
        return true;
    }
    host.len() > domain.len()
        && host.ends_with(domain)
        && host.as_bytes()[host.len() - domain.len() - 1] == b'.'
}

fn parse_options(spec: &str) -> Result<RuleOptions, SkipReason> {
    let mut out = RuleOptions::default();
    for raw_part in spec.split(',') {
        let trimmed = raw_part.trim();
        if trimmed.is_empty() {
            continue;
        }
        let normalized = trimmed.to_ascii_lowercase();
        let raw = normalized.as_str();
        let (negated, name) = match raw.strip_prefix('~') {
            Some(rest) => (true, rest),
            None => (false, raw),
        };
        let original_name = trimmed.strip_prefix('~').unwrap_or(trimmed);

        if name == "document" || name == "doc" {
            if negated {
                out.excluded_types |= ResourceType::Document.bit();
            } else {
                out.document = true;
                out.types |= ResourceType::Document.bit();
            }
            continue;
        }
        if name == "generichide" {
            if negated {
                return Err(SkipReason::Unsupported);
            }
            out.generichide = true;
            continue;
        }
        if name == "elemhide" {
            if negated {
                return Err(SkipReason::Unsupported);
            }
            out.elemhide = true;
            continue;
        }

        if let Some(target) = name.strip_prefix("redirect=") {
            if negated || out.redirect.is_some() {
                return Err(SkipReason::Unsupported);
            }
            let resource = RedirectResource::from_name(target).ok_or(SkipReason::Unsupported)?;
            out.redirect = Some(resource);
            out.redirect_rule_only = false;
            continue;
        }
        if let Some(target) = name.strip_prefix("redirect-rule=") {
            if negated || out.redirect.is_some() {
                return Err(SkipReason::Unsupported);
            }
            let resource = RedirectResource::from_name(target).ok_or(SkipReason::Unsupported)?;
            out.redirect = Some(resource);
            out.redirect_rule_only = true;
            continue;
        }
        if name == "removeparam" {
            if negated || out.removeparam.is_some() {
                return Err(SkipReason::Unsupported);
            }
            out.removeparam = Some(RemoveParam::All);
            continue;
        }
        if name.starts_with("removeparam=") {
            if negated || out.removeparam.is_some() {
                return Err(SkipReason::Unsupported);
            }
            let param = original_name
                .split_once('=')
                .map(|(_, value)| value.trim())
                .unwrap_or("");
            // Reject empty, regex (/.../), negated (~...), or control-character parameter specs.
            if param.is_empty()
                || param.len() > 128
                || param.starts_with('/')
                || param.starts_with('~')
                || param.chars().any(|c| {
                    c.is_control() || c.is_whitespace() || c == '&' || c == '=' || c == '#'
                })
            {
                return Err(SkipReason::Unsupported);
            }
            out.removeparam = Some(RemoveParam::Exact(param.to_owned()));
            continue;
        }

        if let Some(list) = name.strip_prefix("domain=") {
            if negated {
                return Err(SkipReason::Unsupported);
            }
            for d in list.split('|') {
                let d = d.trim();
                if d.is_empty() || d == "~" {
                    return Err(SkipReason::Unsupported);
                }
                let (neg, raw_host) = match d.strip_prefix('~') {
                    Some(rest) => (true, rest),
                    None => (false, d),
                };
                if raw_host.is_empty() {
                    return Err(SkipReason::Unsupported);
                }
                let host = if raw_host.is_ascii() {
                    raw_host.to_ascii_lowercase()
                } else {
                    match site_identity::canonical_host(raw_host) {
                        Some(canonical) => canonical.into_owned(),
                        None => return Err(SkipReason::Unsupported),
                    }
                };
                if neg {
                    out.excluded_domains.push(host);
                } else {
                    out.domains.push(host);
                }
            }
            continue;
        }

        match name {
            "third-party" | "3p" => out.third_party = Some(!negated),
            "match-case" if !negated => out.match_case = true,
            "match-case" => return Err(SkipReason::Unsupported),
            "badfilter" if !negated => out.badfilter = true,
            "badfilter" => return Err(SkipReason::Unsupported),
            // Options that change *how* a response is rewritten rather than whether it is
            // blocked. Accepting them as plain blocks would be wrong, so skip the rule.
            "csp" | "redirect" | "redirect-rule" | "removeparam" | "replace" | "rewrite" => {
                return Err(SkipReason::Unsupported)
            }
            _ => {
                if let Some(t) = ResourceType::from_option_name(name) {
                    if negated {
                        out.excluded_types |= t.bit();
                    } else {
                        out.types |= t.bit();
                    }
                } else if name.starts_with("_") || name.is_empty() {
                    // Anti-adblock padding; ignore.
                } else {
                    // Unknown option: skip rather than over-block on a rule we only
                    // partly understand.
                    return Err(SkipReason::Unsupported);
                }
            }
        }
    }
    // Canonicalize domain lists so `$badfilter` matches rules regardless of `$domain=` order.
    out.domains.sort_unstable();
    out.domains.dedup();
    out.excluded_domains.sort_unstable();
    out.excluded_domains.dedup();
    Ok(out)
}

/// Canonicalize just the authority host of an HTTP(S) URL or URL pattern. Path, query, port,
/// wildcard and separator bytes are outside the replaced range and retain their spelling.
pub(crate) fn canonicalize_url_host(url: &str) -> Cow<'_, str> {
    let authority_start = if url
        .get(..7)
        .is_some_and(|scheme| scheme.eq_ignore_ascii_case("http://"))
    {
        7
    } else if url
        .get(..8)
        .is_some_and(|scheme| scheme.eq_ignore_ascii_case("https://"))
    {
        8
    } else {
        return Cow::Borrowed(url);
    };
    canonicalize_authority_host(url, authority_start, false)
}

fn canonicalize_authority_host(
    value: &str,
    authority_start: usize,
    preserve_root_dot: bool,
) -> Cow<'_, str> {
    let after_start = &value[authority_start..];
    let authority_end = after_start
        .find(['/', '?', '#', '^'])
        .unwrap_or(after_start.len());
    let authority = &after_start[..authority_end];
    let host_port = authority.rsplit('@').next().unwrap_or(authority);
    let host_start = authority_start + authority.len() - host_port.len();
    if host_port.starts_with('[') {
        // Keep IPv6 brackets in the URL; canonical_host intentionally returns bare IP text.
        return Cow::Borrowed(value);
    }
    let host_len = host_port.find(':').unwrap_or(host_port.len());
    let host_end = host_start + host_len;
    let host = &value[host_start..host_end];
    let Some(canonical) = site_identity::canonical_host(host) else {
        // Wildcards and legacy invalid hosts retain the existing byte-wise matching behavior.
        return Cow::Borrowed(value);
    };
    let had_root_dot = host.ends_with(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}']);
    if canonical == host && !(preserve_root_dot && had_root_dot) {
        return Cow::Borrowed(value);
    }
    let mut replacement = String::with_capacity(canonical.len());
    let mut original_labels = host.split(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}']);
    for (index, canonical_label) in canonical.split('.').enumerate() {
        if index != 0 {
            replacement.push('.');
        }
        let original_label = original_labels.next().unwrap_or("");
        let is_punycode = original_label
            .get(..4)
            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("xn--"));
        if original_label.is_ascii()
            && !is_punycode
            && original_label.eq_ignore_ascii_case(canonical_label)
        {
            // The lowercase request view handles ordinary rules. Keep ASCII spelling here so
            // match-case remains case-sensitive while IDN labels still become punycode.
            replacement.push_str(original_label);
        } else {
            replacement.push_str(canonical_label);
        }
    }
    if preserve_root_dot && had_root_dot {
        replacement.push('.');
    }
    let mut normalized = String::with_capacity(value.len() - host.len() + replacement.len());
    normalized.push_str(&value[..host_start]);
    normalized.push_str(&replacement);
    normalized.push_str(&value[host_end..]);
    Cow::Owned(normalized)
}

/// True when a pattern is nothing but a hostname, so the domain anchor is the only thing
/// constraining it. Patterns carrying a path, separator, wildcard or end anchor already
/// pin the host down and must keep their exact meaning.
fn is_plain_host(pattern: &str) -> bool {
    !pattern.is_empty()
        && pattern
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-' | b'_'))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adguard_extended_cosmetic_exception_is_cosmetic_not_network_rule() {
        assert_eq!(
            Rule::parse("example.com#@?#div:contains(ad)"),
            Err(SkipReason::Cosmetic)
        );
        assert_eq!(
            Rule::parse("#@?#.banner:has-text(promo)"),
            Err(SkipReason::Cosmetic)
        );
        assert_eq!(
            Rule::parse("example.com#@?#div:has(.ad)"),
            Err(SkipReason::Cosmetic)
        );
    }

    #[test]
    fn consecutive_wildcards_are_a_single_match_operation() {
        let rule = Rule::parse("@@||Exa***mple.com/Path**^***|$match-case").unwrap();
        assert_eq!(rule.pattern, "Exa*mple.com/Path*^*");
        assert!(rule.anchor_end && rule.is_exception && rule.options.match_case);
        assert_eq!(Rule::parse("****").unwrap().pattern, "*");
    }

    #[test]
    fn domain_option_normalizes_idn_to_punycode() {
        let rule = Rule::parse("||ads.example^$domain=例子.测试|~例外.测试").unwrap();
        assert_eq!(rule.options.domains, vec!["xn--fsqu00a.xn--0zwm56d"]);
        assert_eq!(
            rule.options.excluded_domains,
            vec!["xn--fsq95u.xn--0zwm56d"]
        );
    }

    #[test]
    fn domain_patterns_canonicalize_only_the_authority_host() {
        for (line, expected) in [
            (
                "||Sub.例子.测试:8443/Case*?Q=值$match-case",
                "Sub.xn--fsqu00a.xn--0zwm56d:8443/Case*?Q=值",
            ),
            // A wildcard/legacy host cannot go through IDNA and remains byte-for-byte intact.
            ("||ads例*.测试/Case$match-case", "ads例*.测试/Case"),
        ] {
            let rule = Rule::parse(line).unwrap();
            assert_eq!(rule.pattern, expected, "{line}");
        }
        // The plain-host trailing dot is an EasyList prefix, not a DNS root label.
        assert_eq!(
            Rule::parse("||例子.测试.").unwrap().pattern,
            "xn--fsqu00a.xn--0zwm56d.*"
        );
    }

    #[test]
    fn non_domain_patterns_keep_their_original_host_representation() {
        for (line, expected) in [
            (
                "|HTTPS://例子.测试./Case*|$match-case",
                "HTTPS://例子.测试./Case*",
            ),
            (
                "https://例子.测试/Case*?Q=值$match-case",
                "https://例子.测试/Case*?Q=值",
            ),
        ] {
            assert_eq!(Rule::parse(line).unwrap().pattern, expected, "{line}");
        }
    }
}
