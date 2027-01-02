use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{self, Command};
use std::time::Instant;

mod phase;

/// Version printed by `axiom --version`; the Homebrew formula's test checks it.
const VERSION: &str = "0.18.2";

/// Init scripts `axiom path <name>` can locate, with the file each one names.
const INIT_SCRIPTS: [(&str, &str); 5] = [
    ("shadow-init", "axiom-shadow.init.gradle.kts"),
    ("export-init", "axiom-export.init.gradle.kts"),
    ("graph-init", "axiom-graph.init.gradle.kts"),
    ("filter-init", "axiom-filter.init.gradle.kts"),
    ("build-status-init", "axiom-build-status.init.gradle.kts"),
];

// Use argv[0] before resolving links. Old Actions check the exact version string.
fn command_name() -> &'static str {
    match env::args_os().next().as_deref().and_then(|arg| Path::new(arg).file_name()) {
        Some(name) if name == "axiom" => "axiom",
        _ => "axiomatic",
    }
}

/// Zero-dependency native Rust CLI for Axiomatic (`brew install aglose/tap/axiomatic`).
///
/// Implements:
/// - Pure-Rust JVM `.class` binary parser + canonical SHA-256 hierarchy/field hasher (`hash-class`)
/// - Static Gradle multi-composite & dynamic module graph discovery (`composites`)
/// - Sub-millisecond inverted-index selection (`select`)
/// - Transparent JVM agent/runner dispatch (`snapshot`, `run`, `daemon`, `merge-check`, `replay`)
fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 || args[1] == "--help" || args[1] == "-h" {
        print_usage();
        return;
    }

    match args[1].as_str() {
        "--version" | "-V" => println!("{} {VERSION}", command_name()),
        "path" => {
            let what = args.get(2).map(|s| s.as_str()).unwrap_or("home");
            print_installed_path(what);
        }
        "phase" => process::exit(phase::main(&args[2..])),
        "composites" => {
            let repo = flag_value(&args, "--repo").unwrap_or_else(|| ".".to_string());
            list_composites(Path::new(&repo));
        }
        "hash-class" => {
            let class_path = require_flag(&args, "--file");
            run_hash_class(&class_path);
        }
        "select" => {
            // `--repo <dir>` or `--repo=<dir>`, both of which the JVM select reads
            if flag_value(&args, "--repo").is_some() || args.iter().any(|a| a.starts_with("--repo=")) {
                delegate_to_jvm(&args[1..]);
            } else if let Some(flag) = jvm_only_select_flag(&args) {
                // The native comparison of two .axg files has no build status, manifest or
                // output file: ignoring such a flag would, for --build-status, select on a failed build
                eprintln!("[axiom] {flag} needs the full select: pass --repo <dir> (and --golden), not --current");
                process::exit(1);
            } else {
                let golden = require_flag(&args, "--golden");
                let current = require_flag(&args, "--current");
                run_select(&golden, &current);
            }
        }
        "snapshot" | "run" | "daemon" | "daemon-run" | "merge-check" | "merge-batch" | "test-tasks" | "replay" | "stage1" | "pack" | "graph" | "verify" | "audit" | "delta" | "apply-delta" | "attest" | "promote" | "apksim-promote" | "apksim-baseline" | "apksim-select" | "apksim-verify" => {
            delegate_to_jvm(&args[1..]);
        }
        other => {
            eprintln!("Unknown command: {other}");
            print_usage();
            process::exit(1);
        }
    }
}

/// A flag that only the JVM `select --repo ...` understands, if `args` has one.
fn jvm_only_select_flag(args: &[String]) -> Option<&'static str> {
    const JVM_ONLY: [&str; 11] = [
        "--build-status", "--manifest", "--heavy-out", "--out", "--gradle-filter-out", "--gradle-tasks-out", "--target",
        "--profile", "--profile-out", "--durations-out", "--reasons-out",
    ];
    JVM_ONLY.iter().copied().find(|flag| {
        args.iter().any(|a| a == flag || a.starts_with(&format!("{flag}=")))
    })
}

fn delegate_to_jvm(sub_args: &[String]) {
    let jar = find_agent_jar().unwrap_or_else(|| {
        eprintln!("[axiom] Could not locate axiom-agent-all.jar (set AXIOM_HOME or install via Homebrew).");
        process::exit(1);
    });
    let mut java = Command::new("java");
    // The commands that load every witness of a capture at once may use most of the machine's
    // memory: the JVM's default (a quarter of it) runs out on a large capture. A -Xmx the user
    // sets (JAVA_TOOL_OPTIONS) takes precedence over this.
    if matches!(sub_args.first().map(String::as_str), Some("snapshot" | "pack" | "promote" | "apksim-promote" | "verify" | "audit" | "delta" | "apply-delta")) {
        java.arg("-XX:MaxRAMPercentage=75");
    }
    let status = java
        .arg("-cp")
        .arg(&jar)
        .arg("dev.axiom.cli.AxiomMain")
        .args(sub_args)
        .status()
        .unwrap_or_else(|e| {
            eprintln!("[axiom] Failed launching java: {e}");
            process::exit(1);
        });
    process::exit(status.code().unwrap_or(1));
}

fn find_axiom_home() -> Option<PathBuf> {
    if let Ok(home) = env::var("AXIOM_HOME") {
        let p = PathBuf::from(home);
        if p.is_dir() { return Some(p); }
    }
    if let Ok(exe) = env::current_exe() {
        let resolved = fs::canonicalize(&exe).unwrap_or(exe);
        if let Some(bin_dir) = resolved.parent() {
            if let Some(prefix) = bin_dir.parent() {
                if prefix.join("libexec/axiom-agent-all.jar").is_file() {
                    return Some(prefix.to_path_buf());
                }
            }
        }
    }
    None
}

