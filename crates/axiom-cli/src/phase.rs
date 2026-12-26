//! `axiom phase`: runs one step of a CI job and records what it cost.
//!
//! A job that captures witnesses, exports class paths, snapshots, packs, selects and runs is a
//! chain of processes that outlive each other: the Gradle daemon that compiled still holds its
//! heap while the test workers start. The job's own high-water mark (`memory.peak`) says how much
//! memory was used, not which step used it. `axiom phase --name <step> -- <command>` runs the
//! command unchanged (same stdio, same exit code) and appends one row to a log: wall time, the
//! resident memory of the job's processes by kind while the step ran, what was still held when
//! it ended, and what the memory cgroup counted. `axiom phase report` prints the rows as a table.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::env;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::mpsc;
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// First line of a phase log; rows are tab-separated `key=value` fields in any order.
const LOG_HEADER: &str = "#axiom-phases 1";
const DEFAULT_LOG: &str = ".axiom/phases.tsv";
const DEFAULT_INTERVAL_MS: u64 = 1000;
/// A short step (pack, select) would end between two samples: the first seconds are sampled faster.
const FAST_INTERVAL_MS: u64 = 100;
const FAST_SAMPLING_MS: u128 = 2000;

extern "C" {
    fn getuid() -> u32;
}

/// What a process of the job is, as far as its command line tells.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Debug)]
pub enum Kind {
    GradleDaemon,
    KotlinDaemon,
    GradleWorker,
    GradleClient,
    AxiomWorker,
    Axiom,
    Other,
}

impl Kind {
    const ALL: [Kind; 7] = [
        Kind::GradleDaemon, Kind::KotlinDaemon, Kind::GradleWorker, Kind::GradleClient,
        Kind::AxiomWorker, Kind::Axiom, Kind::Other,
    ];

    /// The token written to the log.
    fn label(self) -> &'static str {
        match self {
            Kind::GradleDaemon => "gradle-daemon",
            Kind::KotlinDaemon => "kotlin-daemon",
            Kind::GradleWorker => "gradle-worker",
            Kind::GradleClient => "gradle-client",
            Kind::AxiomWorker => "axiom-worker",
            Kind::Axiom => "axiom",
            Kind::Other => "other",
        }
    }

    /// The name printed in a report.
    fn title(self) -> &'static str {
        match self {
            Kind::GradleDaemon => "Gradle daemon",
            Kind::KotlinDaemon => "Kotlin daemon",
            Kind::GradleWorker => "Gradle worker",
            Kind::GradleClient => "Gradle client",
            Kind::AxiomWorker => "axiom worker",
            Kind::Axiom => "axiom",
            Kind::Other => "other",
        }
    }

    fn from_label(label: &str) -> Option<Kind> {
        Kind::ALL.iter().copied().find(|k| k.label() == label)
    }

    /// A JVM of the build that stays alive after the command that started it has returned, so it
    /// is not a descendant of the step that is being measured.
    fn outlives_its_build(self) -> bool {
        matches!(self, Kind::GradleDaemon | Kind::KotlinDaemon | Kind::GradleWorker)
    }
}

/// The kind of process a command line belongs to. Gradle's test JVMs are Gradle workers.
pub fn classify(cmd: &str) -> Kind {
    const MARKERS: [(&str, Kind); 7] = [
        ("org.gradle.launcher.daemon.bootstrap.GradleDaemon", Kind::GradleDaemon),
        ("org.jetbrains.kotlin.daemon.KotlinCompileDaemon", Kind::KotlinDaemon),
        ("worker.org.gradle.process.internal.worker.GradleWorkerMain", Kind::GradleWorker),
        ("dev.axiom.runner.AxiomWorkerMain", Kind::AxiomWorker),
        ("dev.axiom.cli.AxiomMain", Kind::Axiom),
        ("org.gradle.wrapper.GradleWrapperMain", Kind::GradleClient),
        ("org.gradle.launcher.GradleMain", Kind::GradleClient),
    ];
    for (marker, kind) in MARKERS {
        if cmd.contains(marker) {
            return kind;
        }
    }
    // `axiom run` starts its workers as `java @<tmp>/axiom-run-<id>/worker-<n>.args`: the class
    // path of an Android module is longer than a command line may be, so the main class is in
    // that file and not on the command line (WorkerLauncher.start)
    if let Some(at) = cmd.find("axiom-run-") {
        let rest = &cmd[at..];
        if rest.contains("/worker-") && rest.contains(".args") {
            return Kind::AxiomWorker;
        }
    }
    Kind::Other
}

#[derive(Clone, Debug, PartialEq)]
pub struct Proc {
    pub pid: u32,
    pub ppid: u32,
    pub uid: u32,
    /// Resident set size in bytes.
    pub rss: u64,
    pub cmd: String,
}

fn list_processes() -> Vec<Proc> {
    if cfg!(target_os = "linux") {
        read_proc(Path::new("/proc"))
    } else {
        // -ww: the whole command line, which is what tells a daemon from a worker
        match Command::new("ps").args(["-axww", "-o", "pid=,ppid=,uid=,rss=,command="]).output() {
            Ok(out) => parse_ps(&String::from_utf8_lossy(&out.stdout)),
            Err(_) => Vec::new(),
        }
    }
}

/// Parses `ps -o pid=,ppid=,uid=,rss=,command=` (RSS in KiB).
pub fn parse_ps(text: &str) -> Vec<Proc> {
    let mut out = Vec::new();
    for line in text.lines() {
        let mut rest = line.trim_start();
        let mut nums = [0u64; 4];
        let mut ok = true;
        for n in nums.iter_mut() {
            let end = rest.find(char::is_whitespace).unwrap_or(rest.len());
            match rest[..end].parse::<u64>() {
                Ok(v) => *n = v,
                Err(_) => {
                    ok = false;
                    break;
                }
            }
            rest = rest[end..].trim_start();
        }
        if ok {
            out.push(Proc {
                pid: nums[0] as u32,
                ppid: nums[1] as u32,
                uid: nums[2] as u32,
                rss: nums[3] * 1024,
                cmd: rest.trim_end().to_string(),
            });
        }
    }
    out
}

