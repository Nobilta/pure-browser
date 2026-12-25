use std::{collections::BTreeMap, env, fs, path::PathBuf};

#[derive(Default)]
struct Node {
    label: String,
    flags: u8,
    children: BTreeMap<String, usize>,
}

fn main() {
    println!("cargo:rerun-if-changed=data/rules.txt");
    let mut nodes = vec![Node::default()];
    for (line_number, rule) in include_str!("data/rules.txt").lines().enumerate() {
        let exception = rule.starts_with('!');
        let rule = rule.trim_start_matches('!');
        let wildcard = rule.starts_with("*.");
        let domain =
            idna::domain_to_ascii_strict(rule.trim_start_matches("*.")).unwrap_or_else(|err| {
                panic!(
                    "invalid PSL rule at data/rules.txt:{}: {rule:?}: {err}",
                    line_number + 1
                )
            });
        let name = if wildcard {
            format!("*.{domain}")
        } else {
            domain
        };
        let mut node = 0;
        for label in name.rsplit('.') {
            node = if let Some(&index) = nodes[node].children.get(label) {
                index
            } else {
                let index = nodes.len();
                nodes.push(Node {
                    label: label.into(),
                    ..Node::default()
                });
                nodes[node].children.insert(label.into(), index);
                index
            };
        }
        nodes[node].flags = if exception { 2 } else { 1 };
    }
    // Breadth-first order keeps each node's sorted children contiguous for binary search.
    let mut order = vec![0];
    let mut labels = Vec::new();
    let mut offsets = BTreeMap::<String, u32>::new();
    let mut table = Vec::new();
    let mut index = 0;
    while index < order.len() {
        let node = &nodes[order[index]];
        let offset = *offsets.entry(node.label.clone()).or_insert_with(|| {
            let offset = labels.len() as u32;
            labels.extend_from_slice(node.label.as_bytes());
            offset
        });
        table.extend_from_slice(&offset.to_le_bytes());
        table.push(u8::try_from(node.label.len()).unwrap());
        table.push(
            node.flags
                | if node.children.contains_key("*") {
                    4
                } else {
                    0
                },
        );
        table.extend_from_slice(&u16::try_from(node.children.len()).unwrap().to_le_bytes());
        table.extend_from_slice(&(order.len() as u32).to_le_bytes());
        order.extend(node.children.values());
        index += 1;
    }
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    fs::write(output.join("suffix-nodes.bin"), table).unwrap();
    fs::write(output.join("suffix-labels.bin"), labels).unwrap();
}