fn print_installed_path(what: &str) {
    let home = find_axiom_home().unwrap_or_else(|| {
        eprintln!("[axiom] Could not resolve Axiomatic home (set AXIOM_HOME or install via Homebrew).");
        process::exit(1);
    });
    let target = match what {
        "home" => home,
        "agent-jar" => find_agent_jar().unwrap_or_else(|| home.join("libexec/axiom-agent-all.jar")),
        "maven-extension" => maven_extension_path(&home),
        other => match init_script_file(other) {
            Some(file) => init_script_path(&home, file),
            None => {
                let names: Vec<&str> = INIT_SCRIPTS.iter().map(|(name, _)| *name).collect();
                eprintln!("Unknown path target '{other}'. Expected: home | {} | maven-extension | agent-jar", names.join(" | "));
                process::exit(1);
            }
        },
    };
    println!("{}", target.display());
}

/// File name of the init script `axiom path <what>` refers to, if `what` names one.
fn init_script_file(what: &str) -> Option<&'static str> {
    INIT_SCRIPTS.iter().find(|(name, _)| *name == what).map(|(_, file)| *file)
}

/// Homebrew uses share/<formula> (pkgshare). Look under gradle/ in a
/// release tarball or a source checkout.
fn init_script_path(home: &Path, file: &str) -> PathBuf {
    for dir in ["share/axiomatic", "share/axiom"] {
        let pkg = home.join(dir).join(file);
        if pkg.is_file() { return pkg; }
    }
    home.join("gradle").join(file)
}

/// The Maven extension: in `libexec/` when installed, a build output in a source checkout.
fn maven_extension_path(home: &Path) -> PathBuf {
    let built = home.join("jvm/axiom-maven/build/libs/axiom-maven.jar");
    if built.is_file() { built } else { home.join("libexec/axiom-maven.jar") }
}

fn find_agent_jar() -> Option<PathBuf> {
    if let Some(home) = find_axiom_home() {
        for rel in ["libexec/axiom-agent-all.jar", "jvm/axiom-agent/build/libs/axiom-agent-all.jar"] {
            let p = home.join(rel);
            if p.is_file() { return Some(p); }
        }
    }
    None
}

// ---------- Pure-Rust JVM .class Binary Parser & Canonical Semantic Hasher ----------

fn run_hash_class(path: &Path) {
    let start = Instant::now();
    let bytes = fs::read(path).unwrap_or_else(|e| {
        eprintln!("[axiom-rs] Failed reading {}: {e}", path.display());
        process::exit(1);
    });
    match hash_class_bytes(&bytes) {
        Ok(atoms) => {
            for (k, h) in &atoms {
                println!("A\t{k}\t{h}");
            }
            eprintln!("[axiom-rs] Hashed {} atoms from {} in {:.2} ms",
                atoms.len(), path.display(), start.elapsed().as_secs_f64() * 1000.0);
        }
        Err(e) => {
            eprintln!("[axiom-rs] Classfile parse error: {e}");
            process::exit(1);
        }
    }
}

#[derive(Clone)]
enum CpEntry {
    Empty,
    Utf8(String),
    Class(u16),
    Other,
}

pub fn hash_class_bytes(data: &[u8]) -> Result<BTreeMap<String, String>, String> {
    let mut r = Reader::new(data);
    let magic = r.u32()?;
    if magic != 0xCAFE_BABE {
        return Err(format!("Bad JVM class magic: 0x{magic:08x}"));
    }
    let _minor = r.u16()?;
    let _major = r.u16()?;
    let cp_count = r.u16()? as usize;
    let mut cp = vec![CpEntry::Empty; cp_count];

    let mut i = 1;
    while i < cp_count {
        let tag = r.u8()?;
        match tag {
            1 => {
                let len = r.u16()? as usize;
                let s = String::from_utf8_lossy(r.slice(len)?).into_owned();
                cp[i] = CpEntry::Utf8(s);
            }
            7 => {
                let name_idx = r.u16()?;
                cp[i] = CpEntry::Class(name_idx);
            }
            3 | 4 => { r.skip(4)?; cp[i] = CpEntry::Other; }
            5 | 6 => { r.skip(8)?; cp[i] = CpEntry::Other; i += 1; } // 2 slots
            8 | 16 | 19 | 20 => { r.skip(2)?; cp[i] = CpEntry::Other; }
            9 | 10 | 11 | 12 | 17 | 18 => { r.skip(4)?; cp[i] = CpEntry::Other; }
            15 => { r.skip(3)?; cp[i] = CpEntry::Other; }
            other => return Err(format!("Unsupported constant pool tag {other} at index {i}")),
        }
        i += 1;
    }

    let access_flags = r.u16()?;
    let this_idx = r.u16()?;
    let super_idx = r.u16()?;
    let this_name = resolve_class(&cp, this_idx);
    let super_name = if super_idx == 0 { String::new() } else { resolve_class(&cp, super_idx) };

    let iface_count = r.u16()? as usize;
    let mut ifaces = Vec::with_capacity(iface_count);
    for _ in 0..iface_count {
        let idx = r.u16()?;
        ifaces.push(resolve_class(&cp, idx));
    }
    ifaces.sort();

    let mut atoms = BTreeMap::new();

    // Fields -> F:<fqcn>#<name>
    let field_count = r.u16()? as usize;
    for _ in 0..field_count {
        let f_acc = r.u16()?;
        let f_name = resolve_utf8(&cp, r.u16()?);
        let f_desc = resolve_utf8(&cp, r.u16()?);
        let attr_count = r.u16()? as usize;
        for _ in 0..attr_count {
            let _aname = r.u16()?;
            let alen = r.u32()? as usize;
            r.skip(alen)?;
        }
        let payload = format!("{f_acc}|{f_desc}");
        atoms.insert(format!("F:{this_name}#{f_name}"), sha256_hex16(payload.as_bytes()));
    }

    // Methods -> vtable entries for H:<fqcn> + raw bytecode M:<fqcn>#<name><desc>
    let method_count = r.u16()? as usize;
    let mut vtable = Vec::with_capacity(method_count);
    for _ in 0..method_count {
        let m_acc = r.u16()?;
        let m_name = resolve_utf8(&cp, r.u16()?);
        let m_desc = resolve_utf8(&cp, r.u16()?);
        vtable.push(format!("{m_acc}|{m_name}{m_desc}"));

        let mut code_payload = Vec::new();
        code_payload.extend_from_slice(&m_acc.to_be_bytes());
        code_payload.extend_from_slice(m_name.as_bytes());
        code_payload.extend_from_slice(m_desc.as_bytes());

        let attr_count = r.u16()? as usize;
        for _ in 0..attr_count {
            let aname = resolve_utf8(&cp, r.u16()?);
            let alen = r.u32()? as usize;
            let abytes = r.slice(alen)?;
            if aname == "Code" && abytes.len() >= 8 {
                let code_len = u32::from_be_bytes([abytes[4], abytes[5], abytes[6], abytes[7]]) as usize;
                let end = (8 + code_len).min(abytes.len());
                // Hash ONLY the instruction stream (strips LineNumberTable & LocalVariableTable!)
                code_payload.extend_from_slice(&abytes[8..end]);
            }
        }
        atoms.insert(format!("M:{this_name}#{m_name}{m_desc}"), sha256_hex16(&code_payload));
    }

    vtable.sort();
    let hier = format!("{this_name}|{super_name}|{access_flags}|{}|{}", ifaces.join(","), vtable.join(";"));
    atoms.insert(format!("H:{this_name}"), sha256_hex16(hier.as_bytes()));
    Ok(atoms)
}