/// Reads every process under a Linux `/proc`.
pub fn read_proc(root: &Path) -> Vec<Proc> {
    let mut out = Vec::new();
    let entries = match fs::read_dir(root) {
        Ok(e) => e,
        Err(_) => return out,
    };
    for entry in entries.flatten() {
        let pid = match entry.file_name().to_string_lossy().parse::<u32>() {
            Ok(p) => p,
            Err(_) => continue,
        };
        // A process that exits between the listing and the read is simply not there any more
        let status = match fs::read_to_string(entry.path().join("status")) {
            Ok(s) => s,
            Err(_) => continue,
        };
        let mut ppid = 0u32;
        let mut uid = u32::MAX;
        let mut rss = 0u64;
        for line in status.lines() {
            if let Some(v) = line.strip_prefix("PPid:") {
                ppid = v.trim().parse().unwrap_or(0);
            } else if let Some(v) = line.strip_prefix("Uid:") {
                uid = v.split_whitespace().next().and_then(|x| x.parse().ok()).unwrap_or(u32::MAX);
            } else if let Some(v) = line.strip_prefix("VmRSS:") {
                rss = v.split_whitespace().next().and_then(|x| x.parse::<u64>().ok()).unwrap_or(0) * 1024;
            }
        }
        let cmd = fs::read(entry.path().join("cmdline"))
            .map(|bytes| {
                let text: Vec<u8> = bytes.iter().map(|b| if *b == 0 { b' ' } else { *b }).collect();
                String::from_utf8_lossy(&text).trim().to_string()
            })
            .unwrap_or_default();
        out.push(Proc { pid, ppid, uid, rss, cmd });
    }
    out
}

/// The processes that belong to the job: the command that is being measured with everything it
/// started, and the build's own long-lived JVMs (Gradle and Kotlin daemons, Gradle workers) of
/// the same user with everything they started. `same_job` narrows the daemons to this job's
/// cgroup where there is one. Returns indices into `procs`.
pub fn job_members(procs: &[Proc], root_pid: Option<u32>, uid: u32, same_job: &dyn Fn(u32) -> bool) -> Vec<usize> {
    let mut children: HashMap<u32, Vec<usize>> = HashMap::new();
    for (i, p) in procs.iter().enumerate() {
        children.entry(p.ppid).or_default().push(i);
    }
    let mut queue: Vec<usize> = Vec::new();
    for (i, p) in procs.iter().enumerate() {
        let is_root = root_pid == Some(p.pid);
        let is_daemon = p.uid == uid && classify(&p.cmd).outlives_its_build() && same_job(p.pid);
        if is_root || is_daemon {
            queue.push(i);
        }
    }
    let mut seen: HashSet<usize> = HashSet::new();
    let mut members = Vec::new();
    while let Some(i) = queue.pop() {
        if !seen.insert(i) {
            continue;
        }
        members.push(i);
        if let Some(kids) = children.get(&procs[i].pid) {
            // pid 0 is its own parent in some listings: `seen` ends that loop
            queue.extend(kids.iter().copied());
        }
    }
    members.sort_unstable();
    members
}

/// Resident memory of the job's processes at one moment.
#[derive(Clone, Default, Debug, PartialEq)]
pub struct RssSample {
    pub total: u64,
    /// Process count and summed RSS per kind.
    pub by_kind: BTreeMap<Kind, (u32, u64)>,
    /// The largest single process.
    pub top: Option<(Kind, u32, u64)>,
}

pub fn rss_sample(procs: &[Proc], members: &[usize]) -> RssSample {
    let mut s = RssSample::default();
    for &i in members {
        let p = &procs[i];
        let kind = classify(&p.cmd);
        s.total += p.rss;
        let slot = s.by_kind.entry(kind).or_insert((0, 0));
        slot.0 += 1;
        slot.1 += p.rss;
        if s.top.map_or(true, |(_, _, rss)| p.rss > rss) {
            s.top = Some((kind, p.pid, p.rss));
        }
    }
    s
}

/// The memory cgroup that limits this process: the nearest one, from its own up to the root,
/// that has a limit; without any limit, its own.
pub struct Cgroup {
    dir: PathBuf,
    v2: bool,
}

impl Cgroup {
    pub fn locate(proc_root: &Path, cgroup_root: &Path) -> Option<Cgroup> {
        let text = fs::read_to_string(proc_root.join("self/cgroup")).ok()?;
        for line in text.lines() {
            let parts: Vec<&str> = line.splitn(3, ':').collect();
            if parts.len() < 3 {
                continue;
            }
            let v2 = parts[1].is_empty();
            if !v2 && !parts[1].split(',').any(|c| c == "memory") {
                continue;
            }
            let root = if v2 { cgroup_root.to_path_buf() } else { cgroup_root.join("memory") };
            let rel = parts[2].trim_start_matches('/');
            // In a container the own path may not be mounted, and ".." must not leave the root
            let own = if rel.split('/').any(|c| c == "..") { root.clone() } else { root.join(rel) };
            let usage = if v2 { "memory.current" } else { "memory.usage_in_bytes" };
            let mut nearest: Option<PathBuf> = None;
            let mut limited: Option<PathBuf> = None;
            let mut dir = own.as_path();
            loop {
                if dir.join(usage).is_file() {
                    if nearest.is_none() {
                        nearest = Some(dir.to_path_buf());
                    }
                    let candidate = Cgroup { dir: dir.to_path_buf(), v2 };
                    if candidate.limit().is_some() {
                        limited = Some(dir.to_path_buf());
                        break;
                    }
                }
                if dir == root {
                    break;
                }
                match dir.parent() {
                    Some(parent) if parent.starts_with(&root) => dir = parent,
                    _ => break,
                }
            }
            // In a hybrid layout the v2 hierarchy has no memory controller: try the next line
            if let Some(chosen) = limited.or(nearest) {
                return Some(Cgroup { dir: chosen, v2 });
            }
        }
        None
    }

