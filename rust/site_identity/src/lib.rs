//! Filtering site identity, never an origin permission key. PSL includes PRIVATE tenants.
mod suffix;
use std::borrow::Cow;
use std::net::IpAddr;

pub fn canonical_host(host: &str) -> Option<Cow<'_, str>> {
    if host.starts_with('[') {
        let literal = host.strip_prefix('[')?.strip_suffix(']')?;
        return Some(Cow::Owned(
            literal.parse::<std::net::Ipv6Addr>().ok()?.to_string(),
        ));
    }
    if host.contains(':') {
        return Some(Cow::Owned(
            host.parse::<std::net::Ipv6Addr>().ok()?.to_string(),
        ));
    }
    // UTS #46 maps these separators to ASCII dots; strip the root label before strict IDNA.
    let host = host
        .strip_suffix(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}'])
        .unwrap_or(host);
    if host.ends_with(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}']) {
        return None;
    }
    if host.is_empty() || (host.is_ascii() && host.len() > 253) {
        return None;
    }
    if let Ok(address) = host.parse::<IpAddr>() {
        return Some(Cow::Owned(address.to_string()));
    }
    if host.is_ascii()
        && !host.bytes().any(|b| b.is_ascii_uppercase())
        && host.split('.').all(|l| {
            !l.is_empty()
                && !l.starts_with("xn--")
                && l.len() <= 63
                && !l.starts_with('-')
                && !l.ends_with('-')
                && l.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
    {
        return Some(Cow::Borrowed(host));
    }
    idna::uts46::Uts46::new()
        .to_ascii(
            host.as_bytes(),
            idna::AsciiDenyList::STD3,
            idna::uts46::Hyphens::CheckFirstLast,
            idna::uts46::DnsLength::Verify,
        )
        .ok()
}

/// None for IPs, single-label hosts or a public suffix itself.
pub fn registrable_domain(host: &str) -> Option<String> {
    let canonical = canonical_host(host)?;
    if canonical.parse::<IpAddr>().is_ok() {
        return None;
    }
    suffix::domain(&canonical).map(str::to_owned)
}

pub fn same_site(a: &str, b: &str) -> bool {
    let (Some(a), Some(b)) = (canonical_host(a), canonical_host(b)) else {
        return false;
    };
    if a == b {
        return true;
    }
    if a.parse::<IpAddr>().is_ok() || b.parse::<IpAddr>().is_ok() {
        return false;
    }
    match (suffix::domain(&a), suffix::domain(&b)) {
        (Some(a), Some(b)) => a == b,
        _ => false,
    }
}

/// A precomputed document identity; invalid hosts never compare equal to each other.
#[derive(Debug, Clone)]
pub struct SiteKey {
    host: String,
    domain: Option<String>,
}

impl SiteKey {
    pub fn new(host: &str) -> Option<Self> {
        let host = canonical_host(host)?.into_owned();
        let domain = if host.parse::<IpAddr>().is_ok() {
            None
        } else {
            suffix::domain(&host).map(str::to_owned)
        };
        Some(Self { host, domain })
    }

    pub fn contains(&self, host: &str) -> bool {
        let Some(host) = canonical_host(host) else {
            return false;
        };
        self.host == host
            || (self.domain.is_some()
                && host.parse::<IpAddr>().is_err()
                && suffix::domain(&host) == self.domain.as_deref())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cdn_hyphens_ignore_case_and_only_one_root_dot_is_allowed() {
        let lower = "r3---sn-foo.googlevideo.com";
        assert_eq!(
            canonical_host(&lower.to_uppercase()).as_deref(),
            Some(lower)
        );
        assert!(same_site(lower, &lower.to_uppercase()));
        assert_eq!(canonical_host("127.0.0.1.").as_deref(), Some("127.0.0.1"));
        for host in [
            "example.com..",
            "example.com...",
            "example.com。.",
            "127.0.0.1..",
        ] {
            assert_eq!(canonical_host(host), None, "{host}");
        }
    }

    #[test]
    fn brackets_only_wrap_ipv6_literals() {
        assert_eq!(
            canonical_host("[2001:db8::1]").as_deref(),
            Some("2001:db8::1")
        );
        for host in [
            "[127.0.0.1]",
            "[example.org]",
            "[::1].",
            "[::1",
            "::1]",
            "::1.",
        ] {
            assert_eq!(canonical_host(host), None, "{host}");
        }
    }

    #[test]
    fn dns_lengths_apply_to_ascii_labels_after_idna() {
        let host = format!("{}.{}.example", "例".repeat(45), "中".repeat(45));
        assert!(host.len() > 253);
        let canonical = canonical_host(&host).unwrap();
        assert!(canonical.starts_with("xn--"));
        assert!(same_site(&host, &canonical));
        assert_eq!(canonical_host(&"a".repeat(64)), None);
        assert_eq!(canonical_host(&"中".repeat(64)), None);
        assert_eq!(canonical_host(&vec!["a".repeat(63); 4].join(".")), None);
    }

    #[test]
    fn site_boundaries() {
        for (a, b, expected) in [
            ("www.example.com", "cdn.example.com", true),
            ("www.example.co.uk", "cdn.example.co.uk", true),
            ("example.com", "other.com", false),
            ("alice.github.io", "bob.github.io", false),
            ("cdn.alice.github.io", "alice.github.io", true),
            ("a.b.ck", "x.b.ck", false),  // *.ck
            ("www.ck", "a.www.ck", true), // !www.ck
            ("a.city.kawasaki.jp", "b.city.kawasaki.jp", true),
            ("a.kawasaki.jp", "b.kawasaki.jp", false),
            ("127.0.0.1", "127.0.0.2", false),
            ("127.0.0.1", "127.0.0.1", true),
            ("[::1]", "[0:0:0:0:0:0:0:1]", true),
            ("localhost", "sub.localhost", false),
            ("localhost", "localhost", true),
            ("WWW.Example.COM.", "cdn.example.com", true),
            ("www.食狮.com.cn", "cdn.xn--85x722f.com.cn", true),
            ("co.uk", "m.co.uk", false),
            ("", "", false),
            ("bad host", "bad host", false),
        ] {
            assert_eq!(same_site(a, b), expected, "{a} / {b}");
        }
    }
    #[test]
    fn unicode_root_dots_share_the_ascii_site_identity() {
        for dot in ['.', '\u{3002}', '\u{ff0e}', '\u{ff61}'] {
            let host = format!("WWW.Example.COM{dot}");
            assert_eq!(canonical_host(&host).as_deref(), Some("www.example.com"));
            assert_eq!(registrable_domain(&host).as_deref(), Some("example.com"));
            assert!(SiteKey::new("cdn.example.com").unwrap().contains(&host));
            assert!(same_site(&host, "cdn.example.com"));
        }
        assert!(!same_site("alice.github.io。", "bob.github.io"));
    }

    #[test]
    fn public_suffix_is_not_registrable() {
        for host in [
            "com",
            "co.uk",
            "github.io",
            "b.ck",
            "127.0.0.1",
            "[::1]",
            "localhost",
        ] {
            assert_eq!(registrable_domain(host), None, "{host}");
        }
        assert_eq!(
            registrable_domain("m.github.io").as_deref(),
            Some("m.github.io")
        );
        assert_eq!(
            registrable_domain("www.m.github.io").as_deref(),
            Some("m.github.io")
        );
    }
}