fn resolve_utf8(cp: &[CpEntry], idx: u16) -> String {
    match cp.get(idx as usize) {
        Some(CpEntry::Utf8(s)) => s.clone(),
        _ => String::new(),
    }
}

fn resolve_class(cp: &[CpEntry], idx: u16) -> String {
    match cp.get(idx as usize) {
        Some(CpEntry::Class(n)) => resolve_utf8(cp, *n),
        _ => String::new(),
    }
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self { Self { data, pos: 0 } }
    fn u8(&mut self) -> Result<u8, String> {
        if self.pos >= self.data.len() { return Err("Unexpected EOF".into()); }
        let v = self.data[self.pos];
        self.pos += 1;
        Ok(v)
    }
    fn u16(&mut self) -> Result<u16, String> {
        let s = self.slice(2)?;
        Ok(u16::from_be_bytes([s[0], s[1]]))
    }
    fn u32(&mut self) -> Result<u32, String> {
        let s = self.slice(4)?;
        Ok(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }
    fn skip(&mut self, n: usize) -> Result<(), String> {
        let _ = self.slice(n)?;
        Ok(())
    }
    fn slice(&mut self, n: usize) -> Result<&'a [u8], String> {
        if self.pos + n > self.data.len() { return Err("Unexpected EOF".into()); }
        let s = &self.data[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }
}

// ---------- Zero-Dependency Pure-Rust SHA-256 (128-bit hex prefix) ----------

fn sha256_hex16(input: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];
    let bit_len = (input.len() as u64) * 8;
    let mut msg = input.to_vec();
    msg.push(0x80);
    while (msg.len() % 64) != 56 { msg.push(0); }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([chunk[i*4], chunk[i*4+1], chunk[i*4+2], chunk[i*4+3]]);
        }
        for i in 16..64 {
            let s0 = w[i-15].rotate_right(7) ^ w[i-15].rotate_right(18) ^ (w[i-15] >> 3);
            let s1 = w[i-2].rotate_right(17) ^ w[i-2].rotate_right(19) ^ (w[i-2] >> 10);
            w[i] = w[i-16].wrapping_add(s0).wrapping_add(w[i-7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g; g = f; f = e; e = d.wrapping_add(t1);
            d = c; c = b; b = a; a = t1.wrapping_add(t2);
        }
        h[0] = h[0].wrapping_add(a); h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c); h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e); h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g); h[7] = h[7].wrapping_add(hh);
    }
    format!("{:08x}{:08x}{:08x}{:08x}", h[0], h[1], h[2], h[3])
}

// ---------- Composites & Fast Selection ----------

fn list_composites(repo: &Path) {
    let start = Instant::now();
    let mut composites = BTreeSet::new();
    let mut modules = BTreeSet::new();

    if let Some(sf) = find_settings(repo) {
        parse_settings(&sf, ".", &mut composites, &mut modules);
    } else if let Ok(entries) = fs::read_dir(repo) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                if let Some(sf) = find_settings(&p) {
                    let label = entry.file_name().to_string_lossy().into_owned();
                    parse_settings(&sf, &label, &mut composites, &mut modules);
                }
            }
        }
    }

    println!(
        "[axiom-rs] Parsed {} in {:.2} ms: {} composite(s), {} module(s)",
        repo.display(),
        start.elapsed().as_secs_f64() * 1000.0,
        composites.len(),
        modules.len()
    );
    for c in composites { println!("  composite: {c}"); }
    for m in modules.iter().take(40) { println!("  module:    {m}"); }
}

fn find_settings(dir: &Path) -> Option<PathBuf> {
    for f in ["settings.gradle.kts", "settings.gradle"] {
        let p = dir.join(f);
        if p.is_file() { return Some(p); }
    }
    None
}

fn parse_settings(sf: &Path, label: &str, composites: &mut BTreeSet<String>, modules: &mut BTreeSet<String>) {
    composites.insert(label.to_string());
    let content = fs::read_to_string(sf).unwrap_or_default();
    for line in content.lines() {
        let t = line.trim();
        if t.starts_with("//") { continue; }
        if let Some(b) = extract_quoted_call(t, "includeBuild(") {
            composites.insert(b);
        } else if let Some(m) = extract_quoted_call(t, "include(") {
            if !m.contains('$') { modules.insert(format!("{label}:{m}")); }
        }
    }
}