    fn version(&self) -> &'static str {
        if self.v2 { "v2" } else { "v1" }
    }

    fn number(&self, file: &str) -> Option<u64> {
        fs::read_to_string(self.dir.join(file)).ok()?.trim().parse::<u64>().ok()
    }

    /// Bytes the cgroup holds now, page cache included.
    pub fn current(&self) -> Option<u64> {
        self.number(if self.v2 { "memory.current" } else { "memory.usage_in_bytes" })
    }

    /// The limit, or None for none (`max` on v2, a value near 2^63 on v1).
    pub fn limit(&self) -> Option<u64> {
        self.number(if self.v2 { "memory.max" } else { "memory.limit_in_bytes" })
            .filter(|l| *l > 0 && *l < (1u64 << 60))
    }

    /// The most the cgroup has ever held (`memory.peak`, Linux 5.19+).
    pub fn high_water(&self) -> Option<u64> {
        self.number(if self.v2 { "memory.peak" } else { "memory.max_usage_in_bytes" })
    }

    /// Page cache, which the kernel gives back before it kills anything.
    pub fn file_cache(&self) -> u64 {
        let keys: [&str; 2] =
            if self.v2 { ["inactive_file", "active_file"] } else { ["total_inactive_file", "total_active_file"] };
        let text = fs::read_to_string(self.dir.join("memory.stat")).unwrap_or_default();
        let mut sum = 0u64;
        for line in text.lines() {
            let mut kv = line.split_whitespace();
            if let (Some(k), Some(v)) = (kv.next(), kv.next()) {
                if keys.contains(&k) {
                    sum += v.parse::<u64>().unwrap_or(0);
                }
            }
        }
        sum
    }

    /// Processes of the cgroup the OOM killer has ended.
    pub fn oom_kills(&self) -> Option<u64> {
        let text = fs::read_to_string(self.dir.join(if self.v2 { "memory.events" } else { "memory.oom_control" })).ok()?;
        for line in text.lines() {
            let mut kv = line.split_whitespace();
            if kv.next() == Some("oom_kill") {
                return kv.next().and_then(|v| v.parse().ok());
            }
        }
        None
    }
}

/// What the samples of one phase add up to.
#[derive(Default)]
struct Track {
    samples: u32,
    /// The sample with the largest total.
    peak: RssSample,
    /// The largest sum each kind reached, at whatever moment.
    kind_max: BTreeMap<Kind, u64>,
    cgroup_peak: u64,
    cgroup_peak_no_cache: u64,
}

impl Track {
    fn add(&mut self, rss: RssSample, cgroup: Option<(u64, u64)>) {
        self.samples += 1;
        for (kind, (_, bytes)) in &rss.by_kind {
            let slot = self.kind_max.entry(*kind).or_insert(0);
            *slot = (*slot).max(*bytes);
        }
        if rss.total >= self.peak.total {
            self.peak = rss;
        }
        if let Some((current, cache)) = cgroup {
            self.cgroup_peak = self.cgroup_peak.max(current);
            self.cgroup_peak_no_cache = self.cgroup_peak_no_cache.max(current.saturating_sub(cache));
        }
    }
}

/// Reads the processes and the cgroup once.
struct Sampler {
    uid: u32,
    self_cgroup: Option<String>,
    cgroup: Option<Cgroup>,
}

impl Sampler {
    fn new() -> Sampler {
        let linux = cfg!(target_os = "linux");
        Sampler {
            uid: unsafe { getuid() },
            self_cgroup: if linux { fs::read_to_string("/proc/self/cgroup").ok() } else { None },
            cgroup: if linux { Cgroup::locate(Path::new("/proc"), Path::new("/sys/fs/cgroup")) } else { None },
        }
    }

    fn rss(&self, root_pid: Option<u32>) -> RssSample {
        let procs = list_processes();
        // A CI runner puts a job in its own cgroup: a daemon in another one is another job's
        let same_job = |pid: u32| match &self.self_cgroup {
            Some(own) => fs::read_to_string(format!("/proc/{pid}/cgroup")).map(|c| c == *own).unwrap_or(false),
            None => true,
        };
        let members = job_members(&procs, root_pid, self.uid, &same_job);
        rss_sample(&procs, &members)
    }

    fn cgroup_now(&self) -> Option<(u64, u64)> {
        let cg = self.cgroup.as_ref()?;
        Some((cg.current()?, cg.file_cache()))
    }
}

#[derive(Debug)]
struct Options {
    name: String,
    log: PathBuf,
    interval_ms: u64,
    command: Vec<String>,
}

fn usage() {
    let command = super::command_name();
    eprintln!("{command} phase --name <phase> [--log <file>] [--interval-ms 1000] -- <command> [args...]");
    eprintln!("{command} phase report [--log <file>] [--format text|markdown]");
    eprintln!("  Runs the command unchanged and appends what it cost to the log (default: $AXIOM_PHASE_LOG, or {DEFAULT_LOG}):");
    eprintln!("  wall time, exit code, resident memory of the job's processes by kind, what was still held at the end,");
    eprintln!("  and the memory cgroup's usage (Linux). `report` prints the log as a table.");
}

fn default_log() -> PathBuf {
    env::var("AXIOM_PHASE_LOG").ok().filter(|v| !v.is_empty()).map(PathBuf::from).unwrap_or_else(|| PathBuf::from(DEFAULT_LOG))
}

/// `axiom phase ...`; returns the exit code.
pub fn main(args: &[String]) -> i32 {
    if args.first().map(|s| s.as_str()) == Some("report") {
        return report_main(&args[1..]);
    }
    let opts = match parse_options(args) {
        Ok(o) => o,
        Err(message) => {
            eprintln!("[axiom] phase: {message}");
            usage();
            return 1;
        }
    };
    run(&opts)
}

fn parse_options(args: &[String]) -> Result<Options, String> {
    let mut name: Option<String> = None;
    let mut log = default_log();
    let mut interval_ms = DEFAULT_INTERVAL_MS;
    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--" {
            i += 1;
            break;
        }
        let (flag, inline) = match arg.split_once('=') {
            Some((f, v)) if f.starts_with("--") => (f, Some(v.to_string())),
            _ => (arg, None),
        };
        let mut value = || -> Result<String, String> {
            if let Some(v) = inline.clone() {
                return Ok(v);
            }
            i += 1;
            args.get(i).cloned().ok_or_else(|| format!("{flag} needs a value"))
        };
        match flag {
            "--name" => name = Some(value()?),
            "--log" => log = PathBuf::from(value()?),
            "--interval-ms" => {
                let text = value()?;
                interval_ms = text.parse::<u64>().ok().filter(|v| *v >= 10)
                    .ok_or_else(|| format!("--interval-ms expects a number of milliseconds (10 or more), got: {text}"))?;
            }
            other => return Err(format!("unknown argument {other} (the command to run comes after --)")),
        }
        i += 1;
    }
    let command: Vec<String> = args[i.min(args.len())..].to_vec();
    let name = name.ok_or("--name is required")?;
    if name.trim().is_empty() {
        return Err("--name must not be empty".into());
    }
    if command.is_empty() {
        return Err("no command to run: put it after --".into());
    }
    Ok(Options { name, log, interval_ms, command })
}

