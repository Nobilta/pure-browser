//! Remove network rules rejected by the current parser from a bundled snapshot.
//! Usage: cargo run -p adblock --example compact_list -- <source.txt> <output.txt>
use adblock::{
    engine::list_stats,
    rule::{Rule, SkipReason},
};
use std::{env, fs, io};

fn main() -> io::Result<()> {
    let args: Vec<_> = env::args().skip(1).collect();
    if args.len() != 2 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "expected source and output paths",
        ));
    }
    let original = fs::read_to_string(&args[0])?;
    let mut compact = String::new();
    let mut removed = 0;
    for line in original.split_inclusive('\n') {
        if matches!(Rule::parse(line), Err(SkipReason::Unsupported)) {
            removed += 1;
        } else if !line.starts_with("! Checksum:") && !line.starts_with("! Diff-Path:") {
            // Upstream checksums and incremental patches describe the unmodified file.
            compact.push_str(line);
        }
    }
    let counts = list_stats(&original);
    assert_eq!(counts, list_stats(&compact), "loaded rule counts changed");
    fs::write(&args[1], &compact)?;
    println!(
        "removed={removed} bytes={} -> {} loaded={counts:?}",
        original.len(),
        compact.len()
    );
    Ok(())
}