fn is_task_metadata_atom(key: &str) -> bool {
    key.starts_with("TENV_TASK|") || key.starts_with("TENV_ENTRY|")
}

/// Name prefixes of the classes that never get probes: `IGNORED_PREFIXES` of the agent's `AxiomClassTransformer`.
/// A test below compares the two lists.
const NEVER_RECORDED_PREFIXES: &[&str] = &[
    "java/", "javax/", "sun/", "jdk/", "com/sun/",
    "dev/axiom/", "org/objectweb/asm/",
    "org/jacoco/", "com/vladium/emma/rt/",
    "org/gradle/", "worker/org/gradle/", "org/apache/maven/surefire/",
    "org/junit/", "junit/",
    "kotlin/", "kotlinx/", "org/jetbrains/kotlin/", "_COROUTINE/",
    "org/robolectric/", "net/bytebuddy/", "io/mockk/", "org/mockito/",
    "androidx/test/", "com/android/tools/", "org/hamcrest/",
    "org/slf4j/", "ch/qos/logback/",
    "org/testng/", "org/spockframework/", "spock/",
    "io/kotest/core/", "io/kotest/engine/", "io/kotest/runner/", "io/kotest/framework/", "io/kotest/common/",
    "io/kotest/mpp/",
    "org/codehaus/groovy/reflection/", "org/codehaus/groovy/vmplugin/",
    "org/codehaus/groovy/runtime/m12n/ExtensionModuleScanner",
    "org/codehaus/groovy/runtime/callsite/", "groovy/lang/GroovyClassLoader",
    "io/github/classgraph/", "nonapi/io/github/classgraph/",
];

/// Parts of a class name that keep probes out of the class: `shouldInstrument` of the same class.
const NEVER_RECORDED_PARTS: &[&str] = &["$$Lambda", "$MockitoMock$", "$Subclass"];

/// Whether no witness can name `atom`, so that a change to it says nothing about who depends on it. Like
/// `AxiomClassTransformer.isNeverRecorded`, but without its few exceptions (`kotlin/io/path/`,
/// `org/spockframework/mock/`), which only select more.
fn is_never_recorded(atom: &str) -> bool {
    if atom.starts_with("TSCAN:") { return true; }
    let Some(name) = ["M:", "F:", "H:"].iter().find_map(|kind| atom.strip_prefix(kind)) else { return false };
    let class = name.split('#').next().unwrap_or(name);
    NEVER_RECORDED_PREFIXES.iter().any(|prefix| class.starts_with(prefix))
        || NEVER_RECORDED_PARTS.iter().any(|part| class.contains(part))
}

fn select_tests<'a>(
    golden_atoms: &BTreeMap<String, String>,
    tests: &'a BTreeMap<String, TestRec>,
    current_atoms: &'a BTreeMap<String, String>,
) -> (BTreeSet<String>, BTreeSet<&'a str>) {
    let mut changed = BTreeSet::new();
    for (k, v) in golden_atoms {
        if is_task_metadata_atom(k) { continue; }
        if current_atoms.get(k) != Some(v) { changed.insert(k.clone()); }
    }
    for k in current_atoms.keys() {
        if is_task_metadata_atom(k) { continue; }
        if !golden_atoms.contains_key(k) { changed.insert(k.clone()); }
    }

    let mut inverted: HashMap<&str, Vec<&str>> = HashMap::new();
    let mut tests_by_class: HashMap<&str, Vec<&str>> = HashMap::new();
    for (test_id, rec) in tests {
        for atom in &rec.atoms {
            inverted.entry(atom.as_str()).or_default().push(test_id.as_str());
        }
        if let Some((cls, _)) = test_id.split_once('#') {
            tests_by_class.entry(cls).or_default().push(test_id.as_str());
        }
    }

    let mut to_run: BTreeSet<&str> = BTreeSet::new();
    if changed.iter().any(|atom| is_never_recorded(atom)) {
        to_run.extend(tests.keys().map(String::as_str));
    }
    for atom in &changed {
        if let Some(impacted) = inverted.get(atom.as_str()) {
            for t in impacted { to_run.insert(*t); }
        }
    }
    for (test_id, rec) in tests {
        let has_non_task_atom = rec.atoms.iter().any(|a| {
            !a.starts_with("TASK:") && !a.starts_with("TASK_RES:") && !a.starts_with("TMEM:") && !is_task_metadata_atom(a)
        });
        if !rec.passed || !rec.sealed || !has_non_task_atom {
            to_run.insert(test_id.as_str());
        }
    }
    for (k, cur_hash) in current_atoms {
        if let Some(tid) = k.strip_prefix("TDECL:") {
            if let Some((cls, _)) = tid.split_once('#') {
                tests_by_class.entry(cls).or_default().push(tid);
            }
            if !tests.contains_key(tid) {
                let gold_hash = golden_atoms.get(k);
                let decl_changed = gold_hash != Some(cur_hash);
                let class_or_outer_changed = tid.split_once('#').map(|(cls, _)| {
                    let mut cur = cls;
                    loop {
                        let h_key = format!("H:{}", cur.replace('.', "/"));
                        if changed.contains(&h_key) {
                            return true;
                        }
                        match cur.rfind('$') {
                            Some(pos) if pos > 0 => cur = &cur[..pos],
                            _ => return false,
                        }
                    }
                }).unwrap_or(false);
                if decl_changed || class_or_outer_changed {
                    to_run.insert(tid);
                }
            }
        }
    }
    // HEIR:<taskId>|<test class>|<testId>: a test class inherits the @Nested class of a test, whose id does not name it
    for k in &changed {
        let Some(rest) = k.strip_prefix("HEIR:") else { continue };
        let Some(tid) = rest.splitn(3, '|').nth(2) else { continue };
        if let Some((current, _)) = current_atoms.get_key_value(k) {
            to_run.insert(&current[current.len() - tid.len()..]);
        } else if let Some((recorded, _)) = tests.get_key_value(tid) {
            to_run.insert(recorded.as_str());
        }
    }
    for (k, cur_hash) in current_atoms {
        // SOLE: a condition too, but no other class of the task has the test, so a recorded run there is its own
        if k.starts_with("HEIR:") && (cur_hash.starts_with("COND:") || cur_hash.starts_with("SOLE:")) {
            let mut parts = k["HEIR:".len()..].splitn(3, '|');
            if let (Some(task_id), Some(tid)) = (parts.next(), parts.nth(1)) {
                let task_atom = format!("TASK:{task_id}");
                let recorded = tests.get(tid).is_some_and(|r| r.atoms.contains(&task_atom));
                if cur_hash.starts_with("COND:") || !recorded { to_run.insert(tid); }
            }
        }
        if let Some(rest) = k.strip_prefix("TMEM:") {
            if let Some((task_id, tid)) = rest.split_once('|') {
                // Per-method TMEM:<taskId>|<testId> -> <discoveryHash>
                let task_atom = format!("TASK:{task_id}");
                let gold_hash = golden_atoms.get(k);
                let is_new_member = gold_hash.is_none();
                let tmem_changed = gold_hash != Some(cur_hash);
                let env_conditional = cur_hash.starts_with("COND:");
                let task_changed = changed.contains(&task_atom) || !golden_atoms.contains_key(&task_atom);
                if is_new_member {
                    to_run.insert(tid);
                } else if tmem_changed || task_changed || env_conditional {
                    let witnessed_in_task = tests.get(tid)
                        .map(|r| r.atoms.iter().any(|a| a == &task_atom))
                        .unwrap_or(false);
                    if !witnessed_in_task {
                        to_run.insert(tid);
                    }
                }
            } else if let Some((task_id, cls)) = rest.split_once('#') {
                // Legacy class-level TMEM:<taskId>#<className>
                let task_atom = format!("TASK:{task_id}");
                let is_new_member = !golden_atoms.contains_key(k);
                let task_changed = changed.contains(&task_atom) || !golden_atoms.contains_key(&task_atom);
                if let Some(class_tests) = tests_by_class.get(cls) {
                    for t in class_tests {
                        if is_new_member || (task_changed && !tests.get(*t).map(|r| r.atoms.iter().any(|a| a == &task_atom)).unwrap_or(false)) {
                            to_run.insert(*t);
                        }
                    }
                }
            }
        }
    }
    (changed, to_run)
}

