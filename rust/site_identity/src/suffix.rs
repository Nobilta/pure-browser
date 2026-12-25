//! A compact, allocation-free reversed-label trie of the pinned PSL, including PRIVATE rules.
const NODES: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/suffix-nodes.bin"));
const LABELS: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/suffix-labels.bin"));

fn node(index: usize) -> &'static [u8] {
    &NODES[index * 12..index * 12 + 12]
}
fn number(bytes: &[u8]) -> usize {
    u32::from_le_bytes(bytes.try_into().unwrap()) as usize
}
fn child(index: usize, label: &[u8]) -> Option<usize> {
    let parent = node(index);
    let start = number(&parent[8..12]);
    let count = u16::from_le_bytes([parent[6], parent[7]]) as usize;
    let mut low = start;
    let mut high = start + count;
    while low < high {
        let middle = (low + high) / 2;
        let entry = node(middle);
        let offset = number(&entry[..4]);
        match LABELS[offset..offset + entry[4] as usize].cmp(label) {
            std::cmp::Ordering::Less => low = middle + 1,
            std::cmp::Ordering::Greater => high = middle,
            std::cmp::Ordering::Equal => return Some(middle),
        }
    }
    None
}

/// Input is a canonical ASCII host without a trailing root dot.
pub fn domain(host: &str) -> Option<&str> {
    let mut current = 0;
    let mut consumed = 0;
    let mut suffix = host.rsplit('.').next()?.len(); // PSL's implicit wildcard.
    for label in host.rsplit('.') {
        let next_len = consumed + usize::from(consumed > 0) + label.len();
        if node(current)[5] & 4 != 0 {
            suffix = next_len;
        }
        let Some(next) = child(current, label.as_bytes()) else {
            break;
        };
        match node(next)[5] & 3 {
            1 => suffix = next_len,
            2 => {
                suffix = consumed;
                break;
            }
            _ => {}
        }
        consumed = next_len;
        current = next;
    }
    let prefix = host.get(..host.len().checked_sub(suffix + 1)?)?;
    let root = prefix.rsplit('.').next()?;
    host.get(host.len() - suffix - 1 - root.len()..)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_pinned_rule_and_its_neighbours_match_the_reference() {
        for rule in include_str!("../data/rules.txt").lines() {
            let base = rule.trim_start_matches('!').replace('*', "wildcard");
            let base = idna::domain_to_ascii_strict(&base).unwrap();
            for host in [
                base.clone(),
                format!("probe.{base}"),
                format!("a.b.{base}"),
                format!("{base}.unknown-suffix"),
                format!(
                    "other.{}",
                    base.split_once('.').map_or("invalid", |(_, tail)| tail)
                ),
            ] {
                assert_eq!(domain(&host), psl::domain_str(&host), "{rule}: {host}");
            }
        }
    }
}
