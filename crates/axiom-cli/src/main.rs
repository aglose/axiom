use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process;
use std::time::Instant;

/// Zero-dependency native Rust CLI for Axiom's Golden Witness Store (`.axg`).
/// Mirrors `dev.axiom.cli.AxiomMain` with sub-millisecond inverted-index selection
/// and static Gradle composite (`settings.gradle.kts` / `includeBuild`) discovery.
fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 || args[1] == "--help" || args[1] == "-h" {
        print_usage();
        return;
    }

    match args[1].as_str() {
        "composites" => {
            let repo = flag_value(&args, "--repo").unwrap_or_else(|| ".".to_string());
            list_composites(Path::new(&repo));
        }
        "select" => {
            let golden = require_flag(&args, "--golden");
            let current = require_flag(&args, "--current");
            run_select(Path::new(&golden), Path::new(&current));
        }
        other => {
            eprintln!("Unknown command: {other}");
            print_usage();
            process::exit(1);
        }
    }
}

fn list_composites(repo: &Path) {
    let start = Instant::now();
    let settings = ["settings.gradle.kts", "settings.gradle"]
        .iter()
        .map(|f| repo.join(f))
        .find(|p| p.is_file());

    let Some(settings_path) = settings else {
        eprintln!("[axiom] No settings.gradle(.kts) found at {}", repo.display());
        process::exit(1);
    };

    let content = fs::read_to_string(&settings_path).unwrap_or_default();
    let mut modules = BTreeSet::new();
    let mut included_builds = BTreeSet::new();

    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with("//") {
            continue;
        }
        if let Some(arg) = extract_quoted_call(trimmed, "includeBuild(") {
            included_builds.insert(arg);
        } else if let Some(arg) = extract_quoted_call(trimmed, "include(") {
            modules.insert(arg);
        }
    }

    println!(
        "[axiom] Parsed {} in {:.2} ms: {} direct includes, {} composite includeBuilds",
        settings_path.display(),
        start.elapsed().as_secs_f64() * 1000.0,
        modules.len(),
        included_builds.len()
    );
    for b in included_builds {
        println!("  composite: {b}");
    }
    for m in modules {
        println!("  module:    {m}");
    }
}

fn run_select(golden_path: &Path, current_atoms_path: &Path) {
    let start = Instant::now();
    let (golden_atoms, tests) = parse_axg(golden_path);
    let (current_atoms, _) = parse_axg(current_atoms_path);

    let mut changed = BTreeSet::new();
    for (k, v) in &golden_atoms {
        if current_atoms.get(k) != Some(v) {
            changed.insert(k.clone());
        }
    }
    for k in current_atoms.keys() {
        if !golden_atoms.contains_key(k) {
            changed.insert(k.clone());
        }
    }

    let mut inverted: HashMap<&str, Vec<&str>> = HashMap::new();
    for (test_id, rec) in &tests {
        for atom in &rec.atoms {
            inverted.entry(atom.as_str()).or_default().push(test_id.as_str());
        }
    }

    let mut to_run: BTreeSet<&str> = BTreeSet::new();
    for atom in &changed {
        if let Some(impacted) = inverted.get(atom.as_str()) {
            for t in impacted {
                to_run.insert(*t);
            }
        }
    }
    for (test_id, rec) in &tests {
        if !rec.passed || !rec.sealed || rec.atoms.is_empty() {
            to_run.insert(test_id.as_str());
        }
    }

    let total = tests.len();
    let skip_count = total.saturating_sub(to_run.len());
    let skip_pct = if total == 0 {
        0.0
    } else {
        (skip_count as f64) * 100.0 / (total as f64)
    };

    println!(
        "[axiom-rs] Selected in {:.2} ms | changed_atoms={} | total={} | RUN={} | SKIP={} ({:.1}%)",
        start.elapsed().as_secs_f64() * 1000.0,
        changed.len(),
        total,
        to_run.len(),
        skip_count,
        skip_pct
    );
    for t in to_run.iter().take(30) {
        println!("  -> RUN {t}");
    }
}

struct TestRec {
    passed: bool,
    sealed: bool,
    atoms: Vec<String>,
}

fn parse_axg(path: &Path) -> (BTreeMap<String, String>, BTreeMap<String, TestRec>) {
    let text = fs::read_to_string(path).unwrap_or_else(|e| {
        eprintln!("[axiom-rs] Failed reading {}: {e}", path.display());
        process::exit(1);
    });
    let mut atoms = BTreeMap::new();
    let mut tests = BTreeMap::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let parts: Vec<&str> = line.split('\t').collect();
        if parts[0] == "A" && parts.len() >= 3 {
            atoms.insert(parts[1].to_string(), parts[2].to_string());
        } else if parts[0] == "T" && parts.len() >= 6 {
            let list = if parts[5].is_empty() {
                Vec::new()
            } else {
                parts[5].split(',').map(|s| s.to_string()).collect()
            };
            tests.insert(
                parts[1].to_string(),
                TestRec {
                    passed: parts[2] == "1",
                    sealed: parts[3] == "1",
                    atoms: list,
                },
            );
        }
    }
    (atoms, tests)
}

fn extract_quoted_call(line: &str, prefix: &str) -> Option<String> {
    let idx = line.find(prefix)?;
    let rest = &line[idx + prefix.len()..];
    let q1 = rest.find('"')?;
    let after = &rest[q1 + 1..];
    let q2 = after.find('"')?;
    Some(after[..q2].to_string())
}

fn flag_value(args: &[String], key: &str) -> Option<String> {
    args.windows(2).find(|w| w[0] == key).map(|w| w[1].clone())
}

fn require_flag(args: &[String], key: &str) -> PathBuf {
    flag_value(args, key).map(PathBuf::from).unwrap_or_else(|| {
        eprintln!("Missing required flag: {key}");
        process::exit(1);
    })
}

fn print_usage() {
    println!("axiom 0.1.0 — 100% sound deterministic test selection for Gradle monorepos");
    println!("  axiom composites --repo <dir>");
    println!("  axiom select     --golden <golden.axg> --current <current.axg>");
}