fn run_select(golden_path: &Path, current_atoms_path: &Path) {
    let start = Instant::now();
    let (golden_atoms, tests) = parse_axg(golden_path);
    let (current_atoms, _) = parse_axg(current_atoms_path);
    let (changed, to_run) = select_tests(&golden_atoms, &tests, &current_atoms);

    let total = tests.len();
    let skip_count = total.saturating_sub(to_run.len());
    let skip_pct = if total == 0 { 0.0 } else { (skip_count as f64) * 100.0 / (total as f64) };
    println!(
        "[axiom-rs] Selected in {:.2} ms | changed_atoms={} | total={} | RUN={} | SKIP={} ({:.1}%)",
        start.elapsed().as_secs_f64() * 1000.0, changed.len(), total, to_run.len(), skip_count, skip_pct
    );
    for t in to_run.iter().take(30) { println!("  -> RUN {t}"); }
}

struct TestRec { passed: bool, sealed: bool, atoms: Vec<String> }

/// Inverse of the JVM's `AxiomMain.encodeField`: a parameterized test name can hold a tab or a line end.
fn decode_field(field: &str) -> String {
    if !field.contains('%') { return field.to_string(); }
    // `%25` last: every other `%` starts an escape
    field.replace("%09", "\t").replace("%0A", "\n").replace("%0D", "\r").replace("%25", "%")
}