fn run(opts: &Options) -> i32 {
    let sampler = Sampler::new();
    let started_epoch = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    let rss_start = sampler.rss(None);
    let cgroup_start = sampler.cgroup_now();
    let high_water_before = sampler.cgroup.as_ref().and_then(|c| c.high_water());
    let oom_before = sampler.cgroup.as_ref().and_then(|c| c.oom_kills());

    let t0 = Instant::now();
    let mut child = match Command::new(&opts.command[0]).args(&opts.command[1..]).spawn() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("[axiom] phase {}: cannot run {}: {e}", opts.name, opts.command[0]);
            return 127;
        }
    };
    let child_pid = child.id();
    let (stop_tx, stop_rx) = mpsc::channel::<()>();
    let interval_ms = opts.interval_ms;
    let sampling = thread::spawn(move || {
        let sampler = sampler;
        let mut track = Track::default();
        loop {
            let step = if t0.elapsed().as_millis() < FAST_SAMPLING_MS { FAST_INTERVAL_MS.min(interval_ms) } else { interval_ms };
            match stop_rx.recv_timeout(Duration::from_millis(step)) {
                Err(mpsc::RecvTimeoutError::Timeout) => track.add(sampler.rss(Some(child_pid)), sampler.cgroup_now()),
                _ => break,
            }
        }
        (sampler, track)
    });
    let status = child.wait();
    let wall_ms = t0.elapsed().as_millis() as u64;
    let _ = stop_tx.send(());
    let (sampler, mut track) = match sampling.join() {
        Ok(result) => result,
        Err(_) => (Sampler::new(), Track::default()),
    };
    // What the step leaves behind: its own processes are gone, the daemons it started are not
    let rss_end = sampler.rss(None);
    let cgroup_end = sampler.cgroup_now();
    if track.samples == 0 {
        // Over before the first sample: the two ends are all there is
        track.add(rss_start.clone(), cgroup_start);
        track.add(rss_end.clone(), cgroup_end);
    }

    let exit = match status {
        Ok(s) => exit_code(&s),
        Err(e) => {
            eprintln!("[axiom] phase {}: waiting for the command failed: {e}", opts.name);
            1
        }
    };

    let mut row: Vec<(&str, String)> = vec![
        ("phase", clean(&opts.name)),
        ("start", started_epoch.to_string()),
        ("wallMs", wall_ms.to_string()),
        ("exit", exit.to_string()),
        ("samples", track.samples.to_string()),
        ("rssStart", rss_start.total.to_string()),
        ("rssPeak", track.peak.total.to_string()),
        ("rssPeakByKind", encode_by_kind(&track.peak.by_kind)),
        ("rssKindMax", track.kind_max.iter().map(|(k, v)| format!("{}:{v}", k.label())).collect::<Vec<_>>().join(",")),
        ("rssEnd", rss_end.total.to_string()),
        ("rssEndByKind", encode_by_kind(&rss_end.by_kind)),
    ];
    if let Some((kind, pid, rss)) = track.peak.top {
        row.push(("rssTop", format!("{}:{pid}:{rss}", kind.label())));
    }
    if let Some(cg) = &sampler.cgroup {
        row.push(("cgroup", cg.version().to_string()));
        if let Some(limit) = cg.limit() {
            row.push(("cgroupLimit", limit.to_string()));
        }
        if let Some((current, _)) = cgroup_start {
            row.push(("cgroupStart", current.to_string()));
        }
        row.push(("cgroupPeak", track.cgroup_peak.to_string()));
        row.push(("cgroupPeakNoCache", track.cgroup_peak_no_cache.to_string()));
        if let Some((current, cache)) = cgroup_end {
            row.push(("cgroupEnd", current.to_string()));
            row.push(("cgroupEndNoCache", current.saturating_sub(cache).to_string()));
        }
        if let (Some(before), Some(after)) = (high_water_before, cg.high_water()) {
            row.push(("highWaterBefore", before.to_string()));
            row.push(("highWaterAfter", after.to_string()));
        }
        if let (Some(before), Some(after)) = (oom_before, cg.oom_kills()) {
            row.push(("oomKills", after.saturating_sub(before).to_string()));
        }
    }
    row.push(("os", env::consts::OS.to_string()));
    row.push(("cmd", clean(&truncate(&opts.command.join(" "), 300))));

    let line = row.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("\t");
    let logged = match append_row(&opts.log, &line) {
        Ok(()) => format!(" -> {}", opts.log.display()),
        Err(e) => format!(" (NOT recorded: cannot write {}: {e})", opts.log.display()),
    };
    eprintln!(
        "[axiom] phase {}: {}, exit {exit}, peak RSS {}{}, still held {}{logged}",
        opts.name,
        human_ms(wall_ms),
        human_bytes(track.peak.total),
        match largest_kind(&track.peak.by_kind) {
            Some((kind, count, bytes)) => format!(" ({} x{count}: {})", kind.title(), human_bytes(bytes)),
            None => String::new(),
        },
        human_bytes(rss_end.total)
    );
    exit
}

#[cfg(unix)]
fn exit_code(status: &std::process::ExitStatus) -> i32 {
    use std::os::unix::process::ExitStatusExt;
    // A command ended by a signal exits the way a shell reports it
    status.code().unwrap_or_else(|| 128 + status.signal().unwrap_or(0))
}

#[cfg(not(unix))]
fn exit_code(status: &std::process::ExitStatus) -> i32 {
    status.code().unwrap_or(1)
}

fn append_row(log: &Path, line: &str) -> std::io::Result<()> {
    if let Some(parent) = log.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let is_new = fs::metadata(log).map(|m| m.len() == 0).unwrap_or(true);
    let mut file = OpenOptions::new().create(true).append(true).open(log)?;
    // One write per row: steps of parallel jobs that share a log do not interleave
    let text = if is_new { format!("{LOG_HEADER}\n{line}\n") } else { format!("{line}\n") };
    file.write_all(text.as_bytes())
}

/// A value without the characters that separate fields and rows.
fn clean(text: &str) -> String {
    text.chars().map(|c| if c == '\t' || c == '\n' || c == '\r' { ' ' } else { c }).collect()
}

