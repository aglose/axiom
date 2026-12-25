//! Fast path for a byte-identical, class-only build. Never use the experimental class
//! parser for skip decisions. The JVM supplied both canonical atoms and raw file hashes.
use super::{flag_value, parse_axg, select_tests, sha256_hex16};
use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;
use std::{env, fs, io};

fn verify_tree(root: &Path, dir: &Path, expected: &mut BTreeMap<&str, &str>) -> Option<()> {
    for entry in fs::read_dir(dir).ok()? {
        let entry = entry.ok()?;
        let path = entry.path();
        let kind = entry.file_type().ok()?;
        if kind.is_dir() {
            verify_tree(root, &path, expected)?;
        } else if kind.is_file() && path.extension()? == "class" {
            let relative = path.strip_prefix(root).ok()?.to_str()?.replace('\\', "/");
            if expected.remove(relative.as_str())? != sha256_hex16(&fs::read(path).ok()?) {
                return None;
            }
        } else {
            // Resources, sources, symlinks or special files need JVM discovery.
            return None;
        }
    }
    Some(())
}

fn supported(args: &[String]) -> bool {
    if env::var_os("AXIOM_SELECT_PROFILE").is_some()
        || env::var_os("AXIOM_SELECT_PROFILE_OUT").is_some()
    {
        return false;
    }
    let mut seen = BTreeSet::new();
    let mut input = args.iter().map(String::as_str);
    while let Some(flag) = input.next() {
        if !seen.insert(flag) {
            return false;
        }
        match flag {
            "--repo" | "--golden" | "--out" => {
                if !matches!(input.next(), Some(v) if !v.is_empty() && !v.starts_with("--")) {
                    return false;
                }
            }
            "--native-index" | "--verbose" => {}
            _ => return false,
        }
    }
    seen.contains("--native-index") && seen.contains("--repo") && seen.contains("--golden")
}

pub fn select(args: &[String]) -> Option<io::Result<()>> {
    if !supported(args) {
        return None;
    }
    let golden = flag_value(args, "--golden")?;
    if !golden.ends_with(".axg") {
        return None;
    }
    let repo = flag_value(args, "--repo")?;
    let root = Path::new(&repo);
    if root.is_symlink() {
        return None;
    }
    let (atoms, tests) = parse_axg(Path::new(&golden));
    let mut expected = BTreeMap::new();
    for (key, hash) in &atoms {
        if let Some(path) = key.strip_prefix("NATIVE|") {
            expected.insert(path, hash.as_str());
        } else if !["H:", "M:", "F:", "TDECL:", "DIAG|"]
            .iter()
            .any(|p| key.starts_with(p))
        {
            return None;
        }
    }
    if expected.is_empty() || tests.is_empty() {
        return None;
    }
    verify_tree(root, root, &mut expected)?;
    if !expected.is_empty() {
        return None;
    }
    let (_, selected) = select_tests(&atoms, &tests, &atoms);
    if let Some(path) = flag_value(args, "--out") {
        let body: String = selected.iter().map(|id| format!("{id}\n")).collect();
        if let Some(parent) = Path::new(&path).parent() {
            if let Err(e) = fs::create_dir_all(parent) {
                return Some(Err(e));
            }
        }
        if let Err(e) = fs::write(path, body) {
            return Some(Err(e));
        }
    }
    println!("[axiom-rs] Verified unchanged compiled tree");
    println!(
        "  Changed atoms : 0\n  Total tests   : {}\n  RUN           : {}\n  SKIP          : {}",
        tests.len(),
        selected.len(),
        tests.len() - selected.len()
    );
    if selected.len() <= 30 || args.iter().any(|a| a == "--verbose") {
        for id in selected {
            let rec = &tests[id];
            let reason = if !rec.passed {
                "PREVIOUSLY_FAILED"
            } else if !rec.sealed {
                "UNSEALED"
            } else {
                "EMPTY_WITNESS"
            };
            println!("  -> RUN {id}  [{reason}]");
        }
    }
    Some(Ok(()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_complete_class_trees_and_supported_flags() {
        let root = env::temp_dir().join(format!("axiom-tree-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let file = root.join("Rate.class");
        let digest = sha256_hex16(b"abc");
        let matches = || {
            let mut expected = BTreeMap::from([("Rate.class", digest.as_str())]);
            verify_tree(&root, &root, &mut expected).is_some() && expected.is_empty()
        };
        fs::write(&file, "abc").unwrap();
        assert!(matches());
        fs::write(&file, "abd").unwrap();
        assert!(!matches());
        fs::remove_file(&file).unwrap();
        assert!(!matches());
        fs::remove_dir(root).unwrap();
        let args = ["--native-index", "--golden", "g.axg", "--repo", "build"].map(String::from);
        for extra in [
            "--manifest",
            "--build-status",
            "--profile",
            "--repo",
            "--reasons-out",
        ] {
            let mut extended = args.to_vec();
            extended.extend([extra.to_string(), "x".into()]);
            assert!(!supported(&extended));
        }
    }
}