fn parse_axg(path: &Path) -> (BTreeMap<String, String>, BTreeMap<String, TestRec>) {
    let text = fs::read_to_string(path).unwrap_or_else(|e| {
        eprintln!("[axiom-rs] Failed reading {}: {e}", path.display());
        process::exit(1);
    });
    let mut atoms = BTreeMap::new();
    let mut tests = BTreeMap::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') { continue; }
        let parts: Vec<&str> = line.split('\t').collect();
        if parts[0] == "A" && parts.len() == 3 && !parts[1].is_empty() && !parts[2].is_empty() {
            atoms.insert(decode_field(parts[1]), parts[2].to_string());
        } else if parts[0] == "T" && parts.len() == 6 && !parts[1].is_empty()
            && matches!(parts[2], "0" | "1") && matches!(parts[3], "0" | "1")
            && parts[4].parse::<i64>().is_ok() {
            // Atoms can hold a comma (a Kotlin test named `a, b`), which is percent-encoded too
            let list = if parts[5].is_empty() {
                Vec::new()
            } else {
                parts[5].split(',').map(|s| decode_field(&s.replace("%2C", ","))).collect()
            };
            tests.insert(decode_field(parts[1]), TestRec { passed: parts[2] == "1", sealed: parts[3] == "1", atoms: list });
        }
    }
    let header = format!("#AXIOM-GOLDEN-V4 {} {}", atoms.len(), tests.len());
    if !text.ends_with('\n') || text.lines().next() != Some(header.as_str())
        || text.lines().count() != atoms.len() + tests.len() + 1 {
        eprintln!("[axiom-rs] {} was written by another Axiomatic version or is incomplete. Run a full capture and `{} snapshot` with this version.", path.display(), command_name());
        process::exit(1);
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
    let command = command_name();
    println!("{command} {VERSION} — {}", env!("CARGO_PKG_DESCRIPTION"));
    println!("  {command} path        <home|shadow-init|export-init|graph-init|filter-init|build-status-init|maven-extension|agent-jar>");
    println!("  {command} composites  --repo <dir>");
    println!("  {command} hash-class  --file <Foo.class>");
    println!("  {command} select      --golden <golden.axg> --current <current.axg>");
    println!("  {command} select      --repo <dir> --golden <golden.axb> [--manifest <tsv>] [--build-status <file>] [--out <file>] [--heavy-out <file>]");
    println!("  {command} run         --manifest <tsv> [--tests ALL|@file|ids] [--build-status <file>] [--lane all|fast|heavy]");
    println!("                    [--stop-build-daemons] [--memory-budget <size>] [--allow-unmatched]");
    println!("  {command} verify      --repo <dir> --golden <golden.axb> --actual-witness-dir <dir>");
    println!("  {command} audit       --manifest <classpaths.tsv> --golden <golden.axb> [--sample 100] [--packages a.b] [--out <dir>]");
    println!("  {command} phase       --name <phase> [--log <file>] -- <command> [args...]   (records wall time and memory of one CI step)");
    println!("  {command} phase report [--log <file>] [--format text|markdown]");
    println!("  {command} promote | apksim-promote --repo DIR --golden FILE --inventory IDS --build-status FILE --target-revision SHA --results-revision FILE --out NEW_DIR");
    println!("      promote: --witness-dir DIR [--manifest FILE] [--target NAME]");
    println!("      apksim-promote: --baseline FILE --deps FILE --target NAME --variant NAME --base-revision SHA --diff-file FILE [--fresh-deps FILE --xml FILE_OR_DIR] [--required IDS]");
    println!("  {command} apksim-baseline --golden FILE --deps FILE --base-revision SHA --target NAME --variant NAME --out FILE");
    println!("  {command} apksim-select --repo DIR --golden FILE --deps FILE [--inventory IDS] [--out FILTER] [--report FILE --target-revision SHA]");
    println!("                      [--baseline FILE --base-revision SHA --target NAME --variant NAME] [--strict-build-files --diff-file FILE]");
    println!("                      [--required IDS] [--max-cases N] [--max-time-ms N] [--durations TSV]");
    println!("  {command} apksim-verify --report FILE --xml FILE_OR_DIR --target-revision SHA [--strict|--report-only] [--compare IDS] [--wall-ms N] [--out FILE]");
    println!("  {command} <snapshot|stage1|pack|graph|daemon|daemon-run|merge-batch|merge-check|replay|delta|apply-delta|attest> [flags]");
    println!("Exit codes: 0 ok | 1 test failures, requested tests that did not run, incomplete verification or error | 2 verify found soundness violations or audit an incomplete witness | 3 build status refused | 4 select --manifest: a selected test has no test task");
}

#[cfg(test)]
mod tests {
    use super::{jvm_only_select_flag, parse_axg};

    #[test]
    fn golden_atoms_with_a_comma_are_decoded() {
        let path = std::env::temp_dir().join(format!("axiom-comma-{}.axg", std::process::id()));
        std::fs::write(&path, "#AXIOM-GOLDEN-V4 1 2\nA\tM:demo/T#a, b()V\th\nT\tdemo.T#a, b\t1\t1\t5\tM:demo/T#a%2C b()V,H:demo/T,M:x#100%25()V\nT\tdemo.T#c[1%0A2%093%0D4%2509]\t1\t1\t5\tH:demo/T\n").unwrap();
        let (atoms, tests) = parse_axg(&path);
        std::fs::remove_file(&path).ok();
        assert!(atoms.contains_key("M:demo/T#a, b()V"));
        assert_eq!(vec!["M:demo/T#a, b()V", "H:demo/T", "M:x#100%()V"], tests["demo.T#a, b"].atoms);
        assert!(tests.contains_key("demo.T#c[1\n2\t3\r4%09]"));
    }

    #[test]
    fn native_select_refuses_flags_it_would_ignore() {
        let args = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert_eq!(None, jvm_only_select_flag(&args(&["axiom", "select", "--golden", "g.axg", "--current", "c.axg"])));
        assert_eq!(Some("--build-status"),
            jvm_only_select_flag(&args(&["axiom", "select", "--golden", "g", "--current", "c", "--build-status", "s.txt"])));
        assert_eq!(Some("--manifest"), jvm_only_select_flag(&args(&["axiom", "select", "--manifest=m.tsv"])));
    }

    use super::*;

    #[test]
    fn the_maven_extension_is_found_installed_and_in_a_checkout() {
        let home = std::env::temp_dir().join(format!("axiom-maven-home-{}", std::process::id()));
        assert_eq!(maven_extension_path(&home), home.join("libexec/axiom-maven.jar"));
        let built = home.join("jvm/axiom-maven/build/libs/axiom-maven.jar");
        fs::create_dir_all(built.parent().unwrap()).unwrap();
        fs::write(&built, "").unwrap();
        let found = maven_extension_path(&home);
        fs::remove_dir_all(&home).ok();
        assert_eq!(found, built);
    }

    #[test]
    fn every_packaged_init_script_has_a_path_name() {
        assert_eq!(init_script_file("build-status-init"), Some("axiom-build-status.init.gradle.kts"));
        assert_eq!(init_script_file("export-init"), Some("axiom-export.init.gradle.kts"));
        assert_eq!(init_script_file("nope"), None);
        // Each name must match a script in gradle/, which release.yml packages as gradle/*.init.gradle.kts.
        let gradle_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../gradle");
        for (name, file) in INIT_SCRIPTS {
            assert!(gradle_dir.join(file).is_file(), "{name}: gradle/{file} does not exist");
        }
    }

    #[test]
    fn init_script_path_prefers_the_homebrew_location() {
        let home = env::temp_dir().join(format!("axiom-cli-test-{}", process::id()));
        let _ = fs::remove_dir_all(&home);
        fs::create_dir_all(home.join("gradle")).unwrap();
        let file = "axiom-build-status.init.gradle.kts";
        assert_eq!(init_script_path(&home, file), home.join("gradle").join(file));
        fs::create_dir_all(home.join("share/axiom")).unwrap();
        fs::write(home.join("share/axiom").join(file), "").unwrap();
        assert_eq!(init_script_path(&home, file), home.join("share/axiom").join(file));
        let _ = fs::remove_dir_all(&home);
    }