fn truncate(text: &str, max_chars: usize) -> String {
    if text.chars().count() <= max_chars {
        text.to_string()
    } else {
        text.chars().take(max_chars).collect::<String>() + "..."
    }
}

fn encode_by_kind(by_kind: &BTreeMap<Kind, (u32, u64)>) -> String {
    by_kind.iter().map(|(k, (count, bytes))| format!("{}:{count}:{bytes}", k.label())).collect::<Vec<_>>().join(",")
}

fn decode_by_kind(text: &str) -> BTreeMap<Kind, (u32, u64)> {
    let mut out = BTreeMap::new();
    for item in text.split(',') {
        let parts: Vec<&str> = item.split(':').collect();
        if parts.len() != 3 {
            continue;
        }
        if let (Some(kind), Ok(count), Ok(bytes)) = (Kind::from_label(parts[0]), parts[1].parse(), parts[2].parse()) {
            out.insert(kind, (count, bytes));
        }
    }
    out
}

/// The kind that holds the most memory in a sample.
fn largest_kind(by_kind: &BTreeMap<Kind, (u32, u64)>) -> Option<(Kind, u32, u64)> {
    by_kind.iter().map(|(k, (count, bytes))| (*k, *count, *bytes)).max_by_key(|(_, _, bytes)| *bytes).filter(|(_, _, b)| *b > 0)
}

pub fn human_bytes(bytes: u64) -> String {
    const MIB: f64 = 1024.0 * 1024.0;
    let b = bytes as f64;
    if bytes == 0 {
        "0".to_string()
    } else if b >= 1024.0 * MIB {
        format!("{:.1} GiB", b / (1024.0 * MIB))
    } else if b >= MIB {
        format!("{:.0} MiB", b / MIB)
    } else {
        format!("{:.0} KiB", (b / 1024.0).max(1.0))
    }
}

pub fn human_ms(ms: u64) -> String {
    if ms < 1000 {
        format!("{ms} ms")
    } else if ms < 60_000 {
        format!("{:.1} s", ms as f64 / 1000.0)
    } else {
        format!("{}m {:02}s", ms / 60_000, (ms % 60_000) / 1000)
    }
}

// ---------- axiom phase report ----------

/// One row of a phase log.
pub struct Row {
    fields: BTreeMap<String, String>,
}

impl Row {
    fn text(&self, key: &str) -> &str {
        self.fields.get(key).map(|s| s.as_str()).unwrap_or("")
    }

    fn number(&self, key: &str) -> Option<u64> {
        self.fields.get(key)?.parse().ok()
    }
}

pub fn parse_log(text: &str) -> Vec<Row> {
    let mut rows = Vec::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut fields = BTreeMap::new();
        for field in line.split('\t') {
            if let Some((k, v)) = field.split_once('=') {
                fields.insert(k.to_string(), v.to_string());
            }
        }
        if fields.contains_key("phase") {
            rows.push(Row { fields });
        }
    }
    rows
}

fn report_main(args: &[String]) -> i32 {
    let mut log = default_log();
    let mut markdown = false;
    let mut i = 0;
    while i < args.len() {
        let (flag, inline) = match args[i].split_once('=') {
            Some((f, v)) => (f.to_string(), Some(v.to_string())),
            None => (args[i].clone(), None),
        };
        let value = match inline {
            Some(v) => Some(v),
            None => {
                i += 1;
                args.get(i).cloned()
            }
        };
        match (flag.as_str(), value) {
            ("--log", Some(v)) => log = PathBuf::from(v),
            ("--format", Some(v)) if v == "text" || v == "markdown" => markdown = v == "markdown",
            ("--format", Some(v)) => {
                eprintln!("[axiom] phase report: --format expects text or markdown, got: {v}");
                return 1;
            }
            (other, _) => {
                eprintln!("[axiom] phase report: unknown or incomplete argument {other}");
                usage();
                return 1;
            }
        }
        i += 1;
    }
    let text = match fs::read_to_string(&log) {
        Ok(t) => t,
        Err(e) => {
            eprintln!("[axiom] phase report: cannot read {}: {e}", log.display());
            return 1;
        }
    };
    let rows = parse_log(&text);
    if rows.is_empty() {
        eprintln!("[axiom] phase report: {} holds no phase", log.display());
        return 1;
    }
    print!("{}", render_report(&rows, &log.display().to_string(), markdown));
    0
}

/// "Gradle daemon x1 4.1 GiB, Gradle worker x4 1.9 GiB": the kinds of a sample, largest first.
fn describe_kinds(by_kind: &BTreeMap<Kind, (u32, u64)>, max: usize) -> String {
    let mut kinds: Vec<(Kind, u32, u64)> = by_kind.iter().map(|(k, (c, b))| (*k, *c, *b)).filter(|(_, _, b)| *b > 0).collect();
    kinds.sort_by_key(|k| std::cmp::Reverse(k.2));
    let shown: Vec<String> = kinds.iter().take(max)
        .map(|(kind, count, bytes)| format!("{} x{count} {}", kind.title(), human_bytes(*bytes)))
        .collect();
    if shown.is_empty() {
        "-".to_string()
    } else if kinds.len() > max {
        format!("{} (+{} more)", shown.join(", "), kinds.len() - max)
    } else {
        shown.join(", ")
    }
}

