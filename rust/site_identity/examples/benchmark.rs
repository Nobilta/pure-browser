//! Compare the compact PSL with the pinned reference under identical canonicalization.
use std::{hint::black_box, time::Instant};
fn reference(host: &str) -> Option<String> {
    let host = site_identity::canonical_host(host)?;
    psl::domain_str(&host).map(str::to_owned)
}
type Lookup = fn(&str) -> Option<String>;
fn main() {
    let hosts: Vec<_> = include_str!("../data/rules.txt")
        .lines()
        .map(|rule| {
            format!(
                "www.{}",
                rule.trim_start_matches('!').replace('*', "tenant")
            )
        })
        .collect();
    for reverse in [false, true, false, true] {
        let methods: [(&str, Lookup); 2] = if reverse {
            [
                ("compact", site_identity::registrable_domain),
                ("reference", reference),
            ]
        } else {
            [
                ("reference", reference),
                ("compact", site_identity::registrable_domain),
            ]
        };
        for (label, lookup) in methods {
            let start = Instant::now();
            for _ in 0..50 {
                for host in &hosts {
                    black_box(lookup(black_box(host)));
                }
            }
            println!(
                "{label}: {:.1} ns/query ({} names)",
                start.elapsed().as_nanos() as f64 / (50 * hosts.len()) as f64,
                hosts.len()
            );
        }
    }
}