    #[test]
    fn sha256_matches_standard_vector() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223...
        assert_eq!(sha256_hex16(b"abc"), "ba7816bf8f01cfea414140de5dae2223");
    }

    #[test]
    fn parses_minimal_jvm_classfile_and_detects_vtable_changes() {
        let mut class_bytes = Vec::new();
        class_bytes.extend_from_slice(&0xCAFE_BABEu32.to_be_bytes());
        class_bytes.extend_from_slice(&0u16.to_be_bytes()); // minor
        class_bytes.extend_from_slice(&61u16.to_be_bytes()); // major (Java 17)
        class_bytes.extend_from_slice(&5u16.to_be_bytes()); // cp_count = 5 (indices 1..4)
        // #1 Utf8 "com/demo/Foo"
        class_bytes.push(1); class_bytes.extend_from_slice(&12u16.to_be_bytes()); class_bytes.extend_from_slice(b"com/demo/Foo");
        // #2 Class #1
        class_bytes.push(7); class_bytes.extend_from_slice(&1u16.to_be_bytes());
        // #3 Utf8 "java/lang/Object"
        class_bytes.push(1); class_bytes.extend_from_slice(&16u16.to_be_bytes()); class_bytes.extend_from_slice(b"java/lang/Object");
        // #4 Class #3
        class_bytes.push(7); class_bytes.extend_from_slice(&3u16.to_be_bytes());
        class_bytes.extend_from_slice(&0x0021u16.to_be_bytes()); // ACC_PUBLIC | ACC_SUPER
        class_bytes.extend_from_slice(&2u16.to_be_bytes()); // this = #2
        class_bytes.extend_from_slice(&4u16.to_be_bytes()); // super = #4
        class_bytes.extend_from_slice(&0u16.to_be_bytes()); // interfaces = 0
        class_bytes.extend_from_slice(&0u16.to_be_bytes()); // fields = 0
        class_bytes.extend_from_slice(&0u16.to_be_bytes()); // methods = 0

        let atoms = hash_class_bytes(&class_bytes).expect("valid classfile");
        assert!(atoms.contains_key("H:com/demo/Foo"));
    }

    #[test]
    fn native_select_schedules_task_only_empty_witness_and_new_tmem_members() {
        let mut golden_atoms = BTreeMap::new();
        golden_atoms.insert("TASK:app:testDebug".to_string(), "aaaa".to_string());
        golden_atoms.insert("TMEM:app:testDebug|com.ex.A#ok".to_string(), "d1".to_string());
        golden_atoms.insert("TMEM:app:testDebug|com.ex.Jup#enabled".to_string(), "d2".to_string());
        golden_atoms.insert("TMEM:app:testDebug|com.ex.Tagged#slow".to_string(), "d3".to_string());
        golden_atoms.insert("H:com/ex/A".to_string(), "1111".to_string());

        let mut tests = BTreeMap::new();
        tests.insert("com.ex.A#ok".to_string(), TestRec {
            passed: true,
            sealed: true,
            atoms: vec!["H:com/ex/A".to_string(), "TASK:app:testDebug".to_string()],
        });
        tests.insert("com.ex.Empty#t".to_string(), TestRec {
            passed: true,
            sealed: true,
            atoms: vec!["TASK:app:testDebug".to_string()],
        });

        let mut current_atoms = golden_atoms.clone();
        // 1. Second task added for existing witnessed test
        current_atoms.insert("TASK:app:testSecond".to_string(), "bbbb".to_string());
        current_atoms.insert("TMEM:app:testSecond|com.ex.A#ok".to_string(), "d1".to_string());
        // 2. Existing task config changed (e.g. re-enabling Jupiter engine) with unchanged TMEM key
        current_atoms.insert("TASK:app:testDebug".to_string(), "aaaa2".to_string());
        // 3. Source-level discovery annotation change on unwitnessed test
        current_atoms.insert("TMEM:app:testDebug|com.ex.Tagged#slow".to_string(), "d3_changed".to_string());
        // 4. Newly added inherited test method (no TDECL:)
        current_atoms.insert("TMEM:app:testDebug|com.ex.Sub#newInherited".to_string(), "d4".to_string());

        let (_, to_run) = select_tests(&golden_atoms, &tests, &current_atoms);
        assert!(to_run.contains("com.ex.Empty#t"), "task-only empty witness must run");
        assert!(to_run.contains("com.ex.A#ok"), "new TMEM: membership must schedule existing test");
        assert!(to_run.contains("com.ex.Jup#enabled"), "TASK: change must schedule unwitnessed TMEM: test");
        assert!(to_run.contains("com.ex.Tagged#slow"), "TMEM: hash change must schedule unwitnessed test");
        assert!(to_run.contains("com.ex.Sub#newInherited"), "new inherited TMEM: test must run");

        // An existing test class starts or stops to inherit the nested class of a recorded test
        let nested = "com.ex.Contract$Shared#one";
        let heir = format!("HEIR:app:testDebug|com.ex.FeeTest|{nested}");
        let atoms: BTreeMap<_, _> = [("TASK:app:testDebug".to_string(), "t".to_string()), ("H:a".to_string(), "h".to_string())].into();
        let tests: BTreeMap<_, _> = [(nested.to_string(), TestRec {
            passed: true, sealed: true, atoms: vec!["H:a".to_string(), "TASK:app:testDebug".to_string()] })].into();
        let mut inherited = atoms.clone();
        inherited.insert(heir, "d".to_string());
        assert!(select_tests(&atoms, &tests, &atoms).1.is_empty());
        assert!(select_tests(&inherited, &tests, &inherited).1.is_empty());
        assert!(select_tests(&atoms, &tests, &inherited).1.contains(nested));
        assert!(select_tests(&inherited, &tests, &atoms).1.contains(nested));
        // With a condition, a recorded run counts only when no other class of the task can have made it
        for (value, runs) in [("COND:d", true), ("SOLE:d", false)] {
            for v in inherited.iter_mut().filter(|(k, _)| k.starts_with("HEIR:")) { *v.1 = value.to_string(); }
            assert_eq!(select_tests(&inherited, &tests, &inherited).1.contains(nested), runs);
            assert!(select_tests(&inherited, &BTreeMap::new(), &inherited).1.contains(nested));
        }
    }

    #[test]
    fn native_select_excludes_tenv_metadata_from_changed_while_keeping_task_conservative() {
        let mut golden_atoms = BTreeMap::new();
        golden_atoms.insert("TASK:app:testDebug".to_string(), "aaaa".to_string());
        golden_atoms.insert("TENV_TASK|app:testDebug|0000".to_string(), "v1:1:10:deadbeef:AA".to_string());
        golden_atoms.insert("TENV_ENTRY|core%2Fclasses.jar|0000".to_string(), "v1:1:10:deadbeef:BB".to_string());
        golden_atoms.insert("H:com/ex/A".to_string(), "1111".to_string());

        let mut tests = BTreeMap::new();
        tests.insert("com.ex.A#ok".to_string(), TestRec {
            passed: true,
            sealed: true,
            atoms: vec!["H:com/ex/A".to_string(), "TASK:app:testDebug".to_string()],
        });

        // Metadata-only difference (same TASK hash) -> 0 changed atoms, 0 tests selected
        let mut same_task = golden_atoms.clone();
        same_task.insert("TENV_ENTRY|core%2Fclasses.jar|0000".to_string(), "v1:1:10:deadbeef:CC".to_string());
        let (changed_same, run_same) = select_tests(&golden_atoms, &tests, &same_task);
        assert!(changed_same.is_empty(), "TENV_* metadata must not appear in changed: {changed_same:?}");
        assert!(run_same.is_empty());

        // Full inventory-sensitive TASK: hash changed -> native select stays conservative and selects test
        let mut diff_task = same_task.clone();
        diff_task.insert("TASK:app:testDebug".to_string(), "bbbb".to_string());
        let (changed_diff, run_diff) = select_tests(&golden_atoms, &tests, &diff_task);
        assert!(changed_diff.contains("TASK:app:testDebug"));
        assert!(!changed_diff.iter().any(|k| k.starts_with("TENV_")));
        assert!(run_diff.contains("com.ex.A#ok"));
    }

    fn one_test(atom: &str) -> BTreeMap<String, TestRec> {
        BTreeMap::from([("prices.RateTest#rate".to_string(), TestRec {
            passed: true, sealed: true, atoms: vec![atom.to_string()],
        })])
    }

    #[test]
    fn native_select_runs_every_test_for_a_class_that_is_never_recorded() {
        let tests = one_test("H:prices/RateTest");
        let atoms = |pairs: &[(&str, &str)]| -> BTreeMap<String, String> {
            pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
        };
        let golden = atoms(&[("H:prices/RateTest", "1"), ("H:org/mockito/configuration/MockitoConfiguration", "1"),
            ("H:prices/Unused", "1")]);
        for (key, value) in [
            ("H:org/mockito/configuration/MockitoConfiguration", "2"),
            ("M:org/slf4j/impl/PriceLogger#log()V", "1"),
            ("F:kotlin/PriceKt#rate", "1"),
            ("H:prices/Discount$Subclass", "1"),
            ("TSCAN:prices/ProjectConfig", "1"),
        ] {
            let mut current = golden.clone();
            current.insert(key.to_string(), value.to_string());
            let (_, to_run) = select_tests(&golden, &tests, &current);
            assert!(to_run.contains("prices.RateTest#rate"), "{key}");
        }
        let mut current = golden.clone();
        current.insert("H:prices/Unused".to_string(), "2".to_string());
        assert!(select_tests(&golden, &tests, &current).1.is_empty());
    }

    /// The quoted strings of Java source, without those in comments.
    fn java_strings(source: &str) -> Vec<&str> {
        source.lines()
            .flat_map(|line| line.split("//").next().unwrap_or("").split('"').skip(1).step_by(2))
            .collect()
    }

    fn between<'a>(source: &'a str, start: &str, end: &str) -> &'a str {
        let from = source.find(start).unwrap_or_else(|| panic!("no {start:?} in AxiomClassTransformer.java"));
        let len = source[from..].find(end).expect("end of the section");
        &source[from..from + len]
    }

    #[test]
    fn never_recorded_classes_are_those_of_the_agent() {
        let agent = include_str!("../../../jvm/axiom-agent/src/main/java/dev/axiom/agent/AxiomClassTransformer.java");
        assert_eq!(java_strings(between(agent, "String[] IGNORED_PREFIXES = {", "};")), NEVER_RECORDED_PREFIXES,
            "change NEVER_RECORDED_PREFIXES too");
        let rule = java_strings(between(agent, "private boolean shouldInstrument(", "\n    }"));
        let exceptions = ["org/spockframework/mock/"];
        assert_eq!(rule.iter().filter(|s| !exceptions.contains(s)).copied().collect::<Vec<_>>(), NEVER_RECORDED_PARTS,
            "shouldInstrument changed: change is_never_recorded too");
        let atoms = between(agent, "public static boolean isNeverRecorded(", "\n    }");
        assert!(atoms.contains("SCANNED_PREFIX"));
        assert_eq!(java_strings(atoms), ["M:", "F:", "H:"]);
        let hasher = include_str!("../../../jvm/axiom-agent/src/main/java/dev/axiom/hash/AxiomCanonicalHasher.java");
        assert!(hasher.contains("SCANNED_PREFIX = \"TSCAN:\""));
    }
}