pub fn render_report(rows: &[Row], log_name: &str, markdown: bool) -> String {
    let total_ms: u64 = rows.iter().filter_map(|r| r.number("wallMs")).sum();
    let has_cgroup = rows.iter().any(|r| r.number("cgroupPeakNoCache").is_some());
    let mut header = vec!["phase", "wall", "share", "exit", "peak RSS", "largest at the peak", "held after"];
    if has_cgroup {
        header.push("cgroup peak");
    }
    let right_aligned = [false, true, true, true, true, false, true, true];

    let mut table: Vec<Vec<String>> = Vec::new();
    for r in rows {
        let wall = r.number("wallMs").unwrap_or(0);
        let share = if total_ms == 0 { 0.0 } else { wall as f64 * 100.0 / total_ms as f64 };
        let dash = |v: Option<u64>| v.map(human_bytes).unwrap_or_else(|| "-".to_string());
        let mut cells = vec![
            r.text("phase").to_string(),
            human_ms(wall),
            format!("{share:.0}%"),
            r.text("exit").to_string(),
            dash(r.number("rssPeak")),
            describe_kinds(&decode_by_kind(r.text("rssPeakByKind")), 2),
            dash(r.number("rssEnd")),
        ];
        if has_cgroup {
            cells.push(dash(r.number("cgroupPeakNoCache")));
        }
        table.push(cells);
    }
    let mut total = vec!["total".to_string(), human_ms(total_ms)];
    total.resize(header.len(), String::new());
    table.push(total);

    let mut notes: Vec<String> = Vec::new();
    notes.push(
        "Peak RSS is the largest sum over the job's processes in one sample; pages that several JVMs share are counted in each."
            .to_string(),
    );
    if has_cgroup {
        notes.push("Cgroup peak is the memory cgroup's usage without page cache, sampled while the phase ran.".to_string());
        if let Some(last) = rows.iter().rev().find(|r| r.number("cgroupLimit").is_some()) {
            notes.push(format!("Cgroup {} limit: {}.", last.text("cgroup"), human_bytes(last.number("cgroupLimit").unwrap_or(0))));
        }
        // memory.peak never goes down: the last phase that raised it is the one that set the job's mark
        let raised: Vec<&Row> = rows.iter()
            .filter(|r| matches!((r.number("highWaterBefore"), r.number("highWaterAfter")), (Some(b), Some(a)) if a > b))
            .collect();
        if let Some(last) = raised.last() {
            notes.push(format!(
                "The cgroup's high-water mark ({}, page cache included) was last raised during: {}.",
                human_bytes(last.number("highWaterAfter").unwrap_or(0)),
                last.text("phase")
            ));
        }
        let killed: Vec<String> = rows.iter()
            .filter(|r| r.number("oomKills").unwrap_or(0) > 0)
            .map(|r| format!("{} ({})", r.text("phase"), r.text("oomKills")))
            .collect();
        if !killed.is_empty() {
            notes.push(format!("WARNING: processes were killed for lack of memory during: {}.", killed.join(", ")));
        }
    }

    let mut out = String::new();
    if markdown {
        out.push_str("### Axiom phases\n\n");
        out.push_str(&format!("| {} |\n", header.join(" | ")));
        let rule: Vec<&str> = (0..header.len()).map(|c| if right_aligned[c] { "---:" } else { "---" }).collect();
        out.push_str(&format!("| {} |\n", rule.join(" | ")));
        for cells in &table {
            let escaped: Vec<String> = cells.iter().map(|c| c.replace('|', "\\|")).collect();
            out.push_str(&format!("| {} |\n", escaped.join(" | ")));
        }
        out.push('\n');
        for note in &notes {
            out.push_str(&format!("- {note}\n"));
        }
    } else {
        out.push_str(&format!("[axiom] Phases recorded in {log_name}\n"));
        let mut widths: Vec<usize> = header.iter().map(|h| h.chars().count()).collect();
        for cells in &table {
            for (c, cell) in cells.iter().enumerate() {
                widths[c] = widths[c].max(cell.chars().count());
            }
        }
        let mut lines: Vec<Vec<String>> = vec![header.iter().map(|h| h.to_string()).collect()];
        lines.extend(table.iter().cloned());
        for cells in &lines {
            let mut line = String::from(" ");
            for (c, cell) in cells.iter().enumerate() {
                let pad = " ".repeat(widths[c] - cell.chars().count());
                line.push(' ');
                if right_aligned[c] {
                    line.push_str(&pad);
                    line.push_str(cell);
                } else {
                    line.push_str(cell);
                    line.push_str(&pad);
                }
                line.push(' ');
            }
            out.push_str(line.trim_end());
            out.push('\n');
        }
        for note in &notes {
            out.push_str(&format!("  {note}\n"));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn proc(pid: u32, ppid: u32, uid: u32, rss_mib: u64, cmd: &str) -> Proc {
        Proc { pid, ppid, uid, rss: rss_mib * 1024 * 1024, cmd: cmd.to_string() }
    }

    const DAEMON: &str = "/jdk/bin/java -Xmx4g org.gradle.launcher.daemon.bootstrap.GradleDaemon 8.14.2";
    const KOTLIN: &str = "/jdk/bin/java -cp k.jar org.jetbrains.kotlin.daemon.KotlinCompileDaemon --daemon-runFilesPath x";
    const TEST_JVM: &str = "/jdk/bin/java -cp w.jar worker.org.gradle.process.internal.worker.GradleWorkerMain 'Gradle Test Executor 3'";
    const COORDINATOR: &str = "java -cp /axiom/libexec/axiom-agent-all.jar dev.axiom.cli.AxiomMain run --manifest m.tsv";
    const WORKER: &str = "/jdk/bin/java -Xmx2g -cp a:b dev.axiom.runner.AxiomWorkerMain";

    #[test]
    fn a_command_line_says_what_a_process_is() {
        assert_eq!(Kind::GradleDaemon, classify(DAEMON));
        assert_eq!(Kind::KotlinDaemon, classify(KOTLIN));
        assert_eq!(Kind::GradleWorker, classify(TEST_JVM));
        assert_eq!(Kind::Axiom, classify(COORDINATOR));
        assert_eq!(Kind::AxiomWorker, classify(WORKER));
        assert_eq!(Kind::AxiomWorker, classify("/jdk/bin/java @/tmp/axiom-run-1234567/worker-3.args"));
        assert_eq!(Kind::Other, classify("/jdk/bin/java @/tmp/build/worker-3.args"));
        assert_eq!(Kind::GradleClient, classify("java -classpath gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain test"));
        assert_eq!(Kind::Other, classify("/bin/bash ./gradlew test"));
        for kind in Kind::ALL {
            assert_eq!(Some(kind), Kind::from_label(kind.label()));
        }
    }

    #[test]
    fn ps_output_is_parsed_with_the_whole_command_line() {
        let procs = parse_ps("  501     1   501  204800 /jdk/bin/java -Xmx4g  Main arg\n 7 501 0 12 sh\nnot a row\n");
        assert_eq!(2, procs.len());
        assert_eq!(Proc { pid: 501, ppid: 1, uid: 501, rss: 204800 * 1024, cmd: "/jdk/bin/java -Xmx4g  Main arg".into() }, procs[0]);
        assert_eq!("sh", procs[1].cmd);
    }

    #[test]
    fn proc_is_read_and_a_process_that_is_gone_is_skipped() {
        let root = env::temp_dir().join(format!("axiom-phase-proc-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("42")).unwrap();
        fs::write(root.join("42/status"), "Name:\tjava\nPPid:\t7\nUid:\t1001\t1001\t1001\t1001\nVmRSS:\t  2048 kB\n").unwrap();
        fs::write(root.join("42/cmdline"), b"java\0-Xmx1g\0dev.axiom.runner.AxiomWorkerMain\0").unwrap();
        fs::create_dir_all(root.join("43")).unwrap(); // no status: it exited
        fs::create_dir_all(root.join("self")).unwrap();
        let procs = read_proc(&root);
        assert_eq!(vec![Proc { pid: 42, ppid: 7, uid: 1001, rss: 2048 * 1024, cmd: "java -Xmx1g dev.axiom.runner.AxiomWorkerMain".into() }], procs);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn the_job_is_the_command_with_its_descendants_and_the_daemons_of_the_build() {
        let procs = vec![
            proc(1, 0, 0, 5, "/sbin/init"),
            proc(10, 1, 501, 4000, DAEMON),          // started by an earlier step: not a descendant
            proc(11, 10, 501, 900, TEST_JVM),
            proc(12, 10, 501, 30, "aapt2 daemon"),   // a child of the daemon
            proc(13, 1, 501, 700, KOTLIN),
            proc(20, 2, 501, 3, "axiom run"),        // the measured command
            proc(21, 20, 501, 110, COORDINATOR),
            proc(22, 21, 501, 600, WORKER),
            proc(23, 21, 501, 650, WORKER),
            proc(30, 1, 502, 3000, DAEMON),          // another user's daemon
            proc(40, 1, 501, 2000, "/Applications/Browser"),
        ];
        let members = job_members(&procs, Some(20), 501, &|_| true);
        let pids: Vec<u32> = members.iter().map(|i| procs[*i].pid).collect();
        assert_eq!(vec![10, 11, 12, 13, 20, 21, 22, 23], pids);

        let sample = rss_sample(&procs, &members);
        let mib = 1024 * 1024;
        assert_eq!((4000 + 900 + 30 + 700 + 3 + 110 + 600 + 650) * mib, sample.total);
        assert_eq!(Some(&(2, 1250 * mib)), sample.by_kind.get(&Kind::AxiomWorker));
        assert_eq!(Some(&(1, 900 * mib)), sample.by_kind.get(&Kind::GradleWorker));
        assert_eq!(Some((Kind::GradleDaemon, 10, 4000 * mib)), sample.top);

        // Before the command starts, and after it ends, only what the build left running counts
        let idle: Vec<u32> = job_members(&procs, None, 501, &|_| true).iter().map(|i| procs[*i].pid).collect();
        assert_eq!(vec![10, 11, 12, 13], idle);
        // A daemon in another job's cgroup is not this job's
        let narrowed: Vec<u32> = job_members(&procs, Some(20), 501, &|pid| pid != 10).iter().map(|i| procs[*i].pid).collect();
        assert_eq!(vec![11, 13, 20, 21, 22, 23], narrowed);
    }

    fn cgroup_fixture(name: &str) -> PathBuf {
        let root = env::temp_dir().join(format!("axiom-phase-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("proc/self")).unwrap();
        root
    }

    #[test]
    fn the_cgroup_with_the_limit_is_the_one_that_is_read() {
        let root = cgroup_fixture("v2");
        fs::write(root.join("proc/self/cgroup"), "0::/ci.slice/job-7/step\n").unwrap();
        let job = root.join("sys/ci.slice/job-7");
        fs::create_dir_all(job.join("step")).unwrap();
        fs::write(job.join("step/memory.current"), "1000\n").unwrap();
        fs::write(job.join("step/memory.max"), "max\n").unwrap();
        fs::write(job.join("memory.current"), "7340032\n").unwrap();
        fs::write(job.join("memory.max"), "8388608\n").unwrap();
        fs::write(job.join("memory.peak"), "8000000\n").unwrap();
        fs::write(job.join("memory.stat"), "anon 5000000\ninactive_file 1048576\nactive_file 1048576\n").unwrap();
        fs::write(job.join("memory.events"), "low 0\noom 3\noom_kill 2\n").unwrap();

        let cg = Cgroup::locate(&root.join("proc"), &root.join("sys")).expect("a memory cgroup");
        assert_eq!("v2", cg.version());
        assert_eq!(Some(7340032), cg.current());
        assert_eq!(Some(8388608), cg.limit());
        assert_eq!(Some(8000000), cg.high_water());
        assert_eq!(2097152, cg.file_cache());
        assert_eq!(Some(2), cg.oom_kills());
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn without_a_limit_the_own_cgroup_is_read_and_v1_has_its_own_file_names() {
        let root = cgroup_fixture("v1");
        fs::write(root.join("proc/self/cgroup"), "5:cpu,cpuacct:/x\n3:memory:/docker/abc\n").unwrap();
        let own = root.join("sys/memory/docker/abc");
        fs::create_dir_all(&own).unwrap();
        fs::write(own.join("memory.usage_in_bytes"), "4096\n").unwrap();
        fs::write(own.join("memory.limit_in_bytes"), "9223372036854771712\n").unwrap();
        fs::write(own.join("memory.max_usage_in_bytes"), "8192\n").unwrap();
        fs::write(own.join("memory.stat"), "total_inactive_file 100\ntotal_active_file 50\ninactive_file 7\n").unwrap();
        fs::write(own.join("memory.oom_control"), "oom_kill_disable 0\nunder_oom 0\noom_kill 1\n").unwrap();

        let cg = Cgroup::locate(&root.join("proc"), &root.join("sys")).expect("a memory cgroup");
        assert_eq!("v1", cg.version());
        assert_eq!(Some(4096), cg.current());
        assert_eq!(None, cg.limit());
        assert_eq!(Some(8192), cg.high_water());
        assert_eq!(150, cg.file_cache());
        assert_eq!(Some(1), cg.oom_kills());

        fs::write(root.join("proc/self/cgroup"), "0::/../../etc\n").unwrap();
        assert!(Cgroup::locate(&root.join("proc"), &root.join("sys")).is_none(), "nothing is read outside the cgroup root");
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn the_peak_is_the_largest_sample_and_each_kind_keeps_its_own_maximum() {
        let mib = 1024 * 1024;
        let sample = |daemon: u64, workers: u64| {
            let procs = vec![proc(10, 1, 501, daemon, DAEMON), proc(22, 1, 501, workers, WORKER)];
            rss_sample(&procs, &[0, 1])
        };
        let mut track = Track::default();
        track.add(sample(4000, 100), Some((6000, 500)));
        track.add(sample(1000, 3500), Some((5000, 100)));
        track.add(sample(900, 200), None);
        assert_eq!(3, track.samples);
        assert_eq!(4500 * mib, track.peak.total);
        assert_eq!(Some(&(1, 3500 * mib)), track.peak.by_kind.get(&Kind::AxiomWorker));
        assert_eq!(Some(&(4000 * mib)), track.kind_max.get(&Kind::GradleDaemon));
        assert_eq!(6000, track.cgroup_peak);
        assert_eq!(5500, track.cgroup_peak_no_cache);
    }

    #[test]
    fn options_end_at_the_double_dash() {
        let args = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        let o = parse_options(&args(&["--name", "capture", "--log=p.tsv", "--interval-ms", "250", "--", "./gradlew", "--name", "x"])).unwrap();
        assert_eq!("capture", o.name);
        assert_eq!(PathBuf::from("p.tsv"), o.log);
        assert_eq!(250, o.interval_ms);
        assert_eq!(args(&["./gradlew", "--name", "x"]), o.command);

        assert!(parse_options(&args(&["--name", "x"])).unwrap_err().contains("after --"));
        assert!(parse_options(&args(&["--", "true"])).unwrap_err().contains("--name"));
        assert!(parse_options(&args(&["--name", "x", "--interval-ms", "0", "--", "true"])).is_err());
        assert!(parse_options(&args(&["--name", "x", "./gradlew"])).unwrap_err().contains("./gradlew"));
    }

    #[test]
    fn sizes_and_durations_are_readable() {
        assert_eq!("0", human_bytes(0));
        assert_eq!("512 KiB", human_bytes(512 * 1024));
        assert_eq!("340 MiB", human_bytes(340 * 1024 * 1024));
        assert_eq!("6.2 GiB", human_bytes(6_657_199_309));
        assert_eq!("340 ms", human_ms(340));
        assert_eq!("12.3 s", human_ms(12_345));
        assert_eq!("2m 05s", human_ms(125_900));
    }

    const GIB: u64 = 1024 * 1024 * 1024;

    fn log_of(rows: &[String]) -> Vec<Row> {
        parse_log(&format!("{LOG_HEADER}\n{}\n", rows.join("\n")))
    }

    #[test]
    fn the_report_says_which_phase_held_what() {
        let capture = format!(
            "phase=capture\twallMs=240000\texit=0\trssPeak={}\trssPeakByKind=gradle-daemon:1:{},gradle-worker:4:{},other:2:1048576\trssEnd={}\tcgroup=v2\tcgroupLimit={}\tcgroupPeakNoCache={}\thighWaterBefore={}\thighWaterAfter={}\toomKills=0\tcmd=./gradlew a=b",
            6 * GIB, 4 * GIB, 2 * GIB - 1048576, 4 * GIB, 16 * GIB, 7 * GIB, GIB, 9 * GIB);
        let replay = format!(
            "phase=replay\twallMs=60000\texit=1\trssPeak={}\trssPeakByKind=axiom-worker:8:{},gradle-daemon:1:{}\trssEnd={}\tcgroup=v2\tcgroupLimit={}\tcgroupPeakNoCache={}\thighWaterBefore={}\thighWaterAfter={}\toomKills=1",
            12 * GIB, 8 * GIB, 4 * GIB, 4 * GIB, 16 * GIB, 13 * GIB, 9 * GIB, 15 * GIB);
        let rows = log_of(&[capture, replay]);
        assert_eq!(2, rows.len());
        assert_eq!("./gradlew a=b", rows[0].text("cmd"), "a value may contain an equals sign");

        let text = render_report(&rows, "phases.tsv", false);
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!("[axiom] Phases recorded in phases.tsv", lines[0]);
        assert!(lines[1].trim_start().starts_with("phase"), "{text}");
        assert!(lines[2].contains("capture") && lines[2].contains("4m 00s") && lines[2].contains("80%"), "{text}");
        assert!(lines[2].contains("Gradle daemon x1 4.0 GiB, Gradle worker x4 2.0 GiB (+1 more)"), "{text}");
        assert!(lines[3].contains("replay") && lines[3].contains("20%") && lines[3].contains("axiom worker x8 8.0 GiB"), "{text}");
        assert!(lines[4].contains("total") && lines[4].contains("5m 00s"), "{text}");
        assert!(text.contains("limit: 16.0 GiB"), "{text}");
        assert!(text.contains("high-water mark (15.0 GiB, page cache included) was last raised during: replay"), "{text}");
        assert!(text.contains("WARNING: processes were killed for lack of memory during: replay (1)"), "{text}");

        let md = render_report(&rows, "phases.tsv", true);
        assert!(md.starts_with("### Axiom phases\n\n| phase | wall |"), "{md}");
        assert!(md.contains("| --- | ---: | ---: | ---: | ---: | --- | ---: | ---: |"), "{md}");
        assert!(md.contains("| capture | 4m 00s | 80% | 0 | 6.0 GiB |"), "{md}");
    }

    #[test]
    fn a_log_without_a_cgroup_has_no_cgroup_column() {
        let rows = log_of(&[format!("phase=pack\twallMs=300\texit=0\trssPeak={}\trssPeakByKind=axiom:1:{}\trssEnd=0", 200 * 1024 * 1024, 200 * 1024 * 1024)]);
        let text = render_report(&rows, "p.tsv", false);
        assert!(!text.contains("cgroup"), "{text}");
        assert!(text.contains("pack") && text.contains("300 ms") && text.contains("100%") && text.contains("axiom x1 200 MiB"), "{text}");
    }

    #[test]
    fn rows_are_appended_under_one_header() {
        let log = env::temp_dir().join(format!("axiom-phase-log-{}/nested/phases.tsv", std::process::id()));
        let _ = fs::remove_dir_all(log.parent().unwrap().parent().unwrap());
        append_row(&log, "phase=a\twallMs=1").unwrap();
        append_row(&log, "phase=b\twallMs=2").unwrap();
        assert_eq!(format!("{LOG_HEADER}\nphase=a\twallMs=1\nphase=b\twallMs=2\n"), fs::read_to_string(&log).unwrap());
        assert_eq!("a b", clean("a\tb"));
        let _ = fs::remove_dir_all(log.parent().unwrap().parent().unwrap());
    }
}
