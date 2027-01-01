package dev.axiom.cli;

import dev.axiom.apksim.ApksimBridge;
import dev.axiom.apksim.ApksimCli;
import dev.axiom.hash.AbsentResources;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.BytecodeSymbolGraph;
import dev.axiom.hash.DynamicAtoms;
import dev.axiom.hash.TaskEnvironmentAnalysis;
import dev.axiom.hash.TaskEnvironments;
import dev.axiom.merge.MergeQueueVerifier;
import dev.axiom.replay.CommitReplayOracle;
import dev.axiom.runner.AxiomDaemon;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.runner.InheritedNested;
import dev.axiom.runner.NestedClasses;
import dev.axiom.runner.Reconciliation;
import dev.axiom.select.ManifestReusePlanner;
import dev.axiom.select.Stage1Selector;
import dev.axiom.store.AxiomBinaryStore;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Phase 1 Axiom CLI ({@code snapshot}, {@code select}, {@code verify}).
 *
 * <p>Uses a simple, human-inspectable line-oriented Golden Witness Store ({@code .axg}) shared
 * identically with the native Rust {@code axiom-cli} binary:
 * <pre>
 * A\t<atomKey>\t<hash128>
 * T\t<testId>\t<passed:1|0>\t<sealed:1|0>\t<duration_us>\t<atom1,atom2,...>
 * (%, tab, CR and LF are percent-encoded in keys, ids and atoms, and the comma in the atoms of a T line)
 * </pre>
 */
public final class AxiomMain {

    private AxiomMain() {}

    public static void main(String[] args) throws Exception {
        int code;
        try {
            code = runCli(args);
        } catch (IOException | IllegalArgumentException e) {
            // What the user can act on: a wrong flag, a stale baseline, an incomplete capture
            if ("true".equalsIgnoreCase(System.getenv("AXIOM_DEBUG"))) throw e;
            System.err.println("[axiom] ERROR: " + describe(e));
            code = 1;
        }
        if (code != 0) {
            System.exit(code);
        }
    }

    /** The JDK's file exceptions have only the path as their message. */
    static String describe(Exception e) {
        String message = e.getMessage();
        if (e instanceof java.nio.file.NoSuchFileException) return "File not found: " + message;
        if (message != null && (e.getClass() == IOException.class || e.getClass() == IllegalArgumentException.class)) return message;
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /**
     * Runs one command and returns its exit code: 0, 1 for test failures (or a usage error), 2
     * for verify violations, {@value BuildStatus#EXIT_BUILD_NOT_SOUND} when {@code --build-status}
     * refuses the build. {@link #main} exits with it; tests call this instead. An exception is
     * left to the caller ({@code main} prints an IOException as one message and exits with 1).
     */
    public static int runCli(String... args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return 1;
        }
        String cmd = args[0];
        Map<String, String> flags = parseFlags(args, 1);
        if ("run".equals(cmd) || "daemon".equals(cmd)) {
            AxiomRunner.configureWorkerOptions(flags, "daemon".equals(cmd));
        }

        String target = flags.get("target");
        switch (cmd) {
            case "help", "--help", "-h" -> printUsage();
            case "promote", "apksim-promote" -> {
                if (!buildStatusAllows(Promotion.file(flags, "build-status"))) return BuildStatus.EXIT_BUILD_NOT_SOUND;
                Promotion input = Promotion.read(flags);
                if (input.pullRequest() && !cmd.equals("promote")) throw new IOException("--pull-request works with promote only");
                Path out = Promotion.file(flags, "out").toAbsolutePath();
                Files.createDirectories(out.getParent());
                if (Files.exists(out)) throw new IOException("Promotion needs a new output directory: " + out);
                Path stage = Files.createTempDirectory(out.getParent(), ".promote-");
                try {
                    if (cmd.equals("promote")) promote(input, flags, stage);
                    else ApksimCli.promote(input, flags, stage);
                    Files.writeString(stage.resolve("revision"), input.revision() + "\n");
                    if (input.pullRequest()) Files.writeString(stage.resolve(Promotion.PULL_REQUEST_MARKER), "");
                    Files.move(stage, out, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    if (Files.exists(stage)) {
                        try (var files = Files.list(stage)) {
                            for (Path file : files.toList()) Files.delete(file);
                        }
                        Files.delete(stage);
                    }
                }
                if (input.pullRequest()) System.out.printf("[axiom] Recorded this push for later pushes of the pull request: %s%n", out);
                else System.out.printf("[axiom] Promoted %d tests to %s%n", input.inventory().size(), out);
            }
            case "snapshot" -> snapshot(
                    Path.of(require(flags, "repo")),
                    Path.of(require(flags, "witness-dir")),
                    Path.of(require(flags, "out")),
                    target,
                    flags.containsKey("unsealed-out") ? Path.of(flags.get("unsealed-out")) : null,
                    true,
                    flags.containsKey("manifest") ? Path.of(flags.get("manifest")) : null, null, true, flags.containsKey("allow-empty"));
            case "select" -> {
                return runSelect(
                        Path.of(require(flags, "repo")),
                        Path.of(require(flags, "golden")),
                        target,
                        flags.containsKey("verbose"),
                        flags.containsKey("out") ? Path.of(flags.get("out")) : null,
                        flags.containsKey("manifest") ? Path.of(flags.get("manifest")) : null,
                        flags.containsKey("gradle-filter-out") ? Path.of(flags.get("gradle-filter-out")) : null,
                        flags.containsKey("gradle-tasks-out") ? Path.of(flags.get("gradle-tasks-out")) : null,
                        flags.containsKey("heavy-out") ? Path.of(flags.get("heavy-out")) : null,
                        flags.containsKey("build-status") ? Path.of(flags.get("build-status")) : null,
                        flags.containsKey("profile"),
                        flags.containsKey("profile-out") ? Path.of(flags.get("profile-out")) : null,
                        flags.containsKey("reasons-out") ? Path.of(flags.get("reasons-out")) : null,
                        flags.containsKey("durations-out") ? Path.of(flags.get("durations-out")) : null);
            }
            case "stage1" -> runStage1(
                    Path.of(require(flags, "repo")),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    flags.getOrDefault("changed", ""),
                    flags.containsKey("diff-file") ? flags.get("diff-file") : flags.getOrDefault("diff", ""),
                    flags.getOrDefault("base", ""),
                    flags.containsKey("graph") ? Path.of(flags.get("graph")) : null,
                    flags.containsKey("plan-out") ? Path.of(flags.get("plan-out")) : null,
                    flags.containsKey("gradle-tasks-out") ? Path.of(flags.get("gradle-tasks-out")) : null,
                    flags.getOrDefault("export-task", "axiomExportClasspath"),
                    flags.containsKey("baseline-manifest") ? Path.of(flags.get("baseline-manifest")) : null,
                    flags.containsKey("reused-manifest-out") ? Path.of(flags.get("reused-manifest-out")) : null,
                    flags.containsKey("expected-java-home") ? Path.of(flags.get("expected-java-home")) : null);
            case "graph" -> runGraph(
                    Path.of(require(flags, "repo")),
                    target);
            case "run" -> {
                return runRun(flags);
            }
            case "daemon" -> AxiomDaemon.startServer(
                    Integer.parseInt(flags.getOrDefault("port", "47831")),
                    Path.of(require(flags, "manifest")),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    resolveThreads(flags, memoryBudget(flags.get("memory-budget"), System.getenv("AXIOM_MEMORY_BUDGET"))));
            case "daemon-run" -> {
                int code = AxiomDaemon.sendRunRequest(
                        Integer.parseInt(flags.getOrDefault("port", "47831")),
                        flags.getOrDefault("tests", "ALL"),
                        "true".equalsIgnoreCase(flags.getOrDefault("reload", "false")));
                return code;
            }
            case "pack" -> runPack(
                    Path.of(require(flags, "golden")),
                    Path.of(require(flags, "out")));
            case "replay" -> runReplay(
                    Path.of(require(flags, "repo")),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    Integer.parseInt(flags.getOrDefault("commits", "50")),
                    flags.containsKey("graph") ? Path.of(flags.get("graph")) : null);
            case "delta" -> runDelta(
                    Path.of(require(flags, "base")),
                    Path.of(require(flags, "head")),
                    flags.getOrDefault("base-sha", "base"),
                    flags.getOrDefault("head-sha", "head"),
                    Path.of(require(flags, "out")));
            case "apply-delta" -> runApplyDelta(
                    Path.of(require(flags, "base")),
                    require(flags, "deltas"),
                    Path.of(require(flags, "out")));
            case "attest" -> runAttest(
                    Path.of(require(flags, "repo")),
                    Path.of(require(flags, "golden")),
                    Path.of(require(flags, "witness-dir")),
                    require(flags, "pr"),
                    require(flags, "base-commit"),
                    target,
                    Path.of(require(flags, "out")),
                    flags.containsKey("manifest") ? Path.of(flags.get("manifest")) : null, require(flags, "head-commit"),
                    require(flags, "repo-id"), require(flags, "suite"));
            case "apksim-baseline", "apksim-select", "apksim-verify" -> {
                return ApksimCli.run(cmd, flags);
            }
            case "merge-check" -> runMergeCheck(
                    Path.of(require(flags, "golden")),
                    require(flags, "attestations"),
                    flags);
            case "merge-batch" -> dev.axiom.merge.TrustedBatch.write(
                    Path.of(require(flags, "out")), require(flags, "repo-id"), require(flags, "suite"),
                    require(flags, "main-commit"), Path.of(require(flags, "golden")), require(flags, "attestations"),
                    require(flags, "heads"), flags.getOrDefault("base-stores", ""));
            case "test-tasks" -> {
                // For action.yml: the names of the Gradle Test tasks a baseline was captured from
                Set<String> names = new TreeSet<>();
                Path golden = Path.of(require(flags, "golden"));
                for (String atom : golden.toString().endsWith(".axb")
                        ? AxiomBinaryStore.readIndexed(golden).hashedAtomMap().keySet() : readGolden(golden).atoms().keySet()) {
                    if (TaskEnvironments.isTaskAtom(atom)) {
                        names.add(dev.axiom.boot.AxiomProbes.decodeField(atom.substring(atom.lastIndexOf(':') + 1)));
                    }
                }
                names.forEach(System.out::println);
            }
            case "verify" -> {
                return runVerify(
                        Path.of(require(flags, "repo")),
                        Path.of(require(flags, "golden")),
                        Path.of(require(flags, "actual-witness-dir")),
                        target,
                        flags.containsKey("manifest") ? Path.of(flags.get("manifest")) : null,
                        flags.containsKey("report-out") ? Path.of(flags.get("report-out")) : null);
            }
            case "audit" -> {
                return WitnessAudit.run(flags);
            }
            default -> {
                System.err.println("Unknown command: " + cmd);
                printUsage();
                return 1;
            }
        }
        return 0;
    }

    /**
     * {@code axiom run}. The build status is checked first and the flags are validated before
     * anything is changed: a run that is refused or misconfigured stops no daemon and starts
     * no worker.
     */
    private static int runRun(Map<String, String> flags) throws Exception {
        // A report of an earlier run must not pass for this one's, however this one ends
        Path reconcileOut = flags.containsKey("reconcile-out") ? Path.of(flags.get("reconcile-out")) : null;
        if (reconcileOut != null) Files.deleteIfExists(reconcileOut);
        Path manifest = Path.of(require(flags, "manifest"));
        AxiomRunner.Lane lane = AxiomRunner.Lane.parse(flags.get("lane"));
        long budget = memoryBudget(flags.get("memory-budget"), System.getenv("AXIOM_MEMORY_BUDGET"));
        if (flags.containsKey("build-status")) {
            if (!buildStatusAllows(Path.of(flags.get("build-status")))) {
                return BuildStatus.EXIT_BUILD_NOT_SOUND;
            }
        }
        // --retry-cwd is accepted and ignored: every worker now runs in its module's working directory
        if (flags.containsKey("isolated-retries")) {
            System.setProperty("axiom.runner.isolated.retries", flags.get("isolated-retries"));
        }
        if (flags.containsKey("worker-jvm-args")) {
            System.setProperty("axiom.worker.jvmargs", flags.get("worker-jvm-args"));
        }
        if (flags.containsKey("memory-log-seconds")) {
            System.setProperty("axiom.runner.memory.log.seconds", flags.get("memory-log-seconds"));
        }
        // A test needs its module's working directory, class path and JVM arguments to behave
        // as it does under Gradle, and only a forked worker has them. The fraction of a second
        // that a JVM start costs is not worth a false failure, so forking is the default
        // (--forked is still accepted).
        if (flags.containsKey("in-process")) {
            System.setProperty("axiom.runner.inprocess", "true");
        } else {
            System.setProperty("axiom.runner.forked", "true");
        }
        if (flags.containsKey("trace")) {
            System.setProperty("axiom.runner.trace", "true");
        }
        System.setProperty(AxiomRunner.LANE_PROPERTY, lane.label());
        if (flags.containsKey("stop-build-daemons")) {
            // A typo in a flag or a missing file must not cost anyone their daemons: check them all first
            validateSizingFlags(flags);
            validateRunInputs(flags);
            stopBuildDaemons();
        }
        AxiomRunner.LAST_UNMATCHED.set(0);
        AxiomRunner.RunSummary summary;
        try {
            summary = runDirect(
                    manifest,
                    flags.getOrDefault("tests", "ALL"),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    resolveThreads(flags, budget),
                    lane,
                    flags.containsKey("metrics-out") ? Path.of(flags.get("metrics-out")) : null);
        } catch (AxiomRunner.NothingMatchedException e) {
            // The run fails, and the report still says where every id went
            if (reconcileOut != null && e.report() != null) e.report().write(reconcileOut);
            throw e;
        }
        Reconciliation.Report report = summary.reconciliation();
        if (reconcileOut != null && report != null) {
            report.write(reconcileOut);
            System.out.println("[axiom-runner] Wrote the outcome of every requested id to " + reconcileOut);
        }
        int notRun = AxiomRunner.LAST_UNMATCHED.get();
        boolean strict = flags.containsKey("strict-reconcile");
        if (strict && report != null && !report.notAccountedFor().isEmpty()) {
            List<Reconciliation.Line> missing = report.notAccountedFor();
            List<String> shown = new ArrayList<>();
            for (Reconciliation.Line l : missing.subList(0, Math.min(5, missing.size()))) {
                shown.add(l.id() + " (" + l.outcome() + (l.detail().isEmpty() ? "" : ": " + l.detail()) + ")");
            }
            System.err.printf("[axiom] ERROR: --strict-reconcile: %d of %d requested id(s) have no outcome that accounts"
                    + " for them, e.g. %s. Exit code 1.%n", missing.size(), report.requested(), String.join("; ", shown));
            return 1;
        }
        if (notRun > 0 && !flags.containsKey("allow-unmatched")) {
            System.err.printf("[axiom] ERROR: %d requested test(s) are on no module classpath of %s and did not run. A test"
                    + " that must run and did not cannot pass: export every test task from the commit under test (axiom"
                    + " select --manifest names them), or pass --allow-unmatched to accept it. Exit code 1.%n", notRun, manifest);
            return 1;
        }
        return summary.failed() > 0 ? 1 : 0;
    }

    /** Checks the stamp of the compile build ({@code --build-status}) and prints the verdict. */
    private static boolean buildStatusAllows(Path statusFile) {
        BuildStatus.Decision d = BuildStatus.decide(statusFile, System.currentTimeMillis());
        if (d.proceed()) {
            System.out.println(d.message());
        } else {
            System.err.println(d.message());
        }
        return d.proceed();
    }

    /**
     * The {@code --memory-budget} (or {@code AXIOM_MEMORY_BUDGET}) in bytes, the flag first;
     * -1 if neither is set.
     *
     * @throws IllegalArgumentException if the value is not a positive size
     */
    public static long memoryBudget(String flagValue, String envValue) {
        boolean fromFlag = flagValue != null;
        String text = fromFlag ? flagValue : envValue;
        if (text == null || (!fromFlag && text.isBlank())) return -1L;
        long bytes = AxiomRunner.parseMemorySize(text);
        if (bytes <= 0L) {
            throw new IllegalArgumentException(
                    (fromFlag ? "--memory-budget" : "AXIOM_MEMORY_BUDGET") + " expects a size such as 24g or 512m, got: " + text);
        }
        return bytes;
    }

    /**
     * The memory the worker sizing may plan with: what is available, but never more than the
     * budget. With the available memory unknown, the budget is all there is to go by.
     */
    public static long budgetedAvailable(long availableBytes, long budgetBytes) {
        if (budgetBytes <= 0L) return availableBytes;
        return availableBytes <= 0L ? budgetBytes : Math.min(availableBytes, budgetBytes);
    }

    /**
     * {@code --stop-build-daemons}: the Gradle and Kotlin daemons and Gradle workers that are
     * still alive from the build hold memory the workers can use. Stops them, except the ones
     * this process runs under, and says how much memory that gave back.
     */
    private static void stopBuildDaemons() {
        double gib = 1024.0 * 1024.0 * 1024.0;
        long before = AxiomRunner.availableMemoryBytes();
        long t0 = System.nanoTime();
        AxiomRunner.DaemonStopResult r = AxiomRunner.stopBuildDaemons(DAEMON_STOP_GRACE_MS);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        long after = AxiomRunner.availableMemoryBytes();
        if (r.stopped().isEmpty() && r.alive().isEmpty()) {
            System.out.println("[axiom-runner] --stop-build-daemons: no Gradle daemon, Kotlin daemon or Gradle worker to stop");
        } else {
            System.out.printf("[axiom-runner] --stop-build-daemons: stopped %s in %d ms; available memory %.1f GiB -> %.1f GiB%n",
                    describeDaemons(r.stopped()), ms, before / gib, after / gib);
        }
        if (!r.killed().isEmpty()) {
            System.out.printf("[axiom-runner] %d of them did not exit within %d s of SIGTERM and were killed: %s%n",
                    r.killed().size(), DAEMON_STOP_GRACE_MS / 1000L, describeDaemons(r.killed()));
        }
        if (!r.alive().isEmpty()) {
            System.err.printf("[axiom-runner] WARNING: could not stop %s; they keep their memory%n", describeDaemons(r.alive()));
        }
        if (!r.spared().isEmpty()) {
            System.out.printf("[axiom-runner] Left running, because this run is part of their build: %s%n",
                    describeDaemons(r.spared()));
        }
        if (!r.otherJobs().isEmpty()) {
            System.out.printf("[axiom-runner] Left running, because they belong to another user or another job's cgroup: %s%n",
                    describeDaemons(r.otherJobs()));
        }
    }

    private static final long DAEMON_STOP_GRACE_MS = 15_000L;

    /**
     * Prints a run's notes: what each heavy class cost goes to {@code out}, next to the summary
     * (it is the per-PR critical path), and every other note to {@code err}.
     */
    public static void printNotes(List<String> notes, java.io.PrintStream out, java.io.PrintStream err) {
        for (String n : notes) {
            if (n.startsWith(AxiomRunner.HEAVY_CLASS_NOTE)) out.println("[axiom-runner] " + n);
            else err.println("  NOTE: " + n);
        }
    }

    /**
     * Fails on a malformed worker-sizing flag ({@code --threads}, {@code --max-workers} or
     * {@code AXIOM_MAX_WORKERS}, {@code --worker-heap}, {@code --heavy-heap},
     * {@code --memory-reserve}) the way {@link #resolveThreads} would, but before anything is changed.
     */
    public static void validateSizingFlags(Map<String, String> flags) {
        if (flags.containsKey("threads")) parseThreads(flags.get("threads"));
        String maxWorkers = flags.containsKey("max-workers") ? flags.get("max-workers") : System.getenv("AXIOM_MAX_WORKERS");
        if (maxWorkers != null && !maxWorkers.isBlank()) {
            try {
                Integer.parseInt(maxWorkers.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--max-workers (or AXIOM_MAX_WORKERS) expects a number, got: " + maxWorkers);
            }
        }
        for (String flag : new String[] {"worker-heap", "heavy-heap", "memory-reserve"}) {
            long size = flags.containsKey(flag) ? AxiomRunner.parseMemorySize(flags.get(flag)) : 0L;
            // A reserve of 0 is a choice; a heap of 0 is a worker that cannot start
            if (size < 0L || (size == 0L && flags.containsKey(flag) && !flag.equals("memory-reserve"))) {
                throw new IllegalArgumentException("--" + flag + " expects a size such as 4g or 512m, got: " + flags.get(flag));
            }
        }
    }

    /** {@code --threads}: a positive number, surrounding blanks allowed. */
    static int parseThreads(String text) {
        try {
            int n = Integer.parseInt(text.trim());
            if (n > 0) return n;
        } catch (NumberFormatException | NullPointerException e) {
            // reported below
        }
        throw new IllegalArgumentException("--threads expects a positive number, got: " + text);
    }

    /**
     * Fails on run inputs that do not exist, before anything is changed: the manifest, a
     * {@code --tests @file}, and the golden store that {@code --tests ALL} (the default) runs.
     */
    public static void validateRunInputs(Map<String, String> flags) {
        Path manifest = Path.of(require(flags, "manifest"));
        if (!Files.isRegularFile(manifest)) {
            throw new IllegalArgumentException("--manifest " + manifest + " does not exist");
        }
        String tests = flags.getOrDefault("tests", "ALL").trim();
        if (tests.startsWith("@") && !Files.isRegularFile(Path.of(tests.substring(1)))) {
            throw new IllegalArgumentException("--tests " + tests + ": the file does not exist");
        }
        if ("ALL".equalsIgnoreCase(tests) && (!flags.containsKey("golden") || !Files.isRegularFile(Path.of(flags.get("golden"))))) {
            throw new IllegalArgumentException("--tests ALL runs every test of the golden store, and "
                    + (flags.containsKey("golden") ? "--golden " + flags.get("golden") + " does not exist" : "no --golden was given")
                    + ". Pass --golden <golden.axg|.axb>, or name the tests with --tests @file / id,id.");
        }
    }

    /** "2 Gradle daemon(s), 1 Kotlin daemon(s) (pids 12, 34, 56)". */
    private static String describeDaemons(List<AxiomRunner.BuildDaemon> daemons) {
        Map<String, Integer> byKind = new TreeMap<>();
        List<String> pids = new ArrayList<>();
        for (AxiomRunner.BuildDaemon d : daemons) {
            byKind.merge(d.kind(), 1, Integer::sum);
            pids.add(Long.toString(d.pid()));
        }
        List<String> parts = new ArrayList<>();
        byKind.forEach((kind, n) -> parts.add(n + " " + kind + "(s)"));
        return String.join(", ", parts) + " (pid " + AxiomRunner.sampleOf(pids, 20) + ")";
    }

    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target) throws IOException {
        runSnapshot(repo, witnessDir, outFile, target, null);
    }

    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target, Path unsealedOut)
            throws IOException {
        runSnapshot(repo, witnessDir, outFile, target, unsealedOut, true);
    }

    /** @param createdCode whether witnesses get the code their methods create (only tests turn it off) */
    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target, Path unsealedOut,
            boolean createdCode) throws IOException {
        runSnapshot(repo, witnessDir, outFile, target, unsealedOut, createdCode, null);
    }

    /**
     * Captures a golden store ({@code .axg}) from compiled repository atoms, recorded witnesses, and
     * optionally a classpath manifest ({@code --manifest}) so per-task runtime environments
     * ({@code TASK:} atoms) are tracked alongside bytecode and resource atoms.
     *
     * @param createdCode whether witnesses get the code their methods create (only tests turn it off)
     * @param manifestFile optional {@code classpaths.tsv} from {@code axiom-export.init.gradle.kts}
     */
    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target, Path unsealedOut,
            boolean createdCode, Path manifestFile) throws IOException {
        snapshot(repo, witnessDir, outFile, target, unsealedOut, createdCode, manifestFile, null, false, true);
    }

    private static void promote(Promotion input, Map<String, String> flags, Path stage) throws IOException {
        Path manifest = flags.containsKey("manifest") ? Promotion.file(flags, "manifest") : null;
        var rows = manifest == null ? Map.<String, AxiomRunner.ModuleClasspath>of() : AxiomRunner.readManifest(manifest);
        GoldenStore base = readGolden(input.golden());
        if (base.tests().isEmpty() || base.atoms().keySet().stream().noneMatch(k -> k.startsWith("H:"))) {
            throw new IOException("Expected a populated JVM baseline");
        }
        if ((manifest != null && rows.isEmpty())
                || base.atoms().keySet().stream().anyMatch(TaskEnvironments::isTaskAtom) != (manifest != null)) {
            throw new IOException("Use the same manifest mode as the baseline and a nonempty current manifest");
        }
        var selection = computeSelection(input.repo(), input.golden(), input.target(), rows);
        // A selection for a bare method covers all its current parameterized invocations.
        Set<String> reusable = new HashSet<>(selection.toSkip());
        reusable.removeIf(id -> {
            String method = baseMethodTestId(id);
            return method != null && selection.toRun().contains(method);
        });
        Path witnesses = Promotion.file(flags, "witness-dir");
        if (!Files.isDirectory(witnesses)) throw new IOException("Missing fresh witness directory");
        snapshot(input.repo(), witnesses, stage.resolve("golden.axb"), input.target(), null, true, manifest,
                new Refresh(input, reusable, selection.toRun(), base.tests(), base.atoms()), true, true);
    }

    private record Refresh(Promotion input, Set<String> skipped, Set<String> selected, Map<String, WitnessRecord> previous, Map<String, String> baseAtoms) {}

    private static void snapshot(Path repo, Path witnessDir, Path outFile, String target, Path unsealedOut,
            boolean createdCode, Path manifestFile, Refresh promotion, boolean requireCurrent, boolean allowEmpty)
            throws IOException {
        long t0 = System.nanoTime();
        Map<String, AxiomRunner.ModuleClasspath> manifestRows = Map.of();
        if (manifestFile != null) {
            if (!Files.isRegularFile(manifestFile)) {
                throw new IllegalArgumentException("--manifest " + manifestFile + " does not exist");
            }
            manifestRows = AxiomRunner.readManifest(manifestFile);
        }
        if (promotion == null) manifestRows = CaptureInventory.checkTasks(witnessDir, manifestRows);
        TaskEnvironments.ManifestContext manifestCtx = (manifestFile != null && !manifestRows.isEmpty())
                ? TaskEnvironments.prepareManifestContext(repo, manifestRows) : null;
        Set<String> manifestCoveredDirs = manifestCtx != null ? manifestCtx.coveredClassDirs() : null;
        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(
                repo, target, manifestCoveredDirs);
        Map<String, String> atoms = stats.atoms();
        // The walk that hashed the repository has listed its source files: no second and third walk
        DynamicAtoms.RepoIndex sources = new DynamicAtoms.RepoIndex(repo, stats, manifestCtx != null);
        // Library code runs without probes when the capture exports a manifest (see ExternalCode): each
        // external jar is then part of TASK:. That holds only with the manifest, and not for a jar with
        // this repository's classes, whose edits have to reach the test through its own witness
        Map<String, Boolean> jarsWithOwnClasses = new java.util.concurrent.ConcurrentHashMap<>();
        var gradleResults = new CaptureInventory.Reconciliation();
        WitnessSet witnessSet = settleWitnesses(witnessDir, sources,
                file -> manifestCtx != null && externalJarsHoldNoneOf(file, atoms, jarsWithOwnClasses),
                manifestCtx != null ? new AbsentResources(manifestCtx, manifestRows) : null, requireCurrent, gradleResults);
        if (!allowEmpty && witnessSet.records().isEmpty()) {
            throw new IOException("No recorded tests in " + witnessDir + ". Run the full test suite with the shadow"
                    + " init script first. For an APKSim seed, pass --allow-empty.");
        }
        Map<String, WitnessRecord> witnesses = witnessSet.records();
        Map<String, WitnessRecord> carried = new TreeMap<>();
        if (promotion != null) {
            boolean pullRequest = promotion.input().pullRequest();
            if (!pullRequest && !gradleResults.failedClasses().isEmpty()) {
                throw new IOException("Setup or teardown failed in " + gradleResults.failedClasses().keySet()
                        + ". Promote a run in which every selected test passes.");
            }
            if (stats.classFileCount() == 0) throw new IOException("No compiled classes for promotion");
            var previous = promotion.previous();
            Set<String> inventory = promotion.input().inventory();
            if (pullRequest) {
                // Every test that the base or the selection knows stays known. One without a result is no pass
                inventory = new TreeSet<>(previous.keySet());
                inventory.addAll(promotion.selected());
                Set<String> ranMethods = new HashSet<>();
                for (String id : witnesses.keySet()) ranMethods.add(baseMethodTestId(id));
                inventory.removeIf(id -> !previous.containsKey(id) && ranMethods.contains(id));
            } else {
                promotion.input().checkCoverage(witnesses.keySet(), promotion.skipped());
                for (WitnessRecord record : witnesses.values()) {
                    if (!record.passed()) throw new IOException("Failed witness: " + record.testId());
                }
            }
            for (String id : inventory) {
                if (witnesses.containsKey(id)) continue;
                WitnessRecord record = previous.get(id);
                if (pullRequest && !promotion.skipped().contains(id)) {
                    // Selected, but it has no result: skipped, removed, or its JVM died. It runs until it has one
                    record = new WitnessRecord(id, false, false, record == null ? 0 : record.durationUs(),
                            record == null ? List.of() : record.atoms());
                }
                carried.put(id, record);
                for (String atom : record.atoms()) {
                    if (DynamicAtoms.isDynamic(atom)) witnessSet.dynamicAtoms().add(atom);
                }
            }
        }
        // Files, resources and services that tests looked up: hashed now, re-hashed from the working tree by `select`
        atoms.putAll(DynamicAtoms.compute(sources, witnessSet.dynamicAtoms(), stats));
        int fingerprintedTasks = 0;
        if (manifestFile != null) {
            TaskEnvironments.Computed taskEnv = TaskEnvironments.computeDetailed(
                    repo, manifestRows, stats.looseClassByteHashes(), stats.looseFileByteHashes(), true, manifestCtx, null);
            atoms.putAll(taskEnv.atoms());
            addClassInputs(atoms, stats);
            fingerprintedTasks = taskEnv.rowKeyToAtom().size();
            witnessSet = attachTaskEnvironments(witnessSet, taskEnv, manifestRows, atoms, manifestCtx, carried);
            if (promotion != null) checkFreshTasks(witnesses.keySet(), witnessSet, atoms, promotion.previous());
            witnesses = witnessSet.records();
            atoms.putAll(taskEnv.encodeMetadataAtoms(computeTaskWitnessCapability(witnessSet),
                    tasksWithoutArchUnit(witnessSet), loadedUnread(witnessSet, taskEnv.dirAndTaskToAtom(), atoms,
                            carried.keySet(), promotion)));
        }
        if (!carried.isEmpty() && manifestFile == null) witnesses.putAll(carried);
        if (createdCode) witnesses = withCreatedCode(witnesses, stats.enclosures(), atoms);

        rerunUnrecordedClasses(gradleResults, atoms, witnesses, manifestFile != null, repo, target);
        if (promotion != null) {
            AxiomBinaryStore.writeBinary(outFile, new GoldenStore(atoms, witnesses));
            return;
        }
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
            w.write("#AXIOM-GOLDEN-V4 " + atoms.size() + " " + witnesses.size() + "\n");
            for (Map.Entry<String, String> e : atoms.entrySet()) {
                w.write("A\t" + encodeField(e.getKey()) + "\t" + e.getValue() + "\n");
            }
            // Lines are made in parallel and written in order, some at a time: together they can take gigabytes
            List<WitnessRecord> records = new ArrayList<>(witnesses.values());
            for (int from = 0; from < records.size(); from += 256) {
                for (String line : records.subList(from, Math.min(from + 256, records.size())).parallelStream()
                        .map(rec -> "T\t" + encodeField(rec.testId) + "\t" + (rec.passed ? "1" : "0")
                                + "\t" + (rec.sealed ? "1" : "0") + "\t" + rec.durationUs + "\t"
                                + joinAtoms(rec.atoms) + "\n").toList()) {
                    w.write(line);
                }
            }
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom] Snapshot complete in %d ms: %d .class files, %d canonical atoms, %d test witnesses -> %s%n",
                elapsedMs, stats.classFileCount(), atoms.size(), witnesses.size(), outFile);
        if (manifestFile != null) {
            System.out.printf("[axiom] Task environments: %d test task(s) fingerprinted from %s%n",
                    fingerprintedTasks, manifestFile);
        }
        if (stats.classFileCount() == 0 && !witnesses.isEmpty()) {
            System.err.println("[axiom] WARNING: Hashed 0 .class files under --repo " + repo.toAbsolutePath()
                    + (target != null ? " (target=" + target + ")" : "")
                    + ". Ensure --repo points to the workspace root (including sibling composites) and modules are compiled.");
        }
        printUnsealedReport(witnessSet);
        if (unsealedOut != null) {
            if (unsealedOut.getParent() != null) Files.createDirectories(unsealedOut.getParent());
            StringBuilder sb = new StringBuilder("# test id\twhy it is unsealed: KIND @ call site; ...\n");
            for (Map.Entry<String, List<String>> e : witnessSet.unsealedTests().entrySet()) {
                sb.append(encodeField(e.getKey())).append('\t').append(encodeField(String.join("; ", e.getValue()))).append('\n');
            }
            Files.writeString(unsealedOut, sb.toString(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Makes {@code select} run every test of a class whose setup or teardown failed, or that has a result
     * without a witness. A test without a witness runs when the baseline does not know its declaration.
     */
    private static void rerunUnrecordedClasses(CaptureInventory.Reconciliation results, Map<String, String> atoms,
            Map<String, WitnessRecord> witnesses, boolean withManifest, Path repo, String target) throws IOException {
        Set<String> classes = new TreeSet<>(results.unrecordedClasses());
        classes.addAll(results.failedClasses().keySet());
        if (classes.isEmpty()) return;
        Set<String> forgotten = new HashSet<>();
        atoms.keySet().removeIf(key -> {
            if (key.startsWith(TaskEnvironments.HEIR_PREFIX)) {
                String[] heir = TaskEnvironments.heirOf(key);
                boolean own = classIn(heir[0], classes) != null;
                if (own) forgotten.add(heir[0]);
                return own || classIn(heir[1], classes) != null;
            }
            String id = key.startsWith("TDECL:") ? key.substring("TDECL:".length())
                    : key.startsWith(TaskEnvironments.TMEM_PREFIX) ? key.substring(key.indexOf('|') + 1) : null;
            String cls = id == null ? null : classIn(id, classes);
            if (cls != null) forgotten.add(cls);
            return cls != null;
        });
        for (var failed : results.failedClasses().entrySet()) {
            String cls = failed.getKey();
            if (target == null && !atoms.containsKey("H:" + cls.replace('.', '/'))) {
                throw new IOException("Gradle reported " + failed.getValue() + " for " + cls + ", which is not a class under"
                        + " --repo " + repo + ": the test engine failed. Fix the failure in Gradle's test report and capture again.");
            }
            for (var e : witnesses.entrySet()) {
                WitnessRecord r = e.getValue();
                if (cls.equals(classIn(r.testId, Set.of(cls)))) {
                    e.setValue(new WitnessRecord(r.testId, false, r.sealed, r.durationUs, r.atoms));
                }
            }
            // Without a manifest an inherited test is not known by its class: keep the class itself as failed
            if (!withManifest || !forgotten.contains(cls)) {
                String id = cls + "#" + failed.getValue();
                witnesses.put(id, new WitnessRecord(id, false, false, 0, List.of("H:" + cls.replace('.', '/'))));
            }
        }
        if (!results.failedClasses().isEmpty()) {
            System.err.println("[axiom] WARNING: setup or teardown failed in " + results.failedClasses().size()
                    + " test class(es): " + AxiomRunner.sampleOf(results.failedClasses().keySet(), 10)
                    + ". All their tests will be selected until a capture in which they pass.");
        }
    }

    /** The class of {@code classes} that has the test, also through a nested class; null if none does. */
    private static String classIn(String testId, Set<String> classes) {
        AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(testId, 0L);
        if (spec == null) return null;
        String cls = spec.className();
        while (!classes.contains(cls)) {
            int dollar = cls.lastIndexOf('$');
            if (dollar <= 0) return null;
            cls = cls.substring(0, dollar);
        }
        return cls;
    }

    /** The unsealed floor, broken down so it can be acted on: these tests run on every PR. */
    private static void printUnsealedReport(WitnessSet ws) {
        int total = ws.records().size();
        int unsealed = ws.unsealedTests().size();
        System.out.printf("[axiom] Unsealed tests (run on every PR): %d of %d | tests with exactly tracked lookups: %d (%d file/resource/service atoms)%n",
                unsealed, total, ws.testsWithTrackedLookups(), ws.dynamicAtoms().size());
        if (unsealed == 0) return;
        Map<String, Integer> byKind = new TreeMap<>();
        Map<String, Integer> bySite = new TreeMap<>();
        for (List<String> reasons : ws.unsealedTests().values()) {
            Set<String> kinds = new TreeSet<>();
            for (String r : reasons) {
                int at = r.indexOf(" @ ");
                kinds.add(at < 0 ? r : r.substring(0, at));
                bySite.merge(r, 1, Integer::sum);
            }
            for (String k : kinds) byKind.merge(k, 1, Integer::sum);
        }
        System.out.println("  tests per reason (a test can have several):");
        byKind.entrySet().stream()
                .sorted((x, y) -> y.getValue() - x.getValue())
                .forEach(e -> System.out.printf("    %6d  %s%n", e.getValue(), e.getKey()));
        System.out.println("  call sites that unseal the most tests:");
        bySite.entrySet().stream()
                .sorted((x, y) -> y.getValue() - x.getValue())
                .limit(10)
                .forEach(e -> System.out.printf("    %6d  %s%n", e.getValue(), e.getKey()));
    }

    public static SelectionResult computeSelection(Path repo, Path goldenFile, String target) throws IOException {
        return computeSelection(repo, goldenFile, target, Map.of());
    }

    public static SelectionResult computeSelection(
            Path repo,
            Path goldenFile,
            String target,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows) throws IOException {
        return computeSelection(repo, goldenFile, target, manifestRows, null);
    }

    public static SelectionResult computeSelection(
            Path repo,
            Path goldenFile,
            String target,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            SelectionProfile profile) throws IOException {
        return select(repo, goldenFile, target, manifestRows, profile, false, false).result();
    }

    private record Selection(
            SelectionResult result,
            AxiomRunner.TestClassIndexes indexes,
            Map<String, SelectionCosts.History> history) {}

    private static Selection select(
            Path repo,
            Path goldenFile,
            String target,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            SelectionProfile profile,
            boolean durations,
            boolean reasonsReport) throws IOException {
        long computeT0 = System.nanoTime();
        boolean hasManifest = manifestRows != null && !manifestRows.isEmpty();

        // Phase 1: Shared validated classpath traversal (reused by repo hashing, task env, analysis, membership)
        long tTraversal0 = System.nanoTime();
        TaskEnvironments.ManifestContext manifestCtx = hasManifest
                ? TaskEnvironments.prepareManifestContext(repo, manifestRows) : null;
        Set<String> manifestCoveredDirs = manifestCtx != null ? manifestCtx.coveredClassDirs() : null;
        if (profile != null) {
            profile.manifestTraversalMs = SelectionProfile.nanosToMs(System.nanoTime() - tTraversal0);
            if (manifestCtx != null) {
                profile.manifestEntriesTotal = manifestCtx.totalEntries();
                profile.manifestEntriesUnique = manifestCtx.uniqueEntries();
                profile.coveredClassDirs = manifestCoveredDirs.size();
            }
            profile.sampleHeap();
        }

        // Phase 2: Repository hashing overlapped with golden loading.
        // For ascending .axb stores, keep the compact IndexedStore directly instead of materializing
        // a million-node TreeMap and per-test atom lists.
        long tLoadHash0 = System.nanoTime();
        GoldenStore golden = null;
        AxiomBinaryStore.IndexedStore indexedGolden = null;
        Map<String, String> goldenAtoms;
        AxiomCanonicalHasher.HashStats stats;
        long goldenLoadNanos;
        long repoHashNanos;
        boolean isBinary = goldenFile.toString().endsWith(".axb");
        try (AxiomCanonicalHasher.PendingHash hashing =
                AxiomCanonicalHasher.startHashingRepository(repo, target, manifestCoveredDirs, false)) {
            long tGold0 = System.nanoTime();
            if (isBinary) {
                AxiomBinaryStore.IndexedStore idx = AxiomBinaryStore.readIndexed(goldenFile);
                if (idx.atomsStrictlyAscending) {
                    indexedGolden = idx;
                    goldenAtoms = idx.hashedAtomMap();
                } else {
                    golden = idx.toGoldenStore();
                    goldenAtoms = golden.atoms;
                }
            } else {
                golden = readGolden(goldenFile);
                goldenAtoms = golden.atoms;
            }
            goldenLoadNanos = System.nanoTime() - tGold0;
            stats = hashing.await();
            repoHashNanos = hashing.elapsedNanos();
        }
        int totalGoldenTests = indexedGolden != null ? indexedGolden.testIds.length : golden.tests.size();
        if (profile != null) {
            profile.loadAndHashWallMs = SelectionProfile.nanosToMs(System.nanoTime() - tLoadHash0);
            profile.goldenLoadMs = SelectionProfile.nanosToMs(goldenLoadNanos);
            profile.repoHashMs = SelectionProfile.nanosToMs(repoHashNanos);
            profile.goldenFormat = isBinary ? "axb" : "axg";
            profile.goldenIndexedMode = indexedGolden != null;
            try {
                profile.goldenBytes = Files.size(goldenFile);
            } catch (IOException ignored) {
            }
            profile.goldenAtoms = goldenAtoms.size();
            profile.goldenTests = totalGoldenTests;
            profile.repoClassFiles = stats.classFileCount();
            profile.repoClassBytes = stats.classFileBytes();
            profile.repoXmlResources = stats.xmlResourceCount();
            profile.repoManifestsAndAssets = stats.manifestAndAssetCount();
            profile.repoCurrentAtoms = stats.atoms().size();
            profile.sampleHeap();
        }

        Map<String, String> currentAtoms = stats.atoms();

        // Phase 3: Dynamic lookups (FILE:/RES:/SVC: atoms exist only because a test looked that up)
        long tDyn0 = System.nanoTime();
        List<String> dynamicKeys = DynamicAtoms.dynamicKeys(goldenAtoms);
        if (!dynamicKeys.isEmpty()) {
            currentAtoms.putAll(DynamicAtoms.compute(repo, dynamicKeys, stats));
        }
        if (profile != null) {
            profile.dynamicLookupsMs = SelectionProfile.nanosToMs(System.nanoTime() - tDyn0);
            profile.dynamicKeys = dynamicKeys.size();
            profile.sampleHeap();
        }

        checkClassSelection(golden, indexedGolden, manifestRows);

        // Phase 4 & 5: Task environment digests and task membership discovery (TMEM:)
        boolean goldenHasTasks = TaskEnvironments.hasTaskAtoms(goldenAtoms);
        TaskEnvironments.Computed curTaskEnv = null;
        Map<String, String> tmemAtoms = Map.of();
        AxiomRunner.TestClassIndexes testIndexes = null;
        if (goldenHasTasks) {
            if (hasManifest) {
                long tEnv0 = System.nanoTime();
                curTaskEnv = TaskEnvironments.computeDetailed(
                        repo, manifestRows, stats.looseClassByteHashes(), stats.looseFileByteHashes(),
                        false, manifestCtx, profile);
                currentAtoms.putAll(curTaskEnv.atoms());
                if (goldenAtoms.containsKey(CLASS_INPUT_VERSION)) addClassInputs(currentAtoms, stats);
                if (profile != null) {
                    profile.taskEnvironmentsMs = SelectionProfile.nanosToMs(System.nanoTime() - tEnv0);
                    profile.sampleHeap();
                }

                long tMem0 = System.nanoTime();
                testIndexes = AxiomRunner.indexTestClassRowsCombined(manifestRows);
                java.util.Collection<String> witnessedIds = indexedGolden != null
                        ? java.util.Arrays.asList(indexedGolden.testIds)
                        : golden.tests.keySet();
                tmemAtoms = computeTaskMemberships(
                        currentAtoms, witnessedIds, manifestRows, curTaskEnv,
                        testIndexes.runnerIndex(), testIndexes.membershipIndex(), manifestCtx, profile);
                if (!tmemAtoms.isEmpty()) {
                    currentAtoms.putAll(tmemAtoms);
                }
                if (profile != null) {
                    profile.membershipDiscoveryMs = SelectionProfile.nanosToMs(System.nanoTime() - tMem0);
                    profile.membershipTmemAtoms = tmemAtoms.size();
                    profile.sampleHeap();
                }
            } else {
                System.err.println(
                        "[axiom] WARNING: golden store tracks per-task runtime environments (TASK: atoms), "
                                + "but no --manifest was given (or it has no rows); selecting every test with a TASK: witness. "
                                + "Pass --manifest <classpaths.tsv> to compare task environments.");
            }
        } else if (hasManifest) {
            System.err.println(
                    "[axiom] WARNING: --manifest was provided, but golden store has no TASK: atoms (captured without --manifest). "
                            + "Re-run `axiomatic snapshot --manifest <classpaths.tsv>` to track build-logic and classpath changes.");
        }

        // Phase 6: Atom diff (changed: another hash than in the baseline, gone since, or new)
        long tDiff0 = System.nanoTime();
        dev.axiom.store.AtomDiff.Changed diff = dev.axiom.store.AtomDiff.between(goldenAtoms, currentAtoms);
        int goldenMetaCount = countTaskMetadataAtoms(goldenAtoms);
        int missingMeta = 0;
        Set<String> changedAtoms = diff.atoms();
        if (goldenMetaCount > 0) {
            for (java.util.Iterator<String> it = changedAtoms.iterator(); it.hasNext(); ) {
                String k = it.next();
                if (TaskEnvironments.isTaskMetadataAtom(k)) {
                    it.remove();
                    if (goldenAtoms.containsKey(k)) missingMeta++;
                }
            }
        }
        int missingFromCurrent = Math.max(0, diff.missingFromCurrent() - missingMeta);
        if (profile != null) {
            profile.atomDiffMs = SelectionProfile.nanosToMs(System.nanoTime() - tDiff0);
            profile.changedAtoms = changedAtoms.size();
            profile.missingFromCurrent = missingFromCurrent;
            profile.sampleHeap();
        }
        int goldenSemanticAtoms = Math.max(0, goldenAtoms.size() - goldenMetaCount);
        if (goldenSemanticAtoms >= 100 && missingFromCurrent > goldenSemanticAtoms / 2) {
            System.err.printf(
                    "[axiom] WARNING: %d / %d baseline atoms are missing under --repo %s (%d .class files hashed). "
                            + "Check that --repo matches the workspace root used for `snapshot` (including sibling composites) and that modules are compiled.%n",
                    missingFromCurrent, goldenSemanticAtoms, repo.toAbsolutePath(), stats.classFileCount());
        }

        // Phase 7: Diagnose changed TASK: atoms and evaluate strict Tier-1 narrowing for witnessed tests.
        // Raw TASK: atoms stay in changedAtoms so attestations and merge-queue drift stay conservative.
        long tTaskAnalysis0 = System.nanoTime();
        final GoldenStore goldenRef = golden;
        TaskEnvironmentAnalysis.AnalysisResult taskAnalysis = curTaskEnv != null
                ? TaskEnvironmentAnalysis.analyzeTaskChanges(
                        repo, goldenAtoms, currentAtoms, changedAtoms,
                        manifestRows, curTaskEnv, stats.looseClassByteHashes(),
                        stats.looseClassPaths(), stats.looseFileByteHashes(),
                        indexedGolden == null
                                ? (() -> goldenRef.tests.values().stream().map(WitnessRecord::atoms).iterator())
                                : null,
                        indexedGolden, manifestCtx)
                : TaskEnvironmentAnalysis.AnalysisResult.EMPTY;
        if (profile != null) {
            profile.taskChangeAnalysisMs = SelectionProfile.nanosToMs(System.nanoTime() - tTaskAnalysis0);
            profile.changedTasks = taskAnalysis.taskChanges().size();
            profile.narrowedTasks = taskAnalysis.narrowedTasks().size();
            profile.invalidatedTasks = Math.max(0, taskAnalysis.taskChanges().size() - taskAnalysis.narrowedTasks().size());
            profile.sampleHeap();
        }

        // Phase 8: Impacted test selection (witnesses, conservative floor, TDECL:, TMEM:)
        long tImpact0 = System.nanoTime();
        Set<String> toRun = new TreeSet<>();
        Map<String, List<String>> reasons = new TreeMap<>();

        // A narrowed task still affects witnesses with service or colliding resource lookups.
        Set<String> changedLookup = new HashSet<>(changedAtoms);
        changedLookup.removeAll(taskAnalysis.narrowedTasks());
        boolean checkLookups = !taskAnalysis.retainedLookups().isEmpty();

        int witnessSelectedCount = 0;
        int floorSelectedCount = 0;
        if (indexedGolden != null) {
            if (!changedLookup.isEmpty() || checkLookups) {
                Map<Integer, Set<String>> impactedByTest = new HashMap<>();
                for (String atom : changedLookup) {
                    int atomId = indexedGolden.findAtomId(atom);
                    if (atomId < 0) continue;
                    int[] postings = indexedGolden.invertedIndex[atomId];
                    for (int tIdx : postings) {
                        impactedByTest.computeIfAbsent(tIdx, k -> new TreeSet<>()).add(atom);
                    }
                }
                if (checkLookups) {
                    for (Map.Entry<String, Set<String>> re : taskAnalysis.retainedLookups().entrySet()) {
                        String taskAtom = re.getKey();
                        int taskAid = indexedGolden.findAtomId(taskAtom);
                        if (taskAid < 0) continue;
                        int[] taskPostings = indexedGolden.invertedIndex[taskAid];
                        if (taskPostings.length == 0) continue;
                        java.util.BitSet inTask = new java.util.BitSet(indexedGolden.testIds.length);
                        for (int tIdx : taskPostings) inTask.set(tIdx);
                        for (String lookupKey : re.getValue()) {
                            int lAid = indexedGolden.findAtomId(lookupKey);
                            if (lAid < 0) continue;
                            for (int tIdx : indexedGolden.invertedIndex[lAid]) {
                                if (inTask.get(tIdx)) {
                                    impactedByTest.computeIfAbsent(tIdx, k -> new TreeSet<>()).add(taskAtom);
                                }
                            }
                        }
                    }
                }
                for (Map.Entry<Integer, Set<String>> ie : impactedByTest.entrySet()) {
                    String tid = indexedGolden.testIds[ie.getKey()];
                    toRun.add(tid);
                    reasons.computeIfAbsent(tid, k -> new ArrayList<>()).addAll(ie.getValue());
                    witnessSelectedCount++;
                }
            }

            // Conservative soundness: any previously failed, unsealed, or code-empty witness MUST run.
            for (int t = 0; t < indexedGolden.testIds.length; t++) {
                String tid = indexedGolden.testIds[t];
                if (!indexedGolden.testPassed[t]) {
                    if (toRun.add(tid)) floorSelectedCount++;
                    reasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("PREVIOUSLY_FAILED");
                } else if (!indexedGolden.testSealed[t]) {
                    if (toRun.add(tid)) floorSelectedCount++;
                    reasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("UNSEALED");
                } else if (!indexedGolden.testHasNonTaskAtom[t]) {
                    if (toRun.add(tid)) floorSelectedCount++;
                    reasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("EMPTY_WITNESS");
                }
            }
        } else {
            if (!changedLookup.isEmpty() || checkLookups) {
                for (WitnessRecord rec : golden.tests.values()) {
                    Set<String> impactedBy = null;
                    for (String atom : rec.atoms) {
                        if (changedLookup.contains(atom)
                                || (checkLookups && TaskEnvironments.isTaskAtom(atom) && taskAnalysis.retainsTask(atom, rec.atoms))) {
                            if (impactedBy == null) impactedBy = new TreeSet<>();
                            impactedBy.add(atom);
                        }
                    }
                    if (impactedBy != null) {
                        toRun.add(rec.testId);
                        // Each atom once, in ascending order
                        reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).addAll(impactedBy);
                        witnessSelectedCount++;
                    }
                }
            }

            // Conservative soundness: any previously failed, unsealed, or code-empty witness MUST run.
            for (WitnessRecord rec : golden.tests.values()) {
                if (!rec.passed) {
                    if (toRun.add(rec.testId)) floorSelectedCount++;
                    reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("PREVIOUSLY_FAILED");
                } else if (!rec.sealed) {
                    if (toRun.add(rec.testId)) floorSelectedCount++;
                    reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("UNSEALED");
                } else if (!hasNonTaskAtom(rec.atoms)) {
                    if (toRun.add(rec.testId)) floorSelectedCount++;
                    reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("EMPTY_WITNESS");
                }
            }
        }

        if (curTaskEnv != null && goldenAtoms.containsKey(CLASS_INPUT_VERSION)) {
            selectUntracedInputs(goldenAtoms, currentAtoms, changedLookup, curTaskEnv, stats, repo, taskAnalysis,
                    golden, indexedGolden, manifestRows, manifestCtx, toRun, reasons);
        }

        // Soundness: no witness names a class that the recorder leaves alone, so any test may depend on it.
        String neverRecorded = changedLookup.stream()
                .filter(dev.axiom.agent.AxiomClassTransformer::isNeverRecorded).min(String::compareTo).orElse(null);
        if (neverRecorded != null) {
            System.err.println("[axiom] WARNING: " + (neverRecorded.startsWith(AxiomCanonicalHasher.SCANNED_PREFIX)
                    ? neverRecorded.substring(AxiomCanonicalHasher.SCANNED_PREFIX.length())
                            + " became or no longer is an extension or a configuration that Kotest applies to every spec"
                    : neverRecorded + " changed. Axiomatic does not record classes of this package"
                            + " (test frameworks, logging, Kotlin and the JDK), so it cannot tell which tests use it")
                    + ": every test is selected.");
            for (String tid : indexedGolden != null ? List.of(indexedGolden.testIds) : golden.tests.keySet()) {
                if (toRun.add(tid)) witnessSelectedCount++;
                reasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("NEVER_RECORDED:" + neverRecorded);
            }
        }

        // Soundness: newly added, renamed, or discovery-modified unwitnessed @Test methods
        // (e.g. @Tag("slow") or @Disabled removed from a method or its enclosing class) MUST run.
        Set<String> goldenTestIdSet = null;
        if (indexedGolden != null) {
            goldenTestIdSet = new HashSet<>(indexedGolden.testIds.length * 2 + 1);
            Collections.addAll(goldenTestIdSet, indexedGolden.testIds);
        }
        int newTestSelectedCount = 0;
        for (String curKey : dev.axiom.hash.AscendingMaps.keysWithPrefix(currentAtoms, "TDECL:")) {
            if (!curKey.startsWith("TDECL:")) continue;
            String testId = curKey.substring("TDECL:".length());
            boolean knownTest = indexedGolden != null
                    ? goldenTestIdSet.contains(testId)
                    : golden.tests.containsKey(testId);
            if (knownTest) continue;
            String curHash = currentAtoms.get(curKey);
            String goldHash = goldenAtoms.get(curKey);
            if (goldHash == null) {
                if (toRun.add(testId)) newTestSelectedCount++;
                reasons.computeIfAbsent(testId, k -> new ArrayList<>()).add("NEW_TEST");
            } else if (!goldHash.equals(curHash) || isClassOrOuterHierarchyChanged(testId, changedLookup)) {
                if (toRun.add(testId)) newTestSelectedCount++;
                reasons.computeIfAbsent(testId, k -> new ArrayList<>()).add("MODIFIED_UNWITNESSED_TEST");
            }
        }

        // Soundness: tests newly runnable in a task at HEAD (previously excluded, newly added
        // inherited test, discovery annotation changed on an unwitnessed test, or a new/second
        // task now runs an existing test) have no baseline witness for that task and MUST run.
        int newTaskMemberSelectedCount = 0;
        if (!tmemAtoms.isEmpty()) {
            Set<String> newTaskMemberTests = new TreeSet<>();
            Map<String, List<String>> newTaskMemberReasons = new TreeMap<>();
            evaluateNewTaskMembers(
                    goldenAtoms, golden, indexedGolden, currentAtoms, tmemAtoms,
                    taskAnalysis.narrowedTasks(), newTaskMemberTests, newTaskMemberReasons);
            for (String tid : newTaskMemberTests) {
                if (toRun.add(tid)) newTaskMemberSelectedCount++;
                reasons.computeIfAbsent(tid, k -> new ArrayList<>())
                        .addAll(newTaskMemberReasons.getOrDefault(tid, List.of("NEW_TASK_MEMBER")));
            }
        }

        Set<String> toSkip = new TreeSet<>();
        if (indexedGolden != null) {
            for (String tid : indexedGolden.testIds) {
                if (!toRun.contains(tid)) toSkip.add(tid);
            }
        } else {
            for (String tid : golden.tests.keySet()) {
                if (!toRun.contains(tid)) toSkip.add(tid);
            }
        }
        // Selected tests whose class no longer exists at HEAD (deleted or renamed): nothing can run them
        Set<String> classesGone = new TreeSet<>();
        for (String tid : toRun) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
            if (spec != null && !currentAtoms.containsKey("H:" + spec.className().replace('.', '/'))) {
                classesGone.add(spec.className());
            }
        }
        Map<String, SelectionCosts.History> history = durations || reasonsReport
                ? SelectionCosts.history(toRun, golden, indexedGolden, reasonsReport)
                : Map.of();
        if (profile != null) {
            profile.impactedSelectionMs = SelectionProfile.nanosToMs(System.nanoTime() - tImpact0);
            profile.witnessSelected = witnessSelectedCount;
            profile.floorSelected = floorSelectedCount;
            profile.newTestSelected = newTestSelectedCount;
            profile.newTaskMemberSelected = newTaskMemberSelectedCount;
            profile.totalSelected = toRun.size();
            profile.totalSkipped = toSkip.size();
            profile.computeSelectionWallMs = SelectionProfile.nanosToMs(System.nanoTime() - computeT0);
            profile.sampleHeap();
        }
        var result = new SelectionResult(
                changedAtoms, toRun, toSkip, reasons, totalGoldenTests, classesGone, taskAnalysis.taskChanges(),
                inheritedClasses(tmemAtoms));
        return new Selection(result, testIndexes, history);
    }

    /** The nested classes that a test class inherits, from the {@code HEIR:} atoms. */
    private static Set<String> inheritedClasses(Map<String, String> tmemAtoms) {
        Set<String> out = new HashSet<>();
        for (String key : dev.axiom.hash.AscendingMaps.keysWithPrefix(tmemAtoms, TaskEnvironments.HEIR_PREFIX)) {
            if (!key.startsWith(TaskEnvironments.HEIR_PREFIX)) continue;
            String test = TaskEnvironments.heirOf(key)[1];
            out.add(test.substring(0, test.indexOf('#')));
        }
        return out;
    }

    private static final String CLASS_INPUT_VERSION = "INPUT_FORMAT:class-bytes";
    private static final String CLASS_INPUT = "CLASS_BYTES:";

    private static void addClassInputs(Map<String, String> atoms, AxiomCanonicalHasher.HashStats stats) {
        atoms.put(CLASS_INPUT_VERSION, "1");
        stats.looseClassByteHashes().forEach((name, hashes) -> atoms.put(CLASS_INPUT + name,
                hashes.size() == 1 ? hashes.iterator().next() : String.join(",", new TreeSet<>(hashes))));
    }

    // A byte edit with no corresponding witness must not disappear in canonicalization.
    // Names added or removed from a classpath already change its task inventory.
    private static void selectUntracedInputs(
            Map<String, String> baseline, Map<String, String> current, Set<String> changed,
            TaskEnvironments.Computed tasks, AxiomCanonicalHasher.HashStats stats, Path repo,
            TaskEnvironmentAnalysis.AnalysisResult analysis, GoldenStore golden, AxiomBinaryStore.IndexedStore indexed,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows, TaskEnvironments.ManifestContext manifestCtx,
            Set<String> toRun, Map<String, List<String>> reasons) {
        Set<String> edited = new TreeSet<>();
        for (String key : changed) {
            if (key.startsWith(CLASS_INPUT) && baseline.containsKey(key) && current.containsKey(key)) {
                edited.add(key.substring(CLASS_INPUT.length()));
            }
        }
        if (edited.isEmpty()) return;
        Map<String, Set<String>> readers = new HashMap<>();
        // A method edit in a class with recorded readers still uses method-level selection.
        // Reader evidence must belong to the same task, including for duplicate class names.
        if (indexed != null) {
            for (String cls : edited) {
                int header = indexed.findAtomId("H:" + cls);
                if (header < 0) continue;
                for (int t : indexed.invertedIndex[header]) {
                    readers.computeIfAbsent(cls, k -> new HashSet<>()).add(indexed.testIds[t]);
                }
            }
        } else {
            for (WitnessRecord record : golden.tests.values()) {
                for (String atom : record.atoms) {
                    if (atom.startsWith("H:") && edited.contains(atom.substring(2))) {
                        readers.computeIfAbsent(atom.substring(2), k -> new HashSet<>()).add(record.testId);
                    }
                }
            }
        }
        // Narrowing one generated class must not exempt an unrelated edit in the same task.
        Map<String, Set<String>> affected = TaskEnvironmentAnalysis.tasksContaining(
                baseline, tasks, edited, stats.looseClassPaths(), repo, changed);
        Map<String, Set<String>> membersOf = new HashMap<>();
        Map<String, Set<String>> untraced = new TreeMap<>();
        affected.forEach((task, classes) -> {
            Set<String> members = new HashSet<>();
            if (indexed != null) {
                int id = indexed.findAtomId(task);
                if (id >= 0) for (int t : indexed.invertedIndex[id]) members.add(indexed.testIds[t]);
            } else {
                for (WitnessRecord record : golden.tests.values()) {
                    if (record.atoms.contains(task)) members.add(record.testId);
                }
            }
            for (String cls : classes) {
                if (!Collections.disjoint(members, readers.getOrDefault(cls, Set.of()))) continue;
                // Only the owner of a verified enclosed Kotlin class has already been
                // checked as part of the generated-class inventory change.
                if (analysis.narrowedTasks().contains(task) && analysis.taskChanges().get(task).changes().stream()
                        .flatMap(entry -> java.util.stream.Stream.concat(
                                entry.addedClasses().stream(), entry.removedClasses().stream()))
                        .anyMatch(name -> name.startsWith(cls + "$"))) continue;
                untraced.computeIfAbsent(task, k -> new TreeSet<>()).add(cls);
            }
            membersOf.put(task, members);
        });
        if (untraced.isEmpty()) return;
        TaskEnvironmentAnalysis.removeNeverLoaded(untraced, baseline, tasks, manifestRows, manifestCtx);
        untraced.forEach((task, classes) -> {
            if (classes.isEmpty()) return;
            String cls = classes.iterator().next();
            for (String test : membersOf.get(task)) {
                toRun.add(test);
                reasons.computeIfAbsent(test, k -> new ArrayList<>()).add("UNTRACED_CLASS:" + cls);
            }
        });
    }

    private static int countTaskMetadataAtoms(Map<String, String> atoms) {
        if (atoms == null || atoms.isEmpty()) return 0;
        if (atoms instanceof java.util.SortedMap && ((java.util.SortedMap<String, String>) atoms).comparator() == null) {
            return dev.axiom.hash.AscendingMaps.keysWithPrefix(atoms, TaskEnvironments.TENV_TASK_PREFIX).size()
                    + dev.axiom.hash.AscendingMaps.keysWithPrefix(atoms, TaskEnvironments.TENV_ENTRY_PREFIX).size();
        }
        int count = 0;
        for (String k : atoms.keySet()) {
            if (TaskEnvironments.isTaskMetadataAtom(k)) count++;
        }
        return count;
    }

    /**
     * New TestNG classes and Spock and Kotest specs are only known from the test tasks in a manifest, on both
     * sides. Without one they would be skipped, and nothing else tells.
     */
    private static void checkClassSelection(GoldenStore golden, AxiomBinaryStore.IndexedStore indexedGolden,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows) throws IOException {
        java.util.stream.Stream<String> ids = indexedGolden != null
                ? java.util.Arrays.stream(indexedGolden.testIds) : golden.tests.keySet().stream();
        boolean recorded = ids.anyMatch(id -> id.indexOf('#') < 0 && !id.startsWith("["));
        boolean current = manifestRows != null
                && manifestRows.values().stream().anyMatch(row -> !row.launch().enginesByClass().isEmpty());
        if (!recorded && !current) return;
        if (manifestRows == null || manifestRows.isEmpty()) {
            throw new IOException("The baseline has TestNG classes, Spock specs or Kotest specs, and new ones cannot be found"
                    + " without the test tasks of the build. Pass --manifest.");
        }
        Map<String, String> atoms = indexedGolden != null ? indexedGolden.hashedAtomMap() : golden.atoms;
        if (!TaskEnvironments.hasTaskAtoms(atoms)) {
            throw new IOException("The manifest has tasks with TestNG, Spock or Kotest tests, but the baseline was made without"
                    + " a manifest and cannot tell which of their classes are new. Capture again and run"
                    + " 'axiomatic snapshot --manifest'.");
        }
    }

    private static boolean isClassOrOuterHierarchyChanged(String testId, Set<String> changedLookup) {
        if (changedLookup.isEmpty()) return false;
        int hash = testId.indexOf('#');
        if (hash == 0) return false;
        String cls = hash < 0 ? testId : testId.substring(0, hash);
        while (true) {
            if (changedLookup.contains("H:" + cls.replace('.', '/'))) return true;
            int dollar = cls.lastIndexOf('$');
            if (dollar <= 0) return false;
            cls = cls.substring(0, dollar);
        }
    }

    private static boolean hasNonTaskAtom(List<String> atoms) {
        if (atoms == null || atoms.isEmpty()) return false;
        for (String a : atoms) {
            if (!TaskEnvironments.isTaskEnvironmentAtom(a)) return true;
        }
        return false;
    }

    /**
     * Computes per-method {@code TMEM:<taskId>|<testId> -> <discoveryHash>} atoms for every
     * runnable test method (direct, inherited from abstract bases/interfaces, nested, or witnessed)
     * across {@code manifestRows}. Used identically by both {@code snapshot} and {@code select}.
     *
     * <p>The id of a test in a {@code @Nested} class does not name the class that runs it. So each class that
     * inherits such a test has a {@code HEIR:} atom for it as well.
     */
    private static Map<String, String> computeTaskMemberships(
            Map<String, String> atoms,
            java.util.Collection<String> witnessedTestIds,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.Computed taskEnv,
            Map<String, List<AxiomRunner.ClassLocation>> allClassIndex,
            Map<String, List<AxiomRunner.ClassLocation>> precomputedMembershipIndex,
            TaskEnvironments.ManifestContext manifestCtx,
            SelectionProfile profile) {
        Map<String, List<AxiomRunner.ClassLocation>> membershipIndex = precomputedMembershipIndex != null
                ? precomputedMembershipIndex
                : AxiomRunner.indexTestClassRowsForMembership(manifestRows);
        if (membershipIndex.isEmpty()) return Map.of();

        Map<String, Set<String>> testsByClass = new HashMap<>();
        for (String curKey : dev.axiom.hash.AscendingMaps.keysWithPrefix(atoms, "TDECL:")) {
            if (!curKey.startsWith("TDECL:")) continue;
            String tid = curKey.substring("TDECL:".length());
            int hash = tid.indexOf('#');
            if (hash > 0) {
                testsByClass.computeIfAbsent(tid.substring(0, hash), k -> new TreeSet<>()).add(tid);
            }
        }
        for (String tid : witnessedTestIds) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
            if (spec != null) {
                testsByClass.computeIfAbsent(spec.className(), k -> new TreeSet<>()).add(tid);
            }
        }

        record MembershipWork(String className, AxiomRunner.ClassLocation loc, String taskAtomKey, AxiomRunner.ModuleClasspath row) {}
        List<MembershipWork> workItems = new ArrayList<>(membershipIndex.size());
        for (Map.Entry<String, List<AxiomRunner.ClassLocation>> e : membershipIndex.entrySet()) {
            String className = e.getKey();
            for (AxiomRunner.ClassLocation loc : e.getValue()) {
                String taskAtomKey = taskEnv.rowKeyToAtom().get(loc.moduleId());
                if (taskAtomKey == null) continue;
                workItems.add(new MembershipWork(className, loc, taskAtomKey, manifestRows.get(loc.moduleId())));
            }
        }
        if (profile != null) {
            profile.membershipClasses = workItems.size();
            profile.membershipTests = witnessedTestIds.size();
        }
        if (workItems.isEmpty()) return Map.of();

        HierarchyCache hierarchy = new HierarchyCache(allClassIndex, manifestCtx, profile);
        List<List<Map.Entry<String, String>>> perItem = workItems.parallelStream()
                .map(work -> {
                    String className = work.className();
                    Set<String> directTests = testsByClass.getOrDefault(className, Set.of());
                    HierarchyCache.ClassMembershipInfo info =
                            hierarchy.inspectClass(className, work.loc().classFile(), work.row());
                    Set<String> effectiveTests = new TreeSet<>(directTests);
                    effectiveTests.addAll(info.directMethodDigests().keySet());
                    effectiveTests.addAll(info.inheritedMethodDigests().keySet());
                    // One id for a TestNG class, a Spock spec or a Kotest spec
                    if (info.selectedByClass()) effectiveTests.add(className);
                    List<Map.Entry<String, String>> heirs = hierarchy.inheritedNested(
                            className, work.loc().classFile(), work.taskAtomKey(), work.row());
                    if (effectiveTests.isEmpty()) return heirs;

                    // Enclosing outer class H: and composed meta-annotation chain (covers @Tag/@Disabled/
                    // composed meta-annotations/@EnabledIfEnvironmentVariable on enclosing classes of @Nested tests)
                    StringBuilder classContext = new StringBuilder();
                    String hSelf = atoms.get("H:" + className.replace('.', '/'));
                    classContext.append("HS:").append(hSelf == null ? "" : hSelf)
                            .append("|SM:").append(info.selfMetaDigest())
                            .append("|SC:").append(info.superChainDigest());
                    boolean classOrOuterEnvCond = info.classEnvConditional();
                    String cur = className;
                    while (true) {
                        int dollar = cur.lastIndexOf('$');
                        if (dollar <= 0) break;
                        cur = cur.substring(0, dollar);
                        String outerInternal = cur.replace('.', '/');
                        String hOuter = atoms.get("H:" + outerInternal);
                        HierarchyCache.ChainSummary outerChain = hierarchy.resolveClassChainSummary(outerInternal, work.row());
                        classContext.append("|HO:").append(cur).append('=').append(hOuter == null ? "" : hOuter)
                                .append(':').append(outerChain.chainDigest());
                        if (outerChain.envConditional()) classOrOuterEnvCond = true;
                    }
                    String classCtxStr = classContext.toString();

                    List<Map.Entry<String, String>> rowsOut = new ArrayList<>(effectiveTests.size() + heirs.size());
                    rowsOut.addAll(heirs);
                    for (String tid : effectiveTests) {
                        String tdecl = atoms.get("TDECL:" + tid);
                        String dirMeta = info.directMethodDigests().get(tid);
                        String inh = info.inheritedMethodDigests().get(tid);
                        String payload = "TD:" + (tdecl == null ? "" : tdecl)
                                + "|DM:" + (dirMeta == null ? "" : dirMeta)
                                + "|INH:" + (inh == null ? "" : inh)
                                + "|" + classCtxStr;
                        String discoveryHash = AxiomCanonicalHasher.sha256Hex16(payload.getBytes(StandardCharsets.UTF_8));
                        // Whether anything in it runs is not visible in the class file: without a witness it
                        // is selected, unless the build or the class says that it does not run
                        boolean isEnvCond = classOrOuterEnvCond || info.envConditionalTests().contains(tid)
                                || tid.equals(className) && info.mayRunAsClass();
                        rowsOut.add(Map.entry(
                                TaskEnvironments.membershipAtomKey(work.taskAtomKey(), tid),
                                isEnvCond ? ("COND:" + discoveryHash) : discoveryHash));
                    }
                    return rowsOut;
                })
                .toList();

        Map<String, String> out = new TreeMap<>();
        for (List<Map.Entry<String, String>> entries : perItem) {
            for (Map.Entry<String, String> entry : entries) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        checkSoleHeirs(perItem, out);
        return out;
    }

    /** Takes {@link TaskEnvironments#SOLE_HEIR} from the classes that inherit a test together with another one. */
    private static void checkSoleHeirs(List<List<Map.Entry<String, String>>> perItem, Map<String, String> out) {
        Set<String> once = new HashSet<>();
        Set<String> shared = new HashSet<>();
        for (boolean count : new boolean[] {true, false}) {
            for (List<Map.Entry<String, String>> entries : perItem) {
                for (Map.Entry<String, String> entry : entries) {
                    String key = entry.getKey();
                    if (!key.startsWith(TaskEnvironments.HEIR_PREFIX)) continue;
                    String test = key.substring(0, key.indexOf('|') + 1) + TaskEnvironments.heirOf(key)[1];
                    if (count) {
                        if (!once.add(test)) shared.add(test);
                    } else if (entry.getValue().startsWith(TaskEnvironments.SOLE_HEIR) && shared.contains(test)) {
                        out.put(key, "COND:" + entry.getValue().substring(TaskEnvironments.SOLE_HEIR.length()));
                    }
                }
            }
            if (shared.isEmpty()) return;
        }
    }

    /**
     * Evaluates per-method {@code TMEM:<taskId>|<testId>} atoms at HEAD against baseline:
     * <ul>
     *   <li>Any new {@code TMEM:} entry (new task, relaxed include/exclude, newly added inherited
     *       {@code @Test}, composed meta-annotated test, or newly added {@code @Nested} test)
     *       unconditionally schedules {@code testId}.</li>
     *   <li>When a {@code TMEM:} discovery hash changes (e.g. {@code @Tag}/{@code @Disabled} or a
     *       composed meta-annotation edited on method, class, outer class, or abstract base), OR its
     *       {@code TASK:} hash changes (e.g. Gradle {@code TestFilter}, tags, engines, or task env
     *       overrides changed), OR the test carries an environment-dependent discovery condition
     *       ({@code COND:}), any test lacking a baseline witness in that task is scheduled as
     *       {@code NEW_TASK_MEMBER:<taskAtom>}.</li>
     *   <li>When only {@code TASK:} changed AND that task was strictly narrowed (launch/filter/tag
     *       settings unchanged, only verified Kotlin generated classes in a shared JAR changed),
     *       a bare method {@code Class#method} already witnessed in that task via parameterized
     *       invocations ({@code Class#method[...]} or {@code Class#method(...)}) is not spuriously
     *       selected as an unwitnessed member.</li>
     * </ul>
     */
    private static void evaluateNewTaskMembers(
            Map<String, String> goldenAtoms,
            GoldenStore golden,
            AxiomBinaryStore.IndexedStore indexedGolden,
            Map<String, String> currentAtoms,
            Map<String, String> tmemAtoms,
            Set<String> narrowedTasks,
            Set<String> outTests,
            Map<String, List<String>> outReasons) {
        Map<String, Set<String>> witnessedTasksByTest = new HashMap<>();
        Map<String, Set<String>> witnessedTasksByBaseMethod = new HashMap<>();
        if (indexedGolden != null) {
            int[] taskRange = indexedGolden.prefixRange(TaskEnvironments.TASK_PREFIX);
            for (int a = taskRange[0]; a < taskRange[1]; a++) {
                String taskAtom = indexedGolden.atomKeys[a];
                for (int tIdx : indexedGolden.invertedIndex[a]) {
                    String testId = indexedGolden.testIds[tIdx];
                    witnessedTasksByTest.computeIfAbsent(testId, k -> new HashSet<>(2)).add(taskAtom);
                    String baseId = baseMethodTestId(testId);
                    if (baseId != null) {
                        witnessedTasksByBaseMethod.computeIfAbsent(baseId, k -> new HashSet<>(2)).add(taskAtom);
                    }
                }
            }
        } else {
            for (WitnessRecord rec : golden.tests.values()) {
                Set<String> tAtoms = null;
                for (String a : rec.atoms) {
                    if (TaskEnvironments.isTaskAtom(a)) {
                        if (tAtoms == null) tAtoms = new HashSet<>(2);
                        tAtoms.add(a);
                    }
                }
                if (tAtoms != null) {
                    witnessedTasksByTest.put(rec.testId, tAtoms);
                    String baseId = baseMethodTestId(rec.testId);
                    if (baseId != null) {
                        witnessedTasksByBaseMethod.computeIfAbsent(baseId, k -> new HashSet<>(2)).addAll(tAtoms);
                    }
                }
            }
        }

        // A class that no longer inherits a nested test: the classes that still do must run it again
        Set<String> notInherited = new TreeSet<>();
        for (String key : dev.axiom.hash.AscendingMaps.keysWithPrefix(goldenAtoms, TaskEnvironments.HEIR_PREFIX)) {
            if (key.startsWith(TaskEnvironments.HEIR_PREFIX) && !tmemAtoms.containsKey(key)) {
                notInherited.add(TaskEnvironments.heirOf(key)[1]);
            }
        }

        for (Map.Entry<String, String> e : tmemAtoms.entrySet()) {
            String memKey = e.getKey();
            String curHash = e.getValue();
            boolean heir = memKey.startsWith(TaskEnvironments.HEIR_PREFIX);
            String rest = memKey.substring((heir ? TaskEnvironments.HEIR_PREFIX : TaskEnvironments.TMEM_PREFIX).length());
            int sep = rest.indexOf('|');
            if (sep <= 0 || sep >= rest.length() - 1) continue;
            String taskAtomKey = TaskEnvironments.TASK_PREFIX + rest.substring(0, sep);
            String tid = heir ? TaskEnvironments.heirOf(memKey)[1] : rest.substring(sep + 1);

            String goldHash = goldenAtoms.get(memKey);
            boolean isNewMember = goldHash == null;
            boolean tmemChanged = !curHash.equals(goldHash);
            boolean soleHeir = heir && curHash.startsWith(TaskEnvironments.SOLE_HEIR);
            boolean envConditional = soleHeir || curHash.startsWith("COND:");
            String goldenTaskHash = goldenAtoms.get(taskAtomKey);
            String currentTaskHash = currentAtoms.get(taskAtomKey);
            boolean taskChanged = goldenTaskHash == null || !goldenTaskHash.equals(currentTaskHash);

            // A recorded run of an inherited nested test can be that of another class that inherits it. With the
            // same heirs as in the baseline, that of a sole heir cannot
            boolean otherHeirs = notInherited.contains(tid)
                    && (witnessedTasksByTest.getOrDefault(tid, Set.of()).contains(taskAtomKey)
                            || witnessedTasksByBaseMethod.getOrDefault(tid, Set.of()).contains(taskAtomKey));
            if (isNewMember || heir && (tmemChanged || envConditional && !soleHeir) || otherHeirs) {
                outTests.add(tid);
                outReasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("NEW_TASK_MEMBER:" + taskAtomKey);
            } else if (tmemChanged || taskChanged || envConditional) {
                Set<String> wTasks = witnessedTasksByTest.get(tid);
                boolean witnessedExact = wTasks != null && wTasks.contains(taskAtomKey);
                if (!witnessedExact) {
                    boolean coveredByParameterizedWitness = !tmemChanged && !envConditional
                            && narrowedTasks != null && narrowedTasks.contains(taskAtomKey)
                            && witnessedTasksByBaseMethod.getOrDefault(tid, Set.of()).contains(taskAtomKey);
                    if (!coveredByParameterizedWitness) {
                        outTests.add(tid);
                        outReasons.computeIfAbsent(tid, k -> new ArrayList<>()).add("NEW_TASK_MEMBER:" + taskAtomKey);
                    }
                }
            }
        }
    }

    /**
     * For a parameterized or unique-id test witness ({@code Class#method[0]},
     * {@code Class#method(a, b) [0]}, or {@code [engine:...]}), returns its bare {@code Class#method}
     * declaration key; returns {@code null} when {@code testId} is already a bare method id.
     */
    private static String baseMethodTestId(String testId) {
        if (testId == null || testId.isEmpty()) return null;
        if (testId.startsWith("[engine:")) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(testId, 1_000L);
            if (spec != null && spec.className() != null && spec.methodName() != null && !spec.methodName().isEmpty()) {
                return spec.className() + "#" + spec.methodName();
            }
            return null;
        }
        int hash = testId.indexOf('#');
        if (hash <= 0 || hash >= testId.length() - 1) return null;
        String method = testId.substring(hash + 1);
        for (int i = 1; i < method.length(); i++) {
            char c = method.charAt(i);
            if (c == '[' || c == '(') {
                return testId.substring(0, hash + 1) + method.substring(0, i);
            }
        }
        return null;
    }

    /**
     * Caches bytecode metadata, composed JUnit meta-annotations ({@code @Testable}, transitive
     * {@code @Test}, custom {@code @Tag} annotations), environment-conditional discovery annotations
     * ({@code @EnabledIfEnvironmentVariable}, {@code @EnabledIf}, etc.), and JAR entry inventories.
     */
    private static final class HierarchyCache {
        /** @param feature the name of a Spock feature, or null */
        private record RawMethod(int access, String name, String desc, List<String> annDescs, List<String> annPayloads,
                String feature) {}

        private record RawClassMeta(
                int access,
                String superName,
                List<String> interfaces,
                List<String> classAnnDescs,
                List<String> classAnnPayloads,
                List<RawMethod> methods,
                NestedClasses.Type type) {
            static final RawClassMeta EMPTY = new RawClassMeta(0, null, List.of(), List.of(), List.of(), List.of(),
                    new NestedClasses.Type(0, null, List.of(), true));
        }

        private record AnnotationSummary(boolean isTestMeta, boolean isEnvConditional, String transitiveDigest) {}

        /** @param byRunner see {@link #testsByRunner} */
        record ParentSummary(
                List<String> parents,
                Map<String, String> testMethods,
                Set<String> envConditionalMethods,
                String headerDigest,
                boolean envConditional,
                Set<String> enginesByClass,
                Map<String, String> byRunner,
                boolean hasRunner,
                boolean customRunner,
                NestedClasses.Type type) {
            static final ParentSummary EMPTY =
                    new ParentSummary(List.of(), Map.of(), Set.of(), "", false, Set.of(), Map.of(), false, false, null);
        }

        record ClassMembershipInfo(
                Map<String, String> directMethodDigests,
                Map<String, String> inheritedMethodDigests,
                Set<String> envConditionalTests,
                String selfMetaDigest,
                String superChainDigest,
                boolean classEnvConditional,
                boolean selectedByClass,
                boolean mayRunAsClass) {
            static final ClassMembershipInfo EMPTY =
                    new ClassMembershipInfo(Map.of(), Map.of(), Set.of(), "", "", false, false, false);
        }

        record ChainSummary(String chainDigest, boolean envConditional) {
            static final ChainSummary EMPTY = new ChainSummary("", false);
        }

        private static final Set<String> ENV_CONDITIONAL_ANNOTATIONS = Set.of(
                "Lorg/junit/jupiter/api/condition/EnabledIfEnvironmentVariable;",
                "Lorg/junit/jupiter/api/condition/DisabledIfEnvironmentVariable;",
                "Lorg/junit/jupiter/api/condition/EnabledIfEnvironmentVariables;",
                "Lorg/junit/jupiter/api/condition/DisabledIfEnvironmentVariables;",
                "Lorg/junit/jupiter/api/condition/EnabledIf;",
                "Lorg/junit/jupiter/api/condition/DisabledIf;");

        private static final Set<String> OFF = Set.of(
                "Lspock/lang/Ignore;", "Lio/kotest/core/annotation/Ignored;", "Lio/kotest/core/annotation/Disabled;");

        /** What makes a class one of an engine that is selected by class: spock, kotest, testng. */
        private static Set<String> enginesByClass(String internalName, RawClassMeta raw) {
            Set<String> out = new TreeSet<>();
            if (internalName.startsWith("io/kotest/core/spec/")) out.add("kotest");
            boolean testNg = raw.classAnnDescs.stream().anyMatch(d -> d.startsWith("Lorg/testng/annotations/"));
            for (RawMethod m : raw.methods) {
                for (String d : m.annDescs) {
                    testNg |= d.startsWith("Lorg/testng/annotations/");
                    if ("Lorg/spockframework/runtime/model/FeatureMetadata;".equals(d)) out.add("spock");
                }
            }
            if (testNg) out.add("testng");
            return out;
        }

        private static final String SPOCK = "S:";

        /**
         * Methods without {@code @Test} that a JUnit 4 runner may run, with a hash each: the {@code testX} of a
         * JUnit 3 {@code TestCase}, static ones too and whatever annotations they carry ({@code @Deprecated},
         * Android's {@code @SmallTest}), and the features of a Spock 1 specification ({@link #SPOCK}).
         */
        private static Map<String, String> testsByRunner(RawClassMeta raw) {
            Map<String, String> out = null;
            for (RawMethod m : raw.methods) {
                boolean junit3 = m.feature == null && m.name.startsWith("test") && "()V".equals(m.desc)
                        && (m.access & org.objectweb.asm.Opcodes.ACC_PUBLIC) != 0;
                if (!junit3 && m.feature == null) continue;
                String hash = AxiomCanonicalHasher.sha256Hex16((m.access + "|" + String.join(";", m.annPayloads))
                        .getBytes(StandardCharsets.UTF_8));
                if (out == null) out = new TreeMap<>();
                out.put(junit3 ? m.name : m.feature, junit3 ? hash : SPOCK + hash);
            }
            return out == null ? Map.of() : out;
        }

        // JUnit4 and its default runner use @Test. Other runners can invent tests without
        // a corresponding method, including a suite that only lists other classes.
        private static boolean customRunner(RawClassMeta raw) {
            for (String annotation : raw.classAnnPayloads) {
                if (annotation.startsWith("CANN:Lorg/junit/runner/RunWith;")) {
                    return !annotation.endsWith("V(value=Lorg/junit/runners/JUnit4;)")
                            && !annotation.endsWith("V(value=Lorg/junit/runners/BlockJUnit4ClassRunner;)");
                }
            }
            return false;
        }

        private static boolean hasRunner(RawClassMeta raw) {
            return raw.classAnnDescs.contains("Lorg/junit/runner/RunWith;");
        }

        /** Whether the task's own filter excludes the class: {@code filter { excludeTestsMatching("*SlowSpec") }}. */
        private static boolean isFilteredOut(String className, AxiomRunner.Launch launch) {
            String simple = className.substring(className.lastIndexOf('.') + 1);
            for (String pattern : launch.filterExcludes()) {
                if (pattern.isEmpty()) continue;
                String regex = java.util.regex.Pattern.quote(pattern).replace("*", "\\E.*\\Q");
                // Gradle compares a pattern that starts with a capital with the simple name
                if (className.matches(regex) || Character.isUpperCase(pattern.charAt(0)) && simple.matches(regex)) return true;
            }
            return false;
        }

        private record PreparedRowClasspath(Path[] paths, boolean[] isDir, boolean[] isJar) {}

        private final Map<String, List<AxiomRunner.ClassLocation>> allIndex;
        private final TaskEnvironments.ManifestContext manifestCtx;
        private final SelectionProfile profile;
        private final Map<Path, Set<String>> jarClassEntries = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, RawClassMeta> rawByPath = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, ParentSummary> byRowAndInternal = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, AnnotationSummary> annByRowAndDesc = new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, PreparedRowClasspath> preparedRows = new java.util.concurrent.ConcurrentHashMap<>();

        HierarchyCache(
                Map<String, List<AxiomRunner.ClassLocation>> allIndex,
                TaskEnvironments.ManifestContext manifestCtx,
                SelectionProfile profile) {
            this.allIndex = allIndex;
            this.manifestCtx = manifestCtx;
            this.profile = profile;
        }

        private PreparedRowClasspath prepareRow(AxiomRunner.ModuleClasspath row) {
            return preparedRows.computeIfAbsent(row.key(), k -> {
                List<String> rawEntries = row.rawEntries();
                int n = rawEntries.size();
                Path[] paths = new Path[n];
                boolean[] isDir = new boolean[n];
                boolean[] isJar = new boolean[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawEntries.get(i);
                    TaskEnvironments.ManifestContext.EntryInfo info = manifestCtx != null ? manifestCtx.entryInfo(raw) : null;
                    if (info != null) {
                        paths[i] = info.path();
                        isDir[i] = info.isDirectory();
                        isJar[i] = !info.isDirectory() && raw.endsWith(".jar") && info.isRegularFile();
                    } else {
                        Path p = Path.of(raw);
                        paths[i] = p;
                        boolean d = Files.isDirectory(p);
                        isDir[i] = d;
                        isJar[i] = !d && raw.endsWith(".jar") && Files.isRegularFile(p);
                    }
                }
                return new PreparedRowClasspath(paths, isDir, isJar);
            });
        }

        ClassMembershipInfo inspectClass(String className, Path classFile, AxiomRunner.ModuleClasspath row) {
            if (classFile == null || !Files.isRegularFile(classFile)) return ClassMembershipInfo.EMPTY;
            RawClassMeta self = parseClassFileCached(classFile, className.replace('.', '/'));
            if (self == RawClassMeta.EMPTY
                    || (self.access & (org.objectweb.asm.Opcodes.ACC_ABSTRACT | org.objectweb.asm.Opcodes.ACC_INTERFACE)) != 0) {
                return ClassMembershipInfo.EMPTY;
            }

            // 1. Inspect direct class annotations & direct methods (including BOTH direct annotation
            // payloads such as @Tag("slow") on @IntegrationTest methods AND composed meta-annotations)
            boolean classEnvCond = false;
            List<String> selfMetaParts = new ArrayList<>(self.classAnnPayloads);
            for (String aDesc : self.classAnnDescs) {
                AnnotationSummary as = resolveAnnotation(aDesc, row);
                if (as.isEnvConditional) classEnvCond = true;
                if (!as.transitiveDigest.isEmpty()) selfMetaParts.add("META:" + aDesc + "=" + as.transitiveDigest);
            }
            Collections.sort(selfMetaParts);
            String selfMetaDigest = selfMetaParts.isEmpty()
                    ? ""
                    : AxiomCanonicalHasher.sha256Hex16(String.join(";", selfMetaParts).getBytes(StandardCharsets.UTF_8));

            Map<String, String> directMethodDigests = null;
            Set<String> envCondTests = null;
            for (RawMethod m : self.methods) {
                boolean isTest = false;
                boolean mEnvCond = false;
                List<String> mAnns = new ArrayList<>(m.annPayloads);
                for (String aDesc : m.annDescs) {
                    AnnotationSummary as = resolveAnnotation(aDesc, row);
                    if (as.isTestMeta) isTest = true;
                    if (as.isEnvConditional) mEnvCond = true;
                    if (!as.transitiveDigest.isEmpty()) {
                        mAnns.add("META:" + aDesc + "=" + as.transitiveDigest);
                    }
                }
                if (isTest) {
                    String tid = className + "#" + m.name;
                    Collections.sort(mAnns);
                    String sigPayload = m.access + "|" + m.name + "|" + m.desc + "|" + String.join(";", mAnns);
                    String metaHash = AxiomCanonicalHasher.sha256Hex16(
                            sigPayload.getBytes(StandardCharsets.UTF_8));
                    if (directMethodDigests == null) directMethodDigests = new TreeMap<>();
                    directMethodDigests.merge(tid, metaHash, (a, b) -> a + "," + b);
                    if (mEnvCond) {
                        if (envCondTests == null) envCondTests = new HashSet<>();
                        envCondTests.add(tid);
                    }
                }
            }

            // 2. Walk superclasses and interfaces for inherited @Test / meta-annotated methods & conditions
            boolean hasSuper = self.superName != null && !"java/lang/Object".equals(self.superName);
            Map<String, String> inherited = null;
            TreeMap<String, String> parentHeaders = null;
            Set<String> engines = new HashSet<>();
            Map<String, String> byRunner = new TreeMap<>(testsByRunner(self));
            Set<String> ownByRunner = Set.copyOf(byRunner.keySet());
            boolean hasRunner = hasRunner(self);
            boolean customRunner = customRunner(self);
            boolean isTestCase = false;
            if (hasSuper || !self.interfaces.isEmpty()) {
                Set<String> visited = new HashSet<>();
                java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                if (hasSuper && visited.add(self.superName)) queue.add(self.superName);
                for (String iface : self.interfaces) {
                    if (visited.add(iface)) queue.add(iface);
                }
                int uniqueSteps = 0;
                while (!queue.isEmpty() && ++uniqueSteps <= 512) {
                    String parentInternal = queue.poll();
                    ParentSummary summary = resolveClassSummary(parentInternal, row);
                    if (summary.envConditional) classEnvCond = true;
                    engines.addAll(summary.enginesByClass);
                    summary.byRunner.forEach(byRunner::putIfAbsent);
                    hasRunner |= summary.hasRunner;
                    customRunner |= summary.customRunner;
                    isTestCase |= "junit/framework/TestCase".equals(parentInternal);
                    if (!summary.headerDigest.isEmpty()) {
                        if (parentHeaders == null) parentHeaders = new TreeMap<>();
                        parentHeaders.put(parentInternal, summary.headerDigest);
                    }
                    if (!summary.testMethods.isEmpty()) {
                        if (inherited == null) inherited = new TreeMap<>();
                        for (Map.Entry<String, String> me : summary.testMethods.entrySet()) {
                            String tid = className + "#" + me.getKey();
                            String val = parentInternal + ":" + me.getValue();
                            inherited.merge(tid, val, (a, b) -> a + ";" + b);
                            if (summary.envConditionalMethods.contains(me.getKey())) {
                                if (envCondTests == null) envCondTests = new HashSet<>();
                                envCondTests.add(tid);
                            }
                        }
                    }
                    for (String next : summary.parents) {
                        if (visited.add(next)) queue.add(next);
                    }
                }
            }
            for (Map.Entry<String, String> e : byRunner.entrySet()) {
                // A runner of its own only runs what it calls a test: @RunWith(JUnit4.class) no testX method
                if (e.getValue().startsWith(SPOCK) ? !hasRunner : !isTestCase || hasRunner) continue;
                String tid = className + "#" + e.getKey();
                if (ownByRunner.contains(e.getKey())) {
                    if (directMethodDigests == null) directMethodDigests = new TreeMap<>();
                    directMethodDigests.putIfAbsent(tid, e.getValue());
                } else {
                    if (inherited == null) inherited = new TreeMap<>();
                    inherited.putIfAbsent(tid, e.getValue());
                }
            }
            Set<String> asked = row == null ? Set.of() : row.launch().enginesByClass();
            boolean selectedByClass = (customRunner && directMethodDigests == null && inherited == null)
                    || self.classAnnDescs.contains("Lorg/junit/platform/suite/api/Suite;");
            if (!asked.isEmpty()) {
                engines.addAll(enginesByClass(className.replace('.', '/'), self));
                selectedByClass |= !Collections.disjoint(engines, asked);
            }
            String superChainDigest = "";
            if (parentHeaders != null && !parentHeaders.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> pe : parentHeaders.entrySet()) {
                    sb.append(pe.getKey()).append('=').append(pe.getValue()).append(';');
                }
                superChainDigest = AxiomCanonicalHasher.sha256Hex16(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            return new ClassMembershipInfo(
                    directMethodDigests != null ? directMethodDigests : Map.of(),
                    inherited != null ? inherited : Map.of(),
                    envCondTests != null ? envCondTests : Set.of(),
                    selfMetaDigest,
                    superChainDigest,
                    classEnvCond,
                    selectedByClass,
                    selectedByClass && Collections.disjoint(self.classAnnDescs, OFF)
                            && !isFilteredOut(className, row.launch()));
        }

        /**
         * Walks {@code internalName} AND its entire superclass/interface hierarchy so annotations
         * (e.g. inherited {@code @Tag}, {@code @Disabled}, composed meta-annotations, or
         * {@code @EnabledIfEnvironmentVariable}) on an enclosing outer class's superclass are
         * hashed into every nested test's {@code TMEM:} discovery digest.
         */
        ChainSummary resolveClassChainSummary(String internalName, AxiomRunner.ModuleClasspath row) {
            if (internalName == null) return ChainSummary.EMPTY;
            TreeMap<String, String> headers = new TreeMap<>();
            boolean envCond = false;
            Set<String> visited = new HashSet<>();
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
            if (visited.add(internalName)) queue.add(internalName);
            int uniqueSteps = 0;
            while (!queue.isEmpty() && ++uniqueSteps <= 512) {
                String cur = queue.poll();
                ParentSummary summary = resolveClassSummary(cur, row);
                if (summary.envConditional) envCond = true;
                if (!summary.headerDigest.isEmpty()) {
                    headers.put(cur, summary.headerDigest);
                }
                for (String next : summary.parents) {
                    if (visited.add(next)) queue.add(next);
                }
            }
            if (headers.isEmpty()) return new ChainSummary("", envCond);
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
            }
            return new ChainSummary(
                    AxiomCanonicalHasher.sha256Hex16(sb.toString().getBytes(StandardCharsets.UTF_8)), envCond);
        }

        /**
         * The {@code HEIR:} atoms of a test class: one for each test of a nested class that it gets from a
         * superclass, of its own or of one of its nested classes. The hash covers what decides whether the class
         * runs the test: the supertypes and annotations of the class and of the nested classes on the way.
         */
        List<Map.Entry<String, String>> inheritedNested(
                String className, Path classFile, String taskAtomKey, AxiomRunner.ModuleClasspath row) {
            String host = className.replace('.', '/');
            Map<String, List<List<String>>> ways = null;
            for (NestedClasses.Way way : NestedClasses.ways(host, name -> {
                // Its own nested classes are next to it. They are read anyway, and most classes have no others
                if (!name.startsWith(host)) return resolveClassSummary(name, row).type;
                Path file = name.equals(host) ? classFile
                        : classFile.resolveSibling(name.substring(name.lastIndexOf('/') + 1) + ".class");
                RawClassMeta raw = parseClassFileCached(file, name);
                return raw != RawClassMeta.EMPTY ? raw.type : resolveClassSummary(name, row).type;
            })) {
                if (!way.inherited()) continue;
                if (ways == null) ways = new TreeMap<>();
                ways.computeIfAbsent(way.last(), k -> new ArrayList<>()).add(way.nested());
            }
            if (ways == null) return List.of();
            List<Map.Entry<String, String>> out = new ArrayList<>();
            ways.forEach((nested, paths) -> {
                // Otherwise its own TMEM: atoms say whether a condition of its own can now be met
                boolean elsewhere = AxiomRunner.locateAll(allIndex, nested.replace('/', '.')).isEmpty();
                Set<String> tests = new TreeSet<>();
                boolean conditional = false;
                Set<String> visited = new HashSet<>();
                java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(List.of(nested));
                while (!queue.isEmpty()) {
                    String cur = queue.poll();
                    if (!visited.add(cur)) continue;
                    ParentSummary summary = resolveClassSummary(cur, row);
                    tests.addAll(summary.testMethods.keySet());
                    conditional |= elsewhere && !summary.envConditionalMethods.isEmpty();
                    queue.addAll(summary.parents);
                }
                if (tests.isEmpty()) return;
                Set<String> parts = new TreeSet<>();
                ChainSummary self = resolveClassChainSummary(host, row);
                conditional |= self.envConditional;
                for (List<String> path : paths) {
                    StringBuilder sb = new StringBuilder(self.chainDigest);
                    for (String step : path) {
                        ChainSummary chain = resolveClassChainSummary(step, row);
                        conditional |= chain.envConditional && (elsewhere || !step.equals(nested));
                        sb.append('>').append(step).append('=').append(chain.chainDigest);
                    }
                    parts.add(sb.toString());
                }
                String hash = AxiomCanonicalHasher.sha256Hex16(String.join(";", parts).getBytes(StandardCharsets.UTF_8));
                // With two ways, one can have run while a condition ended the other. Other heirs: checkSoleHeirs
                boolean sole = conditional && paths.size() == 1 && isInAbstractClass(nested, row);
                String value = (sole ? TaskEnvironments.SOLE_HEIR : conditional ? "COND:" : "") + hash;
                for (String test : tests) {
                    out.add(Map.entry(
                            TaskEnvironments.heirAtomKey(taskAtomKey, className, nested.replace('/', '.') + "#" + test),
                            value));
                }
            });
            return out;
        }

        /** Whether the class that contains the nested class does not run it itself. */
        private boolean isInAbstractClass(String nested, AxiomRunner.ModuleClasspath row) {
            String cls = nested;
            NestedClasses.Type type = resolveClassSummary(cls, row).type;
            while (type != null && type.isInner() && cls.lastIndexOf('$') > 0) {
                cls = cls.substring(0, cls.lastIndexOf('$'));
                type = resolveClassSummary(cls, row).type;
            }
            return type != null && !type.isInner() && !type.isConcrete();
        }

        ParentSummary resolveClassSummary(String internalName, AxiomRunner.ModuleClasspath row) {
            if (internalName == null
                    || internalName.startsWith("java/")
                    || internalName.startsWith("javax/")) {
                return ParentSummary.EMPTY;
            }
            String rowKey = row != null ? row.key() : "";
            String rowCacheKey = rowKey + "|" + internalName;
            ParentSummary cached = byRowAndInternal.get(rowCacheKey);
            if (cached != null) return cached;

            RawClassMeta raw = lookupRawMeta(internalName, row);
            if (raw == RawClassMeta.EMPTY) {
                byRowAndInternal.put(rowCacheKey, ParentSummary.EMPTY);
                return ParentSummary.EMPTY;
            }

            List<String> classAnns = new ArrayList<>(raw.classAnnPayloads);
            boolean classEnvCond = false;
            for (String aDesc : raw.classAnnDescs) {
                AnnotationSummary as = resolveAnnotation(aDesc, row);
                if (as.isEnvConditional) classEnvCond = true;
                if (!as.transitiveDigest.isEmpty()) classAnns.add("META:" + aDesc + "=" + as.transitiveDigest);
            }
            Collections.sort(classAnns);

            Map<String, String> testMethods = new TreeMap<>();
            Set<String> envCondMethods = new HashSet<>();
            for (RawMethod m : raw.methods) {
                boolean isTest = false;
                boolean mEnvCond = false;
                List<String> mAnns = new ArrayList<>(m.annPayloads);
                for (String aDesc : m.annDescs) {
                    AnnotationSummary as = resolveAnnotation(aDesc, row);
                    if (as.isTestMeta) isTest = true;
                    if (as.isEnvConditional) mEnvCond = true;
                    if (!as.transitiveDigest.isEmpty()) mAnns.add("META:" + aDesc + "=" + as.transitiveDigest);
                }
                if (isTest) {
                    Collections.sort(mAnns);
                    String sigPayload = m.access + "|" + m.name + "|" + m.desc + "|" + String.join(";", mAnns);
                    String h = AxiomCanonicalHasher.sha256Hex16(sigPayload.getBytes(StandardCharsets.UTF_8));
                    testMethods.merge(m.name, h, (a, b) -> a + "," + b);
                    if (mEnvCond) envCondMethods.add(m.name);
                }
            }

            List<String> parents = new ArrayList<>();
            if (raw.superName != null && !"java/lang/Object".equals(raw.superName)) {
                parents.add(raw.superName);
            }
            parents.addAll(raw.interfaces);
            String hdr = raw.access + "|" + raw.superName + "|" + String.join(",", raw.interfaces)
                    + "|" + String.join(";", classAnns);
            String headerDigest = AxiomCanonicalHasher.sha256Hex16(hdr.getBytes(StandardCharsets.UTF_8));
            ParentSummary summary = new ParentSummary(parents, testMethods, envCondMethods, headerDigest, classEnvCond,
                    row == null || row.launch().byClass().isEmpty() ? Set.of() : enginesByClass(internalName, raw),
                    testsByRunner(raw), hasRunner(raw), customRunner(raw), raw.type);
            byRowAndInternal.put(rowCacheKey, summary);
            return summary;
        }

        private static boolean isTestAnnotation(String annDesc) {
            return AxiomCanonicalHasher.isTestAnnotation(annDesc)
                    || "Lorg/junit/platform/commons/annotation/Testable;".equals(annDesc);
        }

        /** An annotation whose own annotations say nothing about which tests run (or that is no class at all). */
        private static boolean isKnownAnnotation(String annDesc) {
            if (!annDesc.startsWith("L") || !annDesc.endsWith(";")) return true;
            String internalName = annDesc.substring(1, annDesc.length() - 1);
            return internalName.startsWith("java/")
                    || internalName.startsWith("javax/")
                    || "kotlin/Metadata".equals(internalName)
                    || internalName.startsWith("org/jetbrains/annotations/")
                    || isTestAnnotation(annDesc)
                    || internalName.startsWith("org/junit/jupiter/api/Tag")
                    || internalName.startsWith("org/junit/jupiter/api/Disabled")
                    || internalName.startsWith("org/junit/jupiter/api/condition/")
                    || "org/junit/Test".equals(internalName)
                    || "org/junit/Ignore".equals(internalName)
                    || "kotlin/test/Test".equals(internalName);
        }

        private AnnotationSummary resolveAnnotation(String annDesc, AxiomRunner.ModuleClasspath row) {
            boolean directTest = isTestAnnotation(annDesc);
            boolean directEnv = ENV_CONDITIONAL_ANNOTATIONS.contains(annDesc);
            if (isKnownAnnotation(annDesc)) return new AnnotationSummary(directTest, directEnv, "");

            String rowKey = row != null ? row.key() : "";
            String cacheKey = rowKey + "|" + annDesc;
            AnnotationSummary cached = annByRowAndDesc.get(cacheKey);
            if (cached != null) return cached;
            // Over the set of annotations reachable from it: they can refer to each other in a circle
            // (kotlin's @Target and @Retention do), and a digest built from the digests of others would
            // then depend on which of them a thread happened to ask for first
            boolean isTest = directTest;
            boolean isEnv = directEnv;
            List<String> parts = new ArrayList<>();
            Set<String> seen = new HashSet<>(Set.of(annDesc));
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(seen);
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                RawClassMeta meta = lookupRawMeta(cur.substring(1, cur.length() - 1), row);
                for (String payload : meta.classAnnPayloads) parts.add(cur + "=" + payload);
                for (String metaDesc : meta.classAnnDescs) {
                    if (metaDesc.startsWith("Ljava/lang/annotation/") || !seen.add(metaDesc)) continue;
                    if (isTestAnnotation(metaDesc)) isTest = true;
                    if (ENV_CONDITIONAL_ANNOTATIONS.contains(metaDesc)) isEnv = true;
                    if (!isKnownAnnotation(metaDesc)) queue.add(metaDesc);
                }
            }
            Collections.sort(parts);
            String digest = parts.isEmpty()
                    ? "" : AxiomCanonicalHasher.sha256Hex16(String.join(";", parts).getBytes(StandardCharsets.UTF_8));
            AnnotationSummary res = new AnnotationSummary(isTest, isEnv, digest);
            annByRowAndDesc.put(cacheKey, res);
            return res;
        }

        private RawClassMeta lookupRawMeta(String internalName, AxiomRunner.ModuleClasspath row) {
            String dotName = internalName.replace('/', '.');
            String entryRel = internalName + ".class";
            if (row != null) {
                PreparedRowClasspath prepared = prepareRow(row);
                Path[] paths = prepared.paths();
                boolean[] isDir = prepared.isDir();
                boolean[] isJar = prepared.isJar();
                for (int i = 0; i < paths.length; i++) {
                    Path p = paths[i];
                    if (isDir[i]) {
                        Path candidate = p.resolve(entryRel);
                        if (Files.isRegularFile(candidate)) {
                            return parseClassFileCached(candidate, internalName);
                        }
                    } else if (isJar[i]) {
                        Set<String> entries = jarClassEntries.computeIfAbsent(p, jar -> {
                            if (profile != null) profile.membershipJarIndexOpens.incrementAndGet();
                            return readJarClassEntries(jar);
                        });
                        if (entries.contains(entryRel)) {
                            String jarKey = p + "|" + internalName;
                            RawClassMeta hit = rawByPath.get(jarKey);
                            if (hit != null) return hit;
                            RawClassMeta parsed = parseJarClass(p, entryRel);
                            rawByPath.put(jarKey, parsed);
                            return parsed;
                        }
                    }
                }
            }
            List<AxiomRunner.ClassLocation> locs = AxiomRunner.locateAll(allIndex, dotName);
            for (AxiomRunner.ClassLocation loc : locs) {
                if (Files.isRegularFile(loc.classFile())) {
                    return parseClassFileCached(loc.classFile(), internalName);
                }
            }
            return RawClassMeta.EMPTY;
        }

        private RawClassMeta parseClassFileCached(Path classFile, String internalName) {
            String key = classFile + "|" + internalName;
            RawClassMeta hit = rawByPath.get(key);
            if (hit != null) return hit;
            RawClassMeta parsed;
            try {
                parsed = parseRawBytes(Files.readAllBytes(classFile));
            } catch (IOException | RuntimeException e) {
                parsed = RawClassMeta.EMPTY;
            }
            rawByPath.put(key, parsed);
            return parsed;
        }

        private static Set<String> readJarClassEntries(Path jarPath) {
            Set<String> out = new HashSet<>();
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                var en = zip.entries();
                while (en.hasMoreElements()) {
                    String name = en.nextElement().getName();
                    if (name.endsWith(".class")) out.add(name);
                }
            } catch (IOException ignored) {
            }
            return out;
        }

        private static RawClassMeta parseJarClass(Path jarPath, String entryRel) {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                java.util.zip.ZipEntry ze = zip.getEntry(entryRel);
                if (ze == null) return RawClassMeta.EMPTY;
                try (InputStream in = zip.getInputStream(ze)) {
                    return parseRawBytes(in.readAllBytes());
                }
            } catch (IOException | RuntimeException e) {
                return RawClassMeta.EMPTY;
            }
        }

        private static RawClassMeta parseRawBytes(byte[] bytes) {
            org.objectweb.asm.ClassReader pcr = new org.objectweb.asm.ClassReader(bytes);
            List<String> classAnnDescs = new ArrayList<>();
            List<String> classAnnPayloads = new ArrayList<>();
            List<RawMethod> methods = new ArrayList<>();
            InheritedNested.TypeReader type = new InheritedNested.TypeReader(pcr.getClassName());
            pcr.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public void visitInnerClass(String name, String outer, String simpleName, int access) {
                    type.visitInnerClass(name, outer, access);
                }

                @Override
                public org.objectweb.asm.AnnotationVisitor visitAnnotation(String aDesc, boolean visible) {
                    if ("Lkotlin/Metadata;".equals(aDesc)) return null;
                    classAnnDescs.add(aDesc);
                    StringBuilder sb = new StringBuilder("CANN:").append(aDesc).append(':').append(visible).append(':');
                    return new org.objectweb.asm.AnnotationVisitor(
                            org.objectweb.asm.Opcodes.ASM9, appendAnnotationVisitor(sb)) {
                        @Override
                        public void visitEnd() {
                            classAnnPayloads.add(sb.toString());
                        }
                    };
                }

                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(
                        int access, String name, String desc, String sig, String[] exceptions) {
                    if ((access & (org.objectweb.asm.Opcodes.ACC_ABSTRACT | org.objectweb.asm.Opcodes.ACC_PRIVATE)) != 0) {
                        return null;
                    }
                    List<String> annDescs = new ArrayList<>();
                    List<String> annPayloads = new ArrayList<>();
                    String[] feature = new String[1];
                    return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String aDesc, boolean visible) {
                            annDescs.add(aDesc);
                            StringBuilder sb = new StringBuilder("MANN:").append(aDesc).append(':').append(visible).append(':');
                            return new org.objectweb.asm.AnnotationVisitor(
                                    org.objectweb.asm.Opcodes.ASM9, appendAnnotationVisitor(sb)) {
                                @Override
                                public void visit(String n, Object v) {
                                    if ("name".equals(n) && "Lorg/spockframework/runtime/model/FeatureMetadata;".equals(aDesc)) {
                                        feature[0] = String.valueOf(v);
                                    }
                                    super.visit(n, v);
                                }

                                @Override
                                public void visitEnd() {
                                    annPayloads.add(sb.toString());
                                }
                            };
                        }

                        @Override
                        public void visitEnd() {
                            // A public testX() can be a JUnit 3 test
                            if (!annDescs.isEmpty() || (access & org.objectweb.asm.Opcodes.ACC_PUBLIC) != 0
                                    && name.startsWith("test") && "()V".equals(desc)) {
                                methods.add(new RawMethod(access, name, desc, annDescs, annPayloads, feature[0]));
                            }
                        }
                    };
                }
            }, org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
            List<String> ifaces = java.util.Arrays.asList(pcr.getInterfaces());
            return new RawClassMeta(pcr.getAccess(), pcr.getSuperName(), ifaces, classAnnDescs, classAnnPayloads, methods,
                    type.type(pcr.getAccess(), pcr.getSuperName()));
        }

        private static org.objectweb.asm.AnnotationVisitor appendAnnotationVisitor(StringBuilder sb) {
            return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public void visit(String n, Object v) {
                    sb.append("V(").append(n).append('=');
                    if (v instanceof byte[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof boolean[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof short[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof char[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof int[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof long[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof float[] a) sb.append(java.util.Arrays.toString(a));
                    else if (v instanceof double[] a) sb.append(java.util.Arrays.toString(a));
                    else sb.append(v);
                    sb.append(')');
                }

                @Override
                public void visitEnum(String n, String d, String v) {
                    sb.append("E(").append(n).append(':').append(d).append('=').append(v).append(')');
                }

                @Override
                public org.objectweb.asm.AnnotationVisitor visitAnnotation(String n, String d) {
                    sb.append("A(").append(n).append(':').append(d).append('{');
                    return new org.objectweb.asm.AnnotationVisitor(
                            org.objectweb.asm.Opcodes.ASM9, appendAnnotationVisitor(sb)) {
                        @Override public void visitEnd() { sb.append("})"); }
                    };
                }

                @Override
                public org.objectweb.asm.AnnotationVisitor visitArray(String n) {
                    sb.append("R(").append(n).append('[');
                    return new org.objectweb.asm.AnnotationVisitor(
                            org.objectweb.asm.Opcodes.ASM9, appendAnnotationVisitor(sb)) {
                        @Override public void visitEnd() { sb.append("])"); }
                    };
                }
            };
        }
    }

    /**
     * The selected tests that are in heavy classes ({@link AxiomRunner#inHeavyClass}): what
     * {@code axiom run --lane heavy} runs of the selection.
     *
     * @param tests those test ids, in selection order
     * @param classes the heavy classes they are in, sorted
     */
    public record HeavySelection(List<String> tests, Set<String> classes) {}

    public static HeavySelection heavySelection(
            java.util.Collection<String> selected, Map<String, List<AxiomRunner.ClassLocation>> index) {
        List<String> tests = new ArrayList<>();
        Set<String> classes = new TreeSet<>();
        Map<String, Boolean> heavyClass = new HashMap<>();
        for (String tid : selected) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
            if (spec == null) continue;
            if (heavyClass.computeIfAbsent(spec.className(), cls -> AxiomRunner.inHeavyClass(index, cls))) {
                tests.add(tid);
                classes.add(spec.className());
            }
        }
        return new HeavySelection(tests, classes);
    }

    /**
     * A test id for a file with one id per line. A parameterized name with a line end or a tab in it
     * becomes its method, which runs every invocation.
     */
    private static String idLine(String id) {
        if (id.indexOf('\n') < 0 && id.indexOf('\r') < 0 && id.indexOf('\t') < 0) return id;
        String method = baseMethodTestId(id);
        return method != null && method.equals(encodeField(method)) ? method : encodeField(id);
    }

    private static java.util.Collection<String> idLines(java.util.Collection<String> ids) {
        Set<String> lines = new java.util.LinkedHashSet<>(ids.size() * 2);
        for (String id : ids) lines.add(idLine(id));
        return lines;
    }

    /** {@code axiom select}; returns the exit code (0, or {@value BuildStatus#EXIT_BUILD_NOT_SOUND} for a refused build). */
    private static int runSelect(
            Path repo,
            Path goldenFile,
            String target,
            boolean verbose,
            Path outFile,
            Path manifestFile,
            Path gradleFilterOut,
            Path gradleTasksOut,
            Path heavyOut,
            Path buildStatus,
            boolean printProfileFlag,
            Path profileOutFlag, Path reasonsOut, Path durationsOut)
            throws IOException {
        boolean printProfile = printProfileFlag || "1".equals(System.getenv("AXIOM_SELECT_PROFILE"));
        Path profileOut = profileOutFlag;
        if (profileOut == null) {
            String envProfileOut = System.getenv("AXIOM_SELECT_PROFILE_OUT");
            if (envProfileOut != null && !envProfileOut.isBlank()) {
                profileOut = Path.of(envProfileOut);
            }
        }
        if (profileOut != null) Files.deleteIfExists(profileOut);
        SelectionProfile profile = (printProfile || profileOut != null) ? new SelectionProfile() : null;

        boolean haveManifest = manifestFile != null && Files.isRegularFile(manifestFile);
        if (manifestFile != null && !haveManifest && heavyOut == null) {
            throw new IllegalArgumentException("Missing --manifest " + manifestFile);
        }
        if (heavyOut != null && !haveManifest) {
            // An empty --heavy-out would tell CI there is no heavy job to start, and the heavy tests would never run
            throw new IllegalArgumentException("--heavy-out needs --manifest <classpaths.tsv> (an existing file): which classes"
                    + " are heavy is read from the test classes the manifest lists"
                    + (manifestFile != null ? "; " + manifestFile + " does not exist" : ""));
        }
        long tManifest0 = System.nanoTime();
        Map<String, AxiomRunner.ModuleClasspath> rows = haveManifest ? AxiomRunner.readManifest(manifestFile) : Map.of();
        if (haveManifest && rows.isEmpty()) throw new IOException("Empty selection manifest");
        if (profile != null) {
            profile.manifestReadMs = SelectionProfile.nanosToMs(System.nanoTime() - tManifest0);
            profile.manifestRows = rows.size();
            if (haveManifest) {
                try {
                    profile.manifestBytes = Files.size(manifestFile);
                } catch (IOException ignored) {
                }
            }
            profile.sampleHeap();
        }
        if (buildStatus != null && !buildStatusAllows(buildStatus)) {
            return BuildStatus.EXIT_BUILD_NOT_SOUND;
        }
        long t0 = System.nanoTime();
        Selection selection = select(repo, goldenFile, target, rows, profile, durationsOut != null, reasonsOut != null);
        SelectionResult res = selection.result();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        long tPost0 = System.nanoTime();
        Set<String> filteredOut;
        Map<String, List<AxiomRunner.ClassLocation>> index;
        if (haveManifest || gradleFilterOut != null || gradleTasksOut != null) {
            if (selection.indexes() != null) {
                index = selection.indexes().runnerIndex();
                filteredOut = selection.indexes().filteredOut();
            } else {
                filteredOut = new TreeSet<>();
                index = AxiomRunner.indexTestClassRows(rows, filteredOut);
            }
        } else {
            filteredOut = Set.of();
            index = Map.of();
        }
        InheritedNested nested = new InheritedNested(index, rows);
        List<String> unrunnable = new ArrayList<>();
        int deletedCount = 0;
        int patternFilteredCount = 0;
        if (haveManifest) {
            // A selected test that no test task of the manifest has never runs. If its class is gone
            // at HEAD, the test was deleted: leave it out. If the class still exists, its test task is
            // missing from the manifest (not exported, or its classpath could not be resolved), and
            // passing would skip a test that must run.
            Set<String> deleted = new TreeSet<>();
            Set<String> leftOutByPatterns = new TreeSet<>();
            Set<String> noLongerInherited = new TreeSet<>();
            for (java.util.Iterator<String> it = res.toRun.iterator(); it.hasNext(); ) {
                String tid = it.next();
                AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
                if (spec == null) continue;
                boolean located = !AxiomRunner.locateAll(index, spec.className()).isEmpty();
                // A class that is gone at HEAD is none of the repository: a library can still have it
                Map<String, Map<String, Boolean>> hosts = nestedClassOf(spec) == null
                        || located && res.classesGoneAtHead().contains(spec.className())
                        ? null : nested.hostsOf(nestedClassOf(spec));
                // Kept, a test that nothing runs fails the filtered build and axiom run
                if (hosts != null && hosts.isEmpty() && !res.inheritedClasses().contains(spec.className())) {
                    noLongerInherited.add(tid);
                    it.remove();
                }
                if (hosts != null || located) continue;
                if (res.classesGoneAtHead().contains(spec.className())) {
                    deleted.add(tid);
                    it.remove();
                } else if (filteredOut.contains(spec.className())) {
                    // The test task's include/exclude patterns leave the class out: Gradle does not run it
                    leftOutByPatterns.add(tid);
                    it.remove();
                } else {
                    unrunnable.add(tid);
                }
            }
            deletedCount = deleted.size();
            if (!noLongerInherited.isEmpty()) {
                System.out.printf("[axiom] %d selected test(s) are in @Nested classes of abstract classes that no test class extends"
                                + " any more and are left out, e.g. %s%n",
                        noLongerInherited.size(), AxiomRunner.sampleOf(noLongerInherited, 3));
            }
            patternFilteredCount = leftOutByPatterns.size();
            if (!deleted.isEmpty()) {
                System.out.printf("[axiom] %d selected test(s) are in classes deleted at HEAD and are left out, e.g. %s%n",
                        deleted.size(), AxiomRunner.sampleOf(deleted, 3));
            }
            if (!leftOutByPatterns.isEmpty()) {
                System.out.printf("[axiom] %d selected test(s) are in classes that the exclude patterns of every test task of"
                                + " their project leave out (Gradle does not run them either) and are left out, e.g. %s%n",
                        leftOutByPatterns.size(), AxiomRunner.sampleOf(leftOutByPatterns, 3));
            }
        }

        if (outFile != null) {
            if (outFile.getParent() != null) {
                Files.createDirectories(outFile.getParent());
            }
            Files.writeString(
                    outFile,
                    res.toRun.isEmpty() ? "" : String.join("\n", idLines(res.toRun)) + "\n",
                    StandardCharsets.UTF_8);
        }
        if (gradleFilterOut != null || gradleTasksOut != null) {
            GradleFilter filter = buildGradleFilterForRows(res, index, nested);
            if (gradleFilterOut != null) {
                if (gradleFilterOut.getParent() != null) {
                    Files.createDirectories(gradleFilterOut.getParent());
                }
                Files.writeString(
                        gradleFilterOut,
                        filter.lines().isEmpty() ? "" : String.join("\n", filter.lines()) + "\n",
                        StandardCharsets.UTF_8);
            }
            if (gradleTasksOut != null) {
                // The test tasks that have a selected test. Asking Gradle for these instead of
                // every test task spares it the up-to-date checks of everything the others depend on.
                // Sorted: Gradle keeps one configuration cache entry per task list as typed, order included
                Set<String> taskPaths = new java.util.TreeSet<>();
                for (String key : filter.rows()) {
                    AxiomRunner.ModuleClasspath row = rows.get(key);
                    if (row != null) taskPaths.add(row.taskPath());
                }
                if (gradleTasksOut.getParent() != null) {
                    Files.createDirectories(gradleTasksOut.getParent());
                }
                Files.writeString(
                        gradleTasksOut,
                        taskPaths.isEmpty() ? "" : String.join("\n", taskPaths) + "\n",
                        StandardCharsets.UTF_8);
            }
            if (filter.unlocatedTests() > 0) {
                System.out.printf(
                        "[axiom] Gradle filter: %d selected test(s) are in no test task of the manifest (a test class that was"
                                + " deleted, a module that was not exported, or a stale manifest). Gradle will NOT run them."
                                + " Export the manifest from the commit under test.%n",
                        filter.unlocatedTests());
            }
            if (filter.testTasks() > 0) {
                // Every module in the filter file costs one Gradle test task (JVM fork, classpath,
                // Robolectric start-up) however few tests it runs, so say how many the floor adds.
                System.out.printf(
                        "[axiom] Gradle filter: %d test task(s) will run; %d of them only for the %d always-run test(s)"
                                + " (unsealed, previously failed or no witness). `axiomatic snapshot` lists what unseals tests.%n",
                        filter.testTasks(), filter.floorOnlyTestTasks(), filter.floorTests());
            }
            if (filter.wholeClassTests() > 0) {
                System.out.printf(
                        "[axiom] Gradle filter: %d selected test(s) have a display name that is not a method name"
                                + " (for example JUnitParams @TestCaseName); their classes run whole.%n",
                        filter.wholeClassTests());
            }
        }

        double skipPct = res.totalTests == 0 ? 0.0 : (100.0 * res.toSkip.size() / res.totalTests);
        System.out.printf("[axiom] Selection complete in %d ms%n", elapsedMs);
        System.out.printf("  Changed atoms : %d%n", res.changedAtoms.size());
        System.out.printf("  Total tests   : %d%n", res.totalTests);
        System.out.printf("  RUN           : %d%n", res.toRun.size());
        System.out.printf("  SKIP          : %d (%.1f%% skipped)%n", res.toSkip.size(), skipPct);

        printTaskChangeDiagnostics(res, verbose);

        if (verbose || res.toRun.size() <= 30) {
            for (String test : res.toRun) {
                List<String> why = res.reasons.getOrDefault(test, List.of());
                String sample = why.size() > 3
                        ? String.join(", ", why.subList(0, 3)) + " (+" + (why.size() - 3) + " more)"
                        : String.join(", ", why);
                System.out.println("  -> RUN " + (idLine(test).equals(test) ? test : encodeField(test)) + "  [" + sample + "]");
            }
        }

        Set<String> heavyIds = Set.of();
        int heavySelectedCount = 0;
        if (haveManifest) {
            HeavySelection heavy = heavySelection(res.toRun, index);
            heavySelectedCount = heavy.tests().size();
            heavyIds = Set.copyOf(heavy.tests());
            if (heavy.tests().isEmpty()) {
                System.out.println("[axiom] No selected test is in a heavy class (ArchUnit): `axiomatic run --lane heavy` has nothing to run.");
            } else {
                System.out.printf(
                        "[axiom] %d selected test(s) are in %d heavy class(es) (ArchUnit): %s. `axiomatic run --lane fast` runs"
                                + " the rest; run `--lane heavy` in a parallel job.%n",
                        heavy.tests().size(), heavy.classes().size(), AxiomRunner.sampleOf(heavy.classes(), 10));
            }
            if (heavyOut != null) {
                if (heavyOut.getParent() != null) Files.createDirectories(heavyOut.getParent());
                Files.writeString(
                        heavyOut,
                        heavy.tests().isEmpty() ? "" : String.join("\n", idLines(heavy.tests())) + "\n",
                        StandardCharsets.UTF_8);
            }
        }
        if (durationsOut != null) {
            Files.createDirectories(durationsOut.toAbsolutePath().getParent());
            try (var writer = Files.newBufferedWriter(durationsOut)) {
                Map<String, Long> perLine = new TreeMap<>();
                for (String id : res.toRun) {
                    perLine.merge(idLine(id), selection.history().get(id).durationUs(), Long::sum);
                }
                for (var e : perLine.entrySet()) writer.write(e.getKey() + "\t" + e.getValue() + "\n");
            }
        }
        if (reasonsOut != null) {
            Map<String, String> names = new HashMap<>();
            for (var row : rows.values()) names.put(TaskEnvironments.taskAtomKey(repo, row), row.taskPath());
            SelectionCosts.write(reasonsOut, res, selection.history(), names, heavyIds);
        }
        if (profile != null) {
            profile.postSelectMs = SelectionProfile.nanosToMs(System.nanoTime() - tPost0);
            profile.heavySelected = heavySelectedCount;
            profile.deletedFiltered = deletedCount;
            profile.patternFiltered = patternFilteredCount;
            profile.finishTotal();
            if (profileOut != null) {
                profile.write(profileOut);
            }
            if (printProfile) {
                System.out.println(profile.formatSummary());
            }
        }
        if (!unrunnable.isEmpty()) {
            Set<String> classes = new TreeSet<>();
            for (String tid : unrunnable) {
                AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
                if (spec != null) classes.add(spec.className());
            }
            System.err.printf("[axiom] ERROR: %d selected test(s) in %d class(es) that exist at HEAD are in no test task of the"
                            + " manifest, so nothing would run them: %s. Export every test task (axiomExportClasspath prints"
                            + " the tasks whose classpath it could not resolve) from the commit under test. Exit code %d.%n",
                    unrunnable.size(), classes.size(), AxiomRunner.sampleOf(classes, 5), EXIT_UNRUNNABLE);
            return EXIT_UNRUNNABLE;
        }
        return 0;
    }

    /**
     * Prints concise (default) or entry-level (verbose) diagnostics explaining changed {@code TASK:}
     * environments and counts of tests selected solely by task fingerprints (computed over the
     * final runnable {@code res.toRun} set).
     */
    private static void printTaskChangeDiagnostics(SelectionResult res, boolean verbose) {
        Map<String, TaskEnvironmentAnalysis.TaskChangeDetail> taskChanges = res.taskChanges();
        if (taskChanges == null || taskChanges.isEmpty()) return;

        // Compute task-only counts over final runnable tests in res.toRun (excluding deleted/pattern-filtered).
        int totalTaskOnly = 0;
        int multiTaskOnly = 0;
        Map<String, Integer> solelyBySingleTask = new HashMap<>();
        Map<String, Integer> alsoByOtherReason = new HashMap<>();

        for (String tid : res.toRun()) {
            List<String> why = res.reasons().get(tid);
            if (why == null || why.isEmpty()) continue;
            Set<String> taskReasons = new java.util.LinkedHashSet<>();
            boolean hasNonTaskReason = false;
            for (String r : why) {
                if (TaskEnvironments.isTaskAtom(r)) {
                    taskReasons.add(r);
                } else if (r.startsWith(TaskEnvironments.TASK_RES_PREFIX)) {
                    taskReasons.add(TaskEnvironments.TASK_PREFIX + r.substring(TaskEnvironments.TASK_RES_PREFIX.length()));
                } else {
                    hasNonTaskReason = true;
                }
            }
            if (taskReasons.isEmpty()) continue;
            if (!hasNonTaskReason) {
                totalTaskOnly++;
                if (taskReasons.size() == 1) {
                    String soleTask = taskReasons.iterator().next();
                    solelyBySingleTask.merge(soleTask, 1, Integer::sum);
                } else {
                    multiTaskOnly++;
                }
            } else {
                for (String ta : taskReasons) {
                    alsoByOtherReason.merge(ta, 1, Integer::sum);
                }
            }
        }

        int invalidatedCount = 0;
        int narrowedCount = 0;
        for (TaskEnvironmentAnalysis.TaskChangeDetail d : taskChanges.values()) {
            if (d.narrowed()) narrowedCount++;
            else invalidatedCount++;
        }

        if (!verbose) {
            if (totalTaskOnly > 0 || invalidatedCount > 0) {
                System.out.printf(
                        "[axiom] Task environments: %d changed (%d invalidated, %d narrowed); "
                                + "%d test(s) selected solely by TASK:%s (pass --verbose for entry details)%n",
                        taskChanges.size(), invalidatedCount, narrowedCount, totalTaskOnly,
                        multiTaskOnly > 0 ? (" [" + multiTaskOnly + " across multiple tasks]") : "");
            }
            return;
        }

        System.out.printf(
                "[axiom] Task environment changes: %d task(s) (%d invalidated, %d narrowed; "
                        + "%d test(s) selected solely by TASK:%s)%n",
                taskChanges.size(), invalidatedCount, narrowedCount, totalTaskOnly,
                multiTaskOnly > 0 ? (", " + multiTaskOnly + " across multiple tasks") : "");
        for (TaskEnvironmentAnalysis.TaskChangeDetail d : taskChanges.values()) {
            int sole = solelyBySingleTask.getOrDefault(d.taskAtomKey(), 0);
            int other = alsoByOtherReason.getOrDefault(d.taskAtomKey(), 0);
            System.out.printf("  * %s [%s] — solely by TASK: %d, also matched other reasons: %d (%s)%n",
                    d.taskAtomKey(),
                    d.narrowed() ? "NARROWED" : "INVALIDATED",
                    sole, other,
                    d.narrowingStatus());
            for (TaskEnvironmentAnalysis.EntryChange ec : d.changes()) {
                System.out.println("      - " + TaskEnvironmentAnalysis.formatEntryChange(ec));
            }
        }
    }

    /** {@code axiom select --manifest}: a selected test that exists at HEAD has no test task in the manifest. */
    public static final int EXIT_UNRUNNABLE = 4;

    /**
     * @param lines content of the {@code --gradle-filter-out} file: {@code row<TAB>test id},
     *     or a bare test id when no test task has the class, and comments that say which lines are
     *     {@link #HELPER helpers}. The row is the Gradle project
     *     path, or the task path when the project has several test tasks
     * @param wholeClassTests selected tests that are filtered by class instead of by name
     * @param rows keys of the manifest rows (test tasks) that have a selected test
     * @param unlocatedTests selected tests whose class no test task of the manifest has
     */
    public record GradleFilter(
            List<String> lines, int testTasks, int floorOnlyTestTasks, int floorTests, int wholeClassTests,
            Set<String> rows, int unlocatedTests) {}

    /** {@link #buildGradleFilterForRows} for an index that lists one test task per class. */
    public static GradleFilter buildGradleFilter(SelectionResult res, Map<String, AxiomRunner.ClassLocation> index) {
        Map<String, List<AxiomRunner.ClassLocation>> rows = new HashMap<>();
        index.forEach((cls, loc) -> rows.put(cls, List.of(loc)));
        return buildGradleFilterForRows(res, rows);
    }

    /**
     * Turns a selection into the lines {@code axiom-filter.init.gradle.kts} reads.
     *
     * <p>Gradle filters JUnit 4 tests by the name the runner offers it, which for some runners
     * is the Java method even when the test is later reported under another name (JUnitParams
     * with {@code @TestCaseName}). A pattern made from such a display name matches nothing and
     * Gradle would drop the test without a word. So when the name of a selected test is not a
     * method its class (or a superclass that can be read) declares, the whole class is selected.
     *
     * <p>A class that several test tasks have (product flavors, or the same class name in two
     * modules) is selected in each of them: the id does not say which one it was recorded in.
     */
    public static GradleFilter buildGradleFilterForRows(
            SelectionResult res, Map<String, List<AxiomRunner.ClassLocation>> index) {
        return buildGradleFilterForRows(res, index, new InheritedNested(index, Map.of()));
    }

    /**
     * Precedes a line without which Gradle would not run another one. Gradle scans only the classes that a pattern
     * names, so a pattern for {@code Contract$Shared} alone runs nothing when {@code ContractTest extends Contract}
     * is what runs it. The filter script does not expect results for such a class, and does not look for the
     * class of such a test in the task's own classes. Filter scripts of older versions skip it as a comment.
     */
    private static final String HELPER = "#helper\t";

    /**
     * {@code #whole<TAB>row<TAB>class}: all tests of the class that the baseline knows are selected, so one pattern
     * for the class can replace those for its tests. Gradle compares every test with every pattern. The lines of the
     * tests stay: they say which results to expect. Other readers skip this one as a comment.
     */
    private static final String WHOLE = "#whole\t";

    /** The name of a {@code @Nested} class if the test can be in one, else null. */
    private static String nestedClassOf(AxiomRunner.TestSpec spec) {
        return spec != null && spec.uniqueId() == null && !spec.methodName().isEmpty() ? spec.className() : null;
    }

    private static GradleFilter buildGradleFilterForRows(
            SelectionResult res, Map<String, List<AxiomRunner.ClassLocation>> index, InheritedNested nested) {
        Set<String> helpers = new java.util.LinkedHashSet<>();
        Set<String> lines = new java.util.LinkedHashSet<>();
        // Per row: does any selected test there exist because of the change itself?
        Map<String, Boolean> rowHasImpactedTest = new TreeMap<>();
        Map<String, Set<String>> methodNames = new HashMap<>();
        int floorTests = 0;
        int wholeClass = 0;
        int unlocated = 0;
        for (String tid : res.toRun) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
            List<AxiomRunner.ClassLocation> locs =
                    spec != null ? AxiomRunner.locateAll(index, spec.className()) : List.of();
            boolean floorOnly = ALWAYS_RUN_REASONS.containsAll(res.reasons.getOrDefault(tid, List.of()));
            if (floorOnly) floorTests++;
            Map<String, Map<String, Boolean>> hosts = nestedClassOf(spec) == null ? null : nested.hostsOf(nestedClassOf(spec));
            if (hosts != null) {
                Set<String> ownRows = new HashSet<>();
                for (AxiomRunner.ClassLocation loc : locs) ownRows.add(loc.moduleId());
                hosts.forEach((row, classes) -> {
                    String owner = AxiomRunner.gradlePathOfKey(row) + "\t";
                    for (String host : classes.keySet()) {
                        // JUnit reaches the class through the one that contains it without a line for that
                        if (!spec.className().startsWith(host + "$")) helpers.add(owner + AxiomRunner.outerClassName(host));
                    }
                    if (ownRows.contains(row)) return;
                    // The nested class is in another module or a library, so nothing here can check the method
                    lines.add(owner + idLine(tid));
                    helpers.add(owner + idLine(tid));
                    rowHasImpactedTest.merge(row, !floorOnly, Boolean::logicalOr);
                });
                if (locs.isEmpty() && !hosts.isEmpty()) continue;
            }
            if (locs.isEmpty()) {
                lines.add(idLine(tid));
                unlocated++;
                continue;
            }
            boolean whole = false;
            for (AxiomRunner.ClassLocation loc : locs) {
                // Only its classes in other test tasks inherit the nested class
                if (hosts != null && !hosts.isEmpty() && !hosts.containsKey(loc.moduleId()) && nested.isComplete()) continue;
                rowHasImpactedTest.merge(loc.moduleId(), !floorOnly, Boolean::logicalOr);
                if (spec.uniqueId() == null && !spec.methodName().isEmpty() && !namesAMethod(index, loc.moduleId(), spec, methodNames)) {
                    whole = true;
                    lines.add(AxiomRunner.gradlePathOfKey(loc.moduleId()) + "\t" + spec.className());
                } else {
                    lines.add(AxiomRunner.gradlePathOfKey(loc.moduleId()) + "\t" + idLine(tid));
                }
            }
            if (whole) wholeClass++;
        }
        List<String> all = new ArrayList<>(lines);
        for (String helper : helpers) {
            // A selected test can name the class or test too: then it is no mere helper
            boolean isTest = helper.indexOf('#') > 0;
            if (!isTest && !lines.add(helper)) continue;
            all.add(HELPER + helper);
            if (!isTest) all.add(helper);
        }
        for (String cls : wholeClasses(lines, helpers, res.toSkip)) all.add(WHOLE + cls);
        long floorOnlyRows = rowHasImpactedTest.values().stream().filter(v -> !v).count();
        return new GradleFilter(
                all, rowHasImpactedTest.size(), (int) floorOnlyRows, floorTests, wholeClass,
                new java.util.LinkedHashSet<>(rowHasImpactedTest.keySet()), unlocated);
    }

    /** {@code row<TAB>class} of the classes that have several lines and no test to leave out. */
    private static Set<String> wholeClasses(Set<String> lines, Set<String> helpers, Set<String> toSkip) {
        Map<String, Integer> tests = new TreeMap<>();
        for (String line : lines) {
            int hash = line.indexOf('#');
            // A unique id already stands for its class
            if (hash > line.indexOf('\t') && line.indexOf('\t') > 0 && !line.contains("\t[") && !helpers.contains(line)) {
                tests.merge(line.substring(0, hash), 1, Integer::sum);
            }
        }
        tests.values().removeIf(n -> n < 2);
        if (tests.isEmpty()) return Set.of();
        Set<String> partial = new HashSet<>();
        for (String tid : toSkip) {
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
            if (spec == null) return Set.of();
            // In newer Gradle versions a pattern for a class also runs its nested classes
            String cls = spec.className();
            for (int end = cls.length(); end > 0; end = cls.lastIndexOf('$', end - 1)) partial.add(cls.substring(0, end));
        }
        tests.keySet().removeIf(key -> partial.contains(key.substring(key.indexOf('\t') + 1)));
        return tests.keySet();
    }

    /**
     * Whether the test's name, or its part before the first {@code [} or {@code (} (which is
     * what the filter script keeps of a parameterized name), is a method of its class in the
     * given row.
     */
    private static boolean namesAMethod(
            Map<String, List<AxiomRunner.ClassLocation>> index, String row, AxiomRunner.TestSpec spec,
            Map<String, Set<String>> cache) {
        Set<String> declared = cache.computeIfAbsent(row + "\t" + spec.className(), k -> {
            Set<String> names = new HashSet<>();
            String current = spec.className();
            // Follow superclasses for as long as their class files are among the row's test classes
            for (int depth = 0; current != null && depth < 32; depth++) {
                Path classFile = null;
                for (AxiomRunner.ClassLocation loc : AxiomRunner.locateAll(index, current)) {
                    if (loc.moduleId().equals(row)) classFile = loc.classFile();
                }
                if (classFile == null) break;
                try {
                    org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(Files.readAllBytes(classFile));
                    cr.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public org.objectweb.asm.MethodVisitor visitMethod(
                                int access, String name, String descriptor, String signature, String[] exceptions) {
                            names.add(name);
                            return null;
                        }
                    }, org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_DEBUG);
                    String superName = cr.getSuperName();
                    current = superName == null ? null : superName.replace('/', '.');
                } catch (IOException | RuntimeException e) {
                    break;
                }
            }
            return names;
        });
        String name = spec.methodName();
        if (declared.contains(name)) return true;
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '[' || c == '(') return declared.contains(name.substring(0, i));
        }
        return false;
    }

    private static void runStage1(
            Path repo,
            Path goldenFile,
            String changedCsv,
            String diffFile,
            String baseRef,
            Path graphFile,
            Path planOut,
            Path gradleTasksOut,
            String exportTask,
            Path baselineManifest,
            Path reusedManifestOut,
            Path expectedJavaHome) throws IOException {
        long t0 = System.nanoTime();
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(repo, graphFile);

        Map<String, String> diffs = new LinkedHashMap<>();
        Set<String> dirtyWorkspaceFiles = new java.util.LinkedHashSet<>();
        boolean gitDiffFailed = false;
        if (!diffFile.isBlank() && Files.isRegularFile(Path.of(diffFile))) {
            parseUnifiedDiff(Files.readString(Path.of(diffFile), StandardCharsets.UTF_8), diffs);
        } else if (!baseRef.isBlank()) {
            String gitDiff = runGitCommand(repo, "diff", "--no-ext-diff", "-U3", baseRef);
            if (gitDiff == null) {
                gitDiffFailed = true;
            } else {
                parseUnifiedDiff(gitDiff, diffs);
            }
            String gitStatus = runGitCommand(repo, "status", "--porcelain=v1", "-uall");
            if (gitStatus != null) {
                for (String line : gitStatus.split("\n")) {
                    if (line.length() < 4) continue;
                    String xy = line.substring(0, 2);
                    String pathPart = line.substring(3).trim();
                    int arrow = pathPart.indexOf(" -> ");
                    if (arrow >= 0) {
                        String oldP = unquoteGitPath(pathPart.substring(0, arrow));
                        String newP = unquoteGitPath(pathPart.substring(arrow + 4));
                        dirtyWorkspaceFiles.add(oldP);
                        dirtyWorkspaceFiles.add(newP);
                        diffs.putIfAbsent(oldP, "deleted file mode 100644\n");
                        diffs.putIfAbsent(newP, "new file mode 100644\n");
                    } else {
                        String p = unquoteGitPath(pathPart);
                        dirtyWorkspaceFiles.add(p);
                        if ("??".equals(xy)) {
                            diffs.putIfAbsent(p, "new file mode 100644\n");
                        }
                    }
                }
            }
        } else if (!changedCsv.isBlank()) {
            for (String f : changedCsv.split(",")) {
                String trimmed = f.trim();
                if (!trimmed.isEmpty()) diffs.put(trimmed, "+        val bodyOnly = 1\n");
            }
        }

        // Only deserialize --golden when needed (either interactive stage1 without prep outputs,
        // or when a changed file might be classified as NO_OP_NON_CODE and must be checked against FILE:/RES:).
        boolean prepOnlyMode = baselineManifest != null || gradleTasksOut != null || reusedManifestOut != null;
        boolean needsGoldenForNonCode = false;
        if (prepOnlyMode) {
            for (String rel : diffs.keySet()) {
                if (Stage1Selector.mightBeNonCodeFile(rel)) {
                    needsGoldenForNonCode = true;
                    break;
                }
            }
        }
        AxiomBinaryStore.IndexedStore indexedGolden = null;
        GoldenStore golden = null;
        if (goldenFile != null && Files.isRegularFile(goldenFile) && (!prepOnlyMode || needsGoldenForNonCode)) {
            if (goldenFile.toString().endsWith(".axb")) {
                indexedGolden = AxiomBinaryStore.readIndexed(goldenFile);
            } else {
                golden = readGolden(goldenFile);
            }
        }

        Stage1Selector.Stage1Plan plan = indexedGolden != null
                ? Stage1Selector.planIndexed(repo, graph, indexedGolden, diffs)
                : Stage1Selector.plan(repo, graph, golden, diffs);
        if (gitDiffFailed) {
            List<String> fb = new ArrayList<>(plan.fallbackReasons());
            fb.add("git diff against --base " + baseRef + " failed");
            plan = new Stage1Selector.Stage1Plan(
                    plan.classifications(),
                    graph.modules().keySet(),
                    Set.of(),
                    graph.composites(),
                    Set.of(),
                    plan.candidateTests(),
                    plan.moduleInclusionReasons(),
                    true,
                    Collections.unmodifiableList(fb));
        }

        ManifestReusePlanner.PreparationPlan prep = (baselineManifest != null || reusedManifestOut != null)
                ? ManifestReusePlanner.planWithBaseline(
                        repo, graph, plan, baselineManifest, exportTask, expectedJavaHome, dirtyWorkspaceFiles)
                : ManifestReusePlanner.planWithoutBaseline(graph, plan, exportTask);

        if (planOut != null) {
            prep.writePlanJson(planOut);
        }
        if (gradleTasksOut != null) {
            prep.writeGradleTasks(gradleTasksOut);
        }
        if (reusedManifestOut != null) {
            prep.writeSeededManifest(reusedManifestOut);
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom] Stage-1 pre-compile plan in %d ms (mode=%s, validation=%d ms)%n",
                elapsedMs, prep.fallbackToFull() ? "full" : "scoped", prep.validationMs());
        System.out.printf("  Composites    : %d total | COMPILE=%d %s | SKIP=%d %s%n",
                graph.composites().size(),
                plan.compositesToCompile().size(), plan.compositesToCompile(),
                plan.compositesSkipped().size(), plan.compositesSkipped());
        System.out.printf("  Modules       : %d total | PREPARE=%d %s | REUSE=%d %s%n",
                graph.modules().size(),
                prep.modulesToPrepare().size(), prep.modulesToPrepare(),
                prep.modulesReused().size(), prep.modulesReused());
        if (prep.fallbackToFull()) {
            System.out.printf("  Fallback      : %s%n", prep.fallbackReasons());
        } else if (baselineManifest != null) {
            System.out.printf("  Baseline rows : %d verified reused of %d total (expanded=%d)%n",
                    prep.reusedRows().size(), prep.totalBaselineRows(), prep.expandedModuleReasons().size());
        }
        System.out.printf("  Gradle tasks  : %d %s%n", prep.gradleTasks().size(), prep.gradleTasks());
        for (Stage1Selector.FileClassification fc : plan.classifications()) {
            System.out.printf("  File %-60s -> %-24s (module=%s)%n", fc.relPath(), fc.kind(), fc.moduleId());
        }
        if (!plan.candidateTests().isEmpty()) {
            System.out.printf("  Candidate tests from Golden Index: %d%n", plan.candidateTests().size());
        }
    }

    private static void parseUnifiedDiff(String raw, Map<String, String> diffs) {
        String curA = null;
        String curB = null;
        StringBuilder curBuf = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.startsWith("diff --git ")) {
                flushDiffEntry(diffs, curA, curB, curBuf);
                curBuf.setLength(0);
                String[] parts = line.split(" ");
                curA = parts.length >= 3 && parts[2].startsWith("a/") ? unquoteGitPath(parts[2].substring(2)) : null;
                curB = parts.length >= 4 && parts[3].startsWith("b/") ? unquoteGitPath(parts[3].substring(2)) : null;
            } else {
                curBuf.append(line).append('\n');
            }
        }
        flushDiffEntry(diffs, curA, curB, curBuf);
    }

    private static void flushDiffEntry(Map<String, String> diffs, String aPath, String bPath, StringBuilder buf) {
        if (aPath == null && bPath == null) return;
        String text = buf.toString();
        if (aPath != null && bPath != null && !aPath.equals(bPath)) {
            diffs.put(aPath, "deleted file mode 100644\n" + text);
            diffs.put(bPath, "new file mode 100644\n" + text);
        } else {
            String target = bPath != null ? bPath : aPath;
            diffs.put(target, text);
        }
    }

    private static String unquoteGitPath(String p) {
        if (p.length() >= 2 && p.startsWith("\"") && p.endsWith("\"")) {
            return p.substring(1, p.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return p;
    }

    private static String runGitCommand(Path repo, String... args) {
        List<String> cmd = new ArrayList<>(args.length + 3);
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toAbsolutePath().toString());
        Collections.addAll(cmd, args);
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            byte[] out = p.getInputStream().readAllBytes();
            int code = p.waitFor();
            return code == 0 ? new String(out, StandardCharsets.UTF_8) : null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void runGraph(Path repo, String target) throws IOException {
        long t0 = System.nanoTime();
        BytecodeSymbolGraph.Graph g = BytecodeSymbolGraph.buildFromRepo(repo, target);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom] Bytecode symbol graph built in %d ms: %d inline functions tracked, %d const vals, %d $default bridges, %d referenced classes%n",
                ms, g.inlineCallers().size(), g.constVals().size(), g.defaultBridges().size(), g.reverseClassRefs().size());
    }

    /**
     * Sizes the forked worker pool from {@code --threads} / {@code --max-workers} /
     * {@code --worker-heap} / {@code --heavy-heap} / {@code --memory-reserve} (each optional)
     * and the memory available right now, never more than {@code budgetBytes}
     * ({@code --memory-budget}, -1 for none), applies the result, and returns the worker count.
     */
    private static int resolveThreads(Map<String, String> flags, long budgetBytes) {
        Integer threads = flags.containsKey("threads") ? parseThreads(flags.get("threads")) : null;
        String heap = flags.containsKey("worker-heap") ? flags.get("worker-heap") : System.getProperty("axiom.worker.xmx");
        String heavy = flags.containsKey("heavy-heap") ? flags.get("heavy-heap") : System.getProperty("axiom.worker.heavy.xmx");
        long measured = AxiomRunner.availableMemoryBytes();
        long available = budgetedAvailable(measured, budgetBytes);
        String budgetNote = "";
        if (budgetBytes > 0L) {
            double gib = 1024.0 * 1024.0 * 1024.0;
            String against = measured <= 0L ? " (available memory unknown)"
                    : measured > budgetBytes ? String.format(java.util.Locale.ROOT, " caps %.1f GiB available", measured / gib)
                    : " (not binding: less is available)";
            budgetNote = String.format(java.util.Locale.ROOT, "; --memory-budget %.1f GiB%s", budgetBytes / gib, against);
        }
        long reserve = -1L;
        if (flags.containsKey("memory-reserve")) {
            reserve = AxiomRunner.parseMemorySize(flags.get("memory-reserve"));
            if (reserve < 0L) {
                throw new IllegalArgumentException("--memory-reserve expects a size such as 4g or 512m, got: " + flags.get("memory-reserve"));
            }
        } else if (available > 0L && Files.isDirectory(Path.of("/proc/self"))) {
            // Daemons of the build that just ran are still alive and may grow: leave them room.
            // Without /proc (macOS) what they hold is unknown and counts as 0, so there is no need to look
            List<AxiomRunner.BuildDaemon> daemons = AxiomRunner.findBuildDaemons();
            long growth = AxiomRunner.daemonGrowthBytes(daemons);
            if (growth > 0L) {
                double gib = 1024.0 * 1024.0 * 1024.0;
                reserve = AxiomRunner.reserveWithDaemons(available, growth);
                System.out.printf(
                        "[axiom-runner] %d Gradle/Kotlin daemon(s) are alive and may grow by up to %.1f GiB: %.1f GiB is kept"
                                + " free instead of %.1f GiB. Stopping them first (./gradlew --stop) leaves more memory for workers.%n",
                        daemons.size(), growth / gib, reserve / gib, AxiomRunner.defaultMemoryReserve(available) / gib);
            }
        }
        int cpus = Runtime.getRuntime().availableProcessors();
        // A cap, unlike --threads: memory may still give fewer workers
        String maxWorkers = flags.containsKey("max-workers") ? flags.get("max-workers") : System.getenv("AXIOM_MAX_WORKERS");
        int cap = cpus;
        if (maxWorkers != null && !maxWorkers.isBlank()) {
            try {
                cap = Math.max(1, Math.min(cpus, Integer.parseInt(maxWorkers.trim())));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--max-workers (or AXIOM_MAX_WORKERS) expects a number, got: " + maxWorkers);
            }
        }
        AxiomRunner.WorkerSizing sizing = AxiomRunner.sizeWorkers(cap, available, threads, heap, reserve, heavy);
        System.setProperty("axiom.worker.xmx", sizing.heap());
        System.setProperty("axiom.worker.heavy.xmx", sizing.heavyHeap());
        if (sizing.budgetBytes() > 0L) {
            System.setProperty("axiom.worker.budget.bytes", Long.toString(sizing.budgetBytes()));
            System.setProperty("axiom.worker.reserve.bytes", Long.toString(Math.max(0L, available - sizing.budgetBytes())));
        }
        System.out.printf("[axiom-runner] Up to %d workers x -Xmx%s (%d CPUs%s; %s%s; classes that need more get -Xmx%s)%n",
                sizing.workers(), sizing.heap(), cpus, cap < cpus ? ", capped at " + cap + " workers" : "",
                sizing.reason(), budgetNote, sizing.heavyHeap());
        return sizing.workers();
    }

    private static AxiomRunner.RunSummary runDirect(
            Path manifest, String testsArg, Path goldenFile, int threads, AxiomRunner.Lane lane, Path metricsOut) throws Exception {
        List<String> testIds = AxiomRunner.parseTestsArg(testsArg);
        // Numbers of an earlier run must not pass for this one's if it ends without writing any
        if (metricsOut != null) Files.deleteIfExists(metricsOut);
        AxiomRunner.RunSummary s;
        long lowestBytes;
        long startBytes;
        // OOM counters before and after: a run whose workers (or the whole job) die for memory says so
        AxiomRunner.CgroupMemory cgroupAtStart = AxiomRunner.cgroupMemory();
        AxiomRunner.CgroupMemory cgroupAtEnd = null;
        try (AxiomRunner.MemoryWatch watch = new AxiomRunner.MemoryWatch()) {
            s = AxiomRunner.run(manifest, testIds, goldenFile, threads);
            lowestBytes = watch.lowestBytes();
            startBytes = watch.startBytes();
        } finally {
            cgroupAtEnd = AxiomRunner.cgroupMemory();
            String cgroupLine = AxiomRunner.describeCgroupMemory(cgroupAtStart, cgroupAtEnd);
            if (cgroupLine != null) {
                if (cgroupLine.startsWith("WARNING")) System.err.println("[axiom-runner] " + cgroupLine);
                else System.out.println("[axiom-runner] " + cgroupLine);
            }
        }
        System.out.printf("[axiom-runner] %d tests executed (%d passed, %d failed)%s | setup=%d ms | exec=%d ms | total=%d ms (threads=%d)%n",
                s.passed() + s.failed(), s.passed(), s.failed(), s.skipped() > 0 ? ", " + s.skipped() + " skipped" : "",
                s.setupMs(), s.execMs(), s.totalMs(), threads);
        if (s.reconciliation() != null && s.reconciliation().requested() > 0) {
            // Squares the ids asked for with what ran: a test that does not show up above is listed here
            System.out.println("[axiom-runner] " + s.reconciliation().describe());
        }
        if (s.timeline() != null) {
            System.out.println("[axiom-runner] Timeline: " + s.timeline().describe());
        }
        if (metricsOut != null) {
            if (metricsOut.toAbsolutePath().getParent() != null) Files.createDirectories(metricsOut.toAbsolutePath().getParent());
            Files.write(metricsOut, runMetrics(s, lane, threads, startBytes, lowestBytes, cgroupAtStart, cgroupAtEnd), StandardCharsets.UTF_8);
        }
        if (lowestBytes > 0L) {
            // Page cache is not counted as used: it is given back before anything is killed
            double gib = 1024.0 * 1024.0 * 1024.0;
            System.out.printf("[axiom-runner] Memory: %.1f GiB available at the start, never less than %.1f GiB during the run%n",
                    startBytes / gib, lowestBytes / gib);
        }
        printNotes(s.notes(), System.out, System.err);
        for (String f : s.failures()) {
            System.err.println("  FAIL: " + f);
        }
        return s;
    }

    /** First line of a {@code run --metrics-out} file; the lines after it are {@code key=value}. */
    public static final String RUN_METRICS_HEADER = "axiom-run-metrics 1";

    /**
     * What {@code run --metrics-out} writes: the numbers of one run, one {@code key=value} per
     * line, for comparing schedules and settings (one job or two lanes, worker counts). Times are
     * milliseconds since the run started and sizes are bytes; a value that is not known is left
     * out, and -1 for a time means it did not happen. {@code heavyClass} repeats per heavy class.
     */
    public static List<String> runMetrics(
            AxiomRunner.RunSummary s, AxiomRunner.Lane lane, int threads, long memoryStartBytes, long memoryLowestBytes,
            AxiomRunner.CgroupMemory cgroupAtStart, AxiomRunner.CgroupMemory cgroupAtEnd) {
        List<String> out = new ArrayList<>();
        out.add(RUN_METRICS_HEADER);
        out.add("lane=" + lane.label());
        out.add("threads=" + threads);
        out.add("requested=" + s.totalRequested());
        out.add("passed=" + s.passed());
        out.add("failed=" + s.failed());
        out.add("skipped=" + s.skipped());
        Reconciliation.Report r = s.reconciliation();
        if (r != null) {
            // ids.<outcome>: requested lines per outcome; they add up to requested
            for (Map.Entry<String, Integer> c : r.counts().entrySet()) out.add("ids." + c.getKey() + "=" + c.getValue());
            out.add("invocations=" + r.invocations());
        }
        out.add("setupMs=" + s.setupMs());
        out.add("execMs=" + s.execMs());
        out.add("totalMs=" + s.totalMs());
        dev.axiom.runner.RunTimeline.Snapshot t = s.timeline();
        if (t != null) {
            out.add("firstFailureMs=" + t.firstFailureMs());
            out.add("normalDoneMs=" + t.normalDoneMs());
            out.add("heavyDoneMs=" + t.heavyDoneMs());
            out.add("normalJvms=" + t.normalJvms());
            out.add("heavyJvms=" + t.heavyJvms());
            out.add("jvmAliveMs=" + t.jvmAliveMs());
            if (t.jvmCpuMs() >= 0L) out.add("jvmCpuMs=" + t.jvmCpuMs());
        }
        if (memoryStartBytes > 0L) out.add("memoryStartBytes=" + memoryStartBytes);
        if (memoryLowestBytes > 0L) out.add("memoryLowestBytes=" + memoryLowestBytes);
        if (cgroupAtEnd != null) {
            out.add("cgroup=" + cgroupAtEnd.version());
            if (cgroupAtEnd.limitBytes() > 0L) out.add("cgroupLimitBytes=" + cgroupAtEnd.limitBytes());
            if (cgroupAtEnd.peakBytes() > 0L) out.add("cgroupPeakBytes=" + cgroupAtEnd.peakBytes());
            if (cgroupAtStart != null && cgroupAtStart.peakBytes() > 0L) out.add("cgroupPeakBeforeBytes=" + cgroupAtStart.peakBytes());
            if (cgroupAtStart != null && cgroupAtStart.oomKills() >= 0L && cgroupAtEnd.oomKills() >= 0L) {
                out.add("oomKills=" + Math.max(0L, cgroupAtEnd.oomKills() - cgroupAtStart.oomKills()));
            }
        }
        for (String note : s.notes()) {
            if (note.startsWith(AxiomRunner.HEAVY_CLASS_NOTE)) {
                out.add("heavyClass=" + note.substring(AxiomRunner.HEAVY_CLASS_NOTE.length()).replace('\n', ' '));
            }
        }
        return out;
    }

    private static void runPack(Path goldenAxg, Path outAxb) throws IOException {
        long t0 = System.nanoTime();
        GoldenStore store = readGolden(goldenAxg);
        AxiomBinaryStore.writeBinary(outAxb, store);
        long writeMs = (System.nanoTime() - t0) / 1_000_000L;

        long t1 = System.nanoTime();
        AxiomBinaryStore.IndexedStore loaded = AxiomBinaryStore.readBinary(outAxb);
        long loadMs = (System.nanoTime() - t1) / 1_000_000L;

        long t2 = System.nanoTime();
        Set<String> sampleHit = loaded.selectImpactedTests(Set.of(
                loaded.atomKeys.length > 0 ? loaded.atomKeys[0] : ""));
        long queryUs = (System.nanoTime() - t2) / 1_000L;

        long textBytes = Files.size(goldenAxg);
        long binBytes = Files.size(outAxb);
        double ratio = binBytes == 0 ? 0.0 : (double) textBytes / binBytes;
        System.out.printf("[axiom-store] Packed %s (%.2f MB) -> %s (%.2f MB) | %.1fx compression | write=%d ms | load=%d ms | query=%d us (%d atoms, %d tests, sampleHits=%d)%n",
                goldenAxg.getFileName(), textBytes / (1024.0 * 1024.0),
                outAxb.getFileName(), binBytes / (1024.0 * 1024.0),
                ratio, writeMs, loadMs, queryUs, loaded.atomKeys.length, loaded.testIds.length, sampleHit.size());
    }

    private static void runReplay(Path repo, Path goldenFile, int commits, Path graphFile) throws Exception {
        GoldenStore golden = null;
        if (goldenFile != null && Files.isRegularFile(goldenFile)) {
            golden = goldenFile.toString().endsWith(".axb")
                    ? AxiomBinaryStore.readBinary(goldenFile).toGoldenStore()
                    : readGolden(goldenFile);
        }
        CommitReplayOracle.ReplayReport rep = CommitReplayOracle.replayStage1History(repo, golden, commits, graphFile);
        System.out.printf("[axiom-replay] Replayed %d real commits in %d ms | zero-compile=%d (%.1f%%) | <=1 module=%d (%.1f%%) | avg module skip=%.1f%% | avg test skip on %d code commits=%.1f%%%n",
                rep.commitsReplayed(),
                rep.elapsedMs(),
                rep.zeroCompileCommits(), 100.0 * rep.zeroCompileCommits() / Math.max(1, rep.commitsReplayed()),
                rep.singleModuleCommits(), 100.0 * rep.singleModuleCommits() / Math.max(1, rep.commitsReplayed()),
                rep.avgModuleSkipPct(),
                rep.codeCommitsAnalyzed(),
                rep.avgCodeCommitTestSkipPct());
        int shown = 0;
        for (CommitReplayOracle.CommitStats c : rep.commits()) {
            if (shown++ < 15) {
                System.out.printf("  %s | files=%2d | compile=%2d/%2d | candidates=%4d | %-23s | %s%n",
                        c.sha(), c.filesChanged(), c.modulesCompiled(), c.totalModules(),
                        c.candidateTests(), c.primaryKind(),
                        c.subject().length() > 55 ? c.subject().substring(0, 52) + "..." : c.subject());
            }
        }
    }

    private static void runMergeCheck(Path goldenFile, String attestationsCsv, Map<String, String> flags) throws IOException {
        long t0 = System.nanoTime();
        var trusted = dev.axiom.merge.TrustedBatch.load(Path.of(require(flags, "trusted-batch")),
                require(flags, "repo-id"), require(flags, "suite"), require(flags, "main-commit"),
                goldenFile, attestationsCsv);
        GoldenStore golden = readGolden(goldenFile);
        var batch = trusted.prs();
        var driftByBase = trusted.drift();
        MergeQueueVerifier.MergeCheckResult res = MergeQueueVerifier.verifyBatch(golden, driftByBase, batch);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom-mq] MERGE_VERIFIED %d PRs in %d ms | disjoint=%s | REUSED=%d | MUST_RUN=%d%n",
                batch.size(), ms, res.disjoint(), res.testsReusedFromPrProofs().size(), res.testsToRunInMergeGroup().size());
        for (String t : res.testsToRunInMergeGroup()) {
            System.out.println("  -> MERGE_RUN " + t + " " + res.conflictReasons().getOrDefault(t, List.of()));
        }
        if (flags.containsKey("reused-out")) {
            Set<String> reused = new TreeSet<>(res.testsReusedFromPrProofs());
            reused.removeIf(id -> id.indexOf('\n') >= 0 || id.indexOf('\r') >= 0); // the file has one id per line
            int proven = reused.size();
            keepSameCodeAsOnPr(Path.of(require(flags, "repo")), flags, golden, batch, reused);
            if (reused.size() < proven) {
                System.out.printf("[axiom-mq] %d test(s) run again: the merged classes differ from what their pull request tested%n",
                        proven - reused.size());
            }
            Files.writeString(Path.of(flags.get("reused-out")), reused.isEmpty() ? "" : String.join("\n", reused) + "\n");
        }
    }

    /**
     * Keeps in {@code reused} the tests whose code is, in the compiled merge, what it was on their PR. The compiler
     * copies constants and inline functions into their callers, so one PR can change a method that only the other
     * PR has, and no recorded atom overlaps.
     */
    private static void keepSameCodeAsOnPr(Path repo, Map<String, String> flags, GoldenStore golden,
            List<MergeQueueVerifier.PrAttestation> batch, Set<String> reused) throws IOException {
        if (reused.isEmpty()) return;
        var rows = flags.containsKey("manifest") ? AxiomRunner.readManifest(Path.of(flags.get("manifest")))
                : Map.<String, AxiomRunner.ModuleClasspath>of();
        Map<String, String> merged = AxiomCanonicalHasher.hashRepositoryWithStats(repo, flags.get("target"),
                rows.isEmpty() ? null : TaskEnvironments.prepareManifestContext(repo, rows).coveredClassDirs()).atoms();
        Set<String> same = new HashSet<>();
        for (var pr : batch) {
            for (String id : pr.passedTests()) {
                if (!reused.contains(id) || same.contains(id)) continue;
                var before = golden.tests.get(id);
                Set<String> ran = new HashSet<>(before == null ? List.of() : before.atoms());
                ran.addAll(pr.evidence().get(id).extraAtoms());
                // Environments and lookups are compared as changes: the hasher of the classes does not know them
                ran.removeIf(atom -> TaskEnvironments.isTaskEnvironmentAtom(atom) || DynamicAtoms.isDynamic(atom));
                if (ran.stream().allMatch(atom -> java.util.Objects.equals(merged.get(atom),
                        pr.deltaAtoms().contains(atom) ? pr.deltaHashes().get(atom) : golden.atoms.get(atom)))) {
                    same.add(id);
                }
            }
        }
        reused.retainAll(same);
    }

    public static void runDelta(Path baseFile, Path headFile, String baseSha, String headSha, Path outAxd)
            throws IOException {
        long t0 = System.nanoTime();
        GoldenStore base = readGolden(baseFile);
        GoldenStore head = readGolden(headFile);
        AxiomBinaryStore.CommitDelta delta = AxiomBinaryStore.computeDelta(baseSha, headSha, base, head);
        AxiomBinaryStore.writeDelta(outAxd, delta);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf(
                "[axiom-delta] Wrote %s (%d bytes) in %d ms | upsertedAtoms=%d | removedAtoms=%d | updatedTests=%d%n",
                outAxd, Files.size(outAxd), ms,
                delta.upsertedAtoms().size(), delta.removedAtoms().size(), delta.updatedTests().size());
    }

    public static void runApplyDelta(Path baseFile, String deltasCsv, Path outAxb) throws IOException {
        long t0 = System.nanoTime();
        GoldenStore current = readGolden(baseFile);
        int applied = 0;
        for (String p : deltasCsv.split(",")) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) continue;
            AxiomBinaryStore.CommitDelta delta = AxiomBinaryStore.readDelta(Path.of(trimmed));
            current = AxiomBinaryStore.applyDelta(current, delta);
            applied++;
        }
        AxiomBinaryStore.writeBinary(outAxb, current);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom-delta] Applied %d delta(s) in %d ms -> %s (%d atoms, %d tests)%n",
                applied, ms, outAxb, current.atoms().size(), current.tests().size());
    }

    public static MergeQueueVerifier.PrAttestation runAttest(
            Path repo,
            Path goldenFile,
            Path witnessDir,
            String prId,
            String baseCommit,
            String target,
            Path outAxp) throws IOException {
        return runAttest(repo, goldenFile, witnessDir, prId, baseCommit, target, outAxp, null);
    }

    public static MergeQueueVerifier.PrAttestation runAttest(
            Path repo,
            Path goldenFile,
            Path witnessDir,
            String prId,
            String baseCommit,
            String target,
            Path outAxp,
            Path manifestFile) throws IOException {
        return runAttest(repo, goldenFile, witnessDir, prId, baseCommit, target, outAxp, manifestFile, null, null, null);
    }

    private static MergeQueueVerifier.PrAttestation runAttest(Path repo, Path goldenFile, Path witnessDir,
            String prId, String baseCommit, String target, Path outAxp, Path manifestFile, String headCommit,
            String repoId, String suite)
            throws IOException {
        long t0 = System.nanoTime();
        GoldenStore golden = readGolden(goldenFile);
        boolean goldenHasTasks = TaskEnvironments.hasTaskAtoms(golden.atoms);
        Map<String, AxiomRunner.ModuleClasspath> rows =
                manifestFile != null && Files.isRegularFile(manifestFile)
                        ? AxiomRunner.readManifest(manifestFile) : Map.of();
        SelectionResult sel = computeSelection(repo, goldenFile, target, rows);
        if (headCommit != null && goldenHasTasks && rows.isEmpty()) {
            throw new IOException("Task-aware attestation requires a current manifest");
        }
        // The witnesses as `axiom snapshot` would store them, so that they compare with the golden ones
        TaskEnvironments.ManifestContext manifestCtx = rows.isEmpty() ? null : TaskEnvironments.prepareManifestContext(repo, rows);
        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(
                repo, target, manifestCtx != null ? manifestCtx.coveredClassDirs() : null);
        Map<String, String> headAtoms = stats.atoms();
        Map<String, Boolean> jarsWithOwnClasses = new java.util.concurrent.ConcurrentHashMap<>();
        WitnessSet actualSet = settleWitnesses(witnessDir, new DynamicAtoms.RepoIndex(repo, stats, manifestCtx != null),
                file -> manifestCtx != null && externalJarsHoldNoneOf(file, headAtoms, jarsWithOwnClasses),
                manifestCtx != null ? new AbsentResources(manifestCtx, rows) : null, headCommit != null, null);
        if (headCommit != null && actualSet.records().values().stream().anyMatch(r -> !r.passed())) {
            throw new IOException("Cannot attest a failed or incomplete test run");
        }
        TaskEnvironments.Attribution attr = !rows.isEmpty()
                ? TaskEnvironments.computeAttribution(repo, rows)
                : null;
        Map<String, String> dirAndTaskToAtom = attr != null ? attr.dirAndTaskToAtom() : Map.of();
        Map<String, List<AxiomRunner.ClassLocation>> currentMembershipIndex = !rows.isEmpty()
                ? AxiomRunner.indexTestClassRowsForMembership(rows)
                : Map.of();

        Set<String> newTests = new TreeSet<>();
        Map<String, Set<String>> requiredTasksByTest = new HashMap<>();
        // First: require per-task passing evidence for EVERY raw changed TASK:/TASK_RES: atom
        // intersecting a golden witness — even when selection narrowed that TASK: atom — so an
        // untagged pass or a pass from another task can never vouch for a narrowed task in merge-check.
        if (goldenHasTasks && !sel.changedAtoms().isEmpty()) {
            Set<String> rawChanged = new HashSet<>(sel.changedAtoms());
            for (WitnessRecord gRec : golden.tests.values()) {
                for (String a : gRec.atoms) {
                    if (!rawChanged.contains(a)) continue;
                    if (TaskEnvironments.isTaskAtom(a)) {
                        requiredTasksByTest.computeIfAbsent(gRec.testId, k -> new HashSet<>()).add(a);
                    } else if (a.startsWith(TaskEnvironments.TASK_RES_PREFIX)) {
                        requiredTasksByTest.computeIfAbsent(gRec.testId, k -> new HashSet<>())
                                .add(TaskEnvironments.TASK_PREFIX + a.substring(TaskEnvironments.TASK_RES_PREFIX.length()));
                    }
                }
            }
        }
        for (Map.Entry<String, List<String>> e : sel.reasons().entrySet()) {
            String tid = e.getKey();
            Set<String> required = requiredTasksByTest.computeIfAbsent(tid, k -> new HashSet<>());
            boolean hasNonTaskReason = false;
            for (String r : e.getValue()) {
                if ("NEW_TEST".equals(r) || "MODIFIED_UNWITNESSED_TEST".equals(r)) {
                    newTests.add(tid);
                    hasNonTaskReason = true;
                } else if (r.startsWith("NEW_TASK_MEMBER:")) {
                    newTests.add(tid);
                    required.add(r.substring("NEW_TASK_MEMBER:".length()));
                } else if (TaskEnvironments.isTaskAtom(r)) {
                    required.add(r);
                } else if (r.startsWith(TaskEnvironments.TASK_RES_PREFIX)) {
                    required.add(TaskEnvironments.TASK_PREFIX + r.substring(TaskEnvironments.TASK_RES_PREFIX.length()));
                } else {
                    hasNonTaskReason = true;
                }
            }
            if (hasNonTaskReason && goldenHasTasks) {
                WitnessRecord gRec = golden.tests.get(tid);
                if (gRec != null) {
                    for (String a : gRec.atoms) {
                        if (TaskEnvironments.isTaskAtom(a)) required.add(a);
                    }
                }
                if (attr != null) {
                    AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(tid, 1_000L);
                    if (spec != null) {
                        for (AxiomRunner.ClassLocation loc :
                                currentMembershipIndex.getOrDefault(spec.className(), List.of())) {
                            String ta = attr.rowKeyToAtom().get(loc.moduleId());
                            if (ta != null) required.add(ta);
                        }
                    }
                }
            }
            if (required.isEmpty()) {
                requiredTasksByTest.remove(tid);
            }
        }

        Set<String> passed = new TreeSet<>();
        for (WitnessRecord rec : actualSet.records().values()) {
            if (!rec.passed()) continue;
            Set<String> requiredTasks = requiredTasksByTest.get(rec.testId());
            if (requiredTasks != null && !requiredTasks.isEmpty()) {
                // In task-aware mode, require explicit per-task tagged passing evidence for EVERY
                // affected task — untagged witnesses or passes from another task cannot vouch for it.
                if (dirAndTaskToAtom.isEmpty()) continue;
                Set<String> actualRecorded = actualSet.testTasks().get(rec.testId());
                if (actualRecorded == null || actualRecorded.isEmpty()) continue;
                Set<String> actualTaskAtoms = new HashSet<>();
                for (String dt : actualRecorded) {
                    String ta = dirAndTaskToAtom.get(dt);
                    if (ta != null) actualTaskAtoms.add(ta);
                }
                if (!actualTaskAtoms.containsAll(requiredTasks)) {
                    continue;
                }
            }
            passed.add(rec.testId());
        }
        // A change can make a test reach code its golden witness lacks. Another PR or main may change that code.
        Map<String, WitnessRecord> ran = withCreatedCode(actualSet.records(), stats.enclosures(), headAtoms);
        Map<String, MergeQueueVerifier.Evidence> evidence = new TreeMap<>();
        for (String id : passed) {
            WitnessRecord before = golden.tests.get(id);
            Set<String> extra = new TreeSet<>(ran.get(id).atoms());
            if (before != null) before.atoms().forEach(extra::remove);
            evidence.put(id, new MergeQueueVerifier.Evidence(MergeQueueVerifier.witnessDigest(before), extra));
            // No other PR can report a change to a file that only this one looks up, or to what a test did unseen
            if (!ran.get(id).sealed() || extra.stream().anyMatch(DynamicAtoms::isDynamic)) newTests.add(id);
        }
        Map<String, String> deltaHashes = new HashMap<>();
        for (String atom : sel.changedAtoms()) {
            if (headAtoms.containsKey(atom)) deltaHashes.put(atom, headAtoms.get(atom));
        }
        var att = new MergeQueueVerifier.PrAttestation(prId, baseCommit, sel.changedAtoms(), passed, newTests,
                headCommit == null ? "unbound" : headCommit, repoId == null ? "unbound" : repoId,
                suite == null ? "unbound" : suite, dev.axiom.merge.TrustedBatch.digest(goldenFile), evidence, deltaHashes);
        MergeQueueVerifier.writeAttestation(outAxp, att);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom-attest] Wrote %s in %d ms | pr=%s | deltaAtoms=%d | passedTests=%d | newTests=%d%n",
                outAxp, ms, prId, att.deltaAtoms().size(), att.passedTests().size(), att.addedOrModifiedTests().size());
        return att;
    }

    public static ApksimBridge.ApksimSelection runApksimSelect(
            Path repo, Path goldenFile, Path apksimDepsFile, String target, Path outFile) throws IOException {
        return runApksimSelect(repo, goldenFile, apksimDepsFile, target, outFile, false, null);
    }

    public static ApksimBridge.ApksimSelection runApksimSelect(
            Path repo,
            Path goldenFile,
            Path apksimDepsFile,
            String target,
            Path outFile,
            boolean strictBuildFiles,
            Path diffFile) throws IOException {
        Map<String, String> flags = new LinkedHashMap<>();
        flags.put("repo", repo.toString());
        flags.put("golden", goldenFile.toString());
        flags.put("deps", apksimDepsFile.toString());
        if (target != null) flags.put("target", target);
        if (outFile != null) flags.put("out", outFile.toString());
        if (strictBuildFiles) flags.put("strict-build-files", "true");
        if (diffFile != null) flags.put("diff-file", diffFile.toString());
        return ApksimCli.select(flags);
    }

    private static int runVerify(
            Path repo, Path goldenFile, Path actualWitnessDir, String target, Path manifestFile, Path reportOut)
            throws IOException {
        // The report of an earlier run must not pass for this one's
        if (reportOut != null) Files.deleteIfExists(reportOut);
        if (!Files.exists(actualWitnessDir)) {
            System.err.println("[axiom] ERROR: --actual-witness-dir " + actualWitnessDir + " does not exist.");
            return 1;
        }
        GoldenStore golden = readGolden(goldenFile);
        boolean goldenHasTasks = TaskEnvironments.hasTaskAtoms(golden.atoms);
        Map<String, AxiomRunner.ModuleClasspath> rows =
                manifestFile != null && Files.isRegularFile(manifestFile)
                        ? AxiomRunner.readManifest(manifestFile) : Map.of();
        // An uncaptured task has no results: its skipped tests are reported as missing below
        CaptureInventory.checkTasks(actualWitnessDir, rows);
        if (goldenHasTasks && rows.isEmpty()) {
            System.err.println(
                    "[axiom] ERROR: golden store tracks task environments (TASK: atoms), so `axiomatic verify` requires a "
                            + "valid --manifest <classpaths.tsv>; refusing to verify without it.");
            return 1;
        }
        SelectionResult res = computeSelection(repo, goldenFile, target, rows);
        Map<String, String> dirAndTaskToAtom = goldenHasTasks
                ? TaskEnvironments.computeAttribution(repo, rows).dirAndTaskToAtom()
                : Map.of();

        // Verification needs outcomes by testId AND by (taskAtomKey, testId) when task metadata is present.
        Map<String, Boolean> outcomes = new HashMap<>();
        Map<String, Map<String, Boolean>> outcomesByTask = new HashMap<>();
        int malformedLines = 0;
        Map<String, String> failedClasses = new TreeMap<>();
        Set<String> flaky = new TreeSet<>();
        for (Path file : witnessFiles(actualWitnessDir)) {
            var inventory = CaptureInventory.open(file);
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    Map<String, Object> obj = parseJsonObject(trimmed);
                    if (obj == null) {
                        String fallbackId = extractBestEffortTestId(trimmed);
                        if (fallbackId != null) {
                            outcomes.merge(fallbackId, false, Boolean::logicalAnd);
                        } else {
                            malformedLines++;
                            System.err.println("[axiom] Malformed witness line in " + file);
                        }
                        continue;
                    }
                    inventory.record(obj, true);
                    Object testVal = obj.get("test");
                    if (!(testVal instanceof String id) || id.isEmpty()) {
                        malformedLines++;
                        System.err.println("[axiom] Witness line missing valid \"test\" field in " + file);
                        continue;
                    }
                    boolean passed = Boolean.TRUE.equals(obj.get("passed"));
                    // A passing retry must never hide a failure, even across files.
                    outcomes.merge(id, passed, Boolean::logicalAnd);
                    String taskDir = obj.get("task_dir") instanceof String s ? s : null;
                    String taskName = obj.get("task_name") instanceof String s ? s : null;
                    if (taskDir != null && !taskDir.isBlank() && taskName != null && !taskName.isBlank()) {
                        String taskAtom = dirAndTaskToAtom.get(TaskEnvironments.dirAndTaskKey(Path.of(taskDir), taskName));
                        if (taskAtom != null) {
                            outcomesByTask.computeIfAbsent(id, k -> new HashMap<>())
                                    .merge(taskAtom, passed, Boolean::logicalAnd);
                        }
                    }
                }
            }
            var results = inventory.finish();
            for (String id : results.failedTests()) {
                outcomes.put(id, false);
                outcomesByTask.getOrDefault(id, new HashMap<>()).replaceAll((t, p) -> false);
            }
            failedClasses.putAll(results.failedClasses());
            if (reportOut != null) flaky.addAll(inventory.passedOnRetry());
        }
        if (outcomes.isEmpty() && failedClasses.isEmpty()) {
            System.err.println("[axiom] ERROR: no recorded tests in " + actualWitnessDir
                    + ". Run the full test suite with the shadow init script first.");
            return 1;
        }
        for (var failed : failedClasses.entrySet()) {
            System.err.println("[axiom] " + failed.getKey() + " failed in class setup or teardown (" + failed.getValue()
                    + " in Gradle's report): counted as a failure of each of its tests.");
            Set<String> cls = Set.of(failed.getKey());
            boolean known = false;
            for (String id : res.toRun) known |= classIn(id, cls) != null;
            for (String id : res.toSkip) {
                if (classIn(id, cls) == null) continue;
                known = true;
                outcomes.put(id, false);
            }
            if (!known) outcomes.put(failed.getKey() + "#" + failed.getValue(), false);
        }

        int violations = malformedLines;
        int missing = 0;
        Set<String> missed = new TreeSet<>();
        for (String skipped : res.toSkip) {
            Boolean passed = outcomes.get(skipped);
            if (passed == null) {
                if (++missing <= 10) {
                    System.err.println("[axiom] Missing result for skipped test -> " + skipped);
                }
                continue;
            }
            if (!passed) {
                violations++;
                missed.add(skipped);
                System.err.println("[axiom] P0 SOUNDNESS VIOLATION: Skipped test FAILED -> " + skipped);
                continue;
            }
            // Whenever the golden store tracks task environments, require explicit tagged passing
            // evidence for EVERY task attributed to the skipped test — untagged witnesses or a pass
            // from another flavor/task cannot vouch for it.
            if (goldenHasTasks) {
                WitnessRecord gRec = golden.tests.get(skipped);
                if (gRec != null) {
                    List<String> expectedTasks = new ArrayList<>();
                    for (String a : gRec.atoms) {
                        if (TaskEnvironments.isTaskAtom(a)) expectedTasks.add(a);
                    }
                    if (!expectedTasks.isEmpty()) {
                        Map<String, Boolean> perTask = outcomesByTask.getOrDefault(skipped, Map.of());
                        for (String tAtom : expectedTasks) {
                            Boolean tPassed = perTask.get(tAtom);
                            if (tPassed == null) {
                                if (++missing <= 10) {
                                    System.err.println("[axiom] Missing result for skipped test in " + tAtom + " -> " + skipped);
                                }
                            } else if (!tPassed) {
                                violations++;
                                missed.add(skipped);
                                System.err.println("[axiom] P0 SOUNDNESS VIOLATION: Skipped test FAILED in " + tAtom + " -> " + skipped);
                            }
                        }
                    }
                }
            }
        }
        // Any test that FAILED in actualWitnessDir without being selected (including a newly enabled
        // test that was absent from baseline golden.tests) is a P0 soundness violation!
        for (Map.Entry<String, Boolean> e : outcomes.entrySet()) {
            if (!Boolean.TRUE.equals(e.getValue())
                    && !res.toRun.contains(e.getKey())
                    && !res.toSkip.contains(e.getKey())) {
                violations++;
                missed.add(e.getKey());
                System.err.println("[axiom] P0 SOUNDNESS VIOLATION: Unselected test FAILED -> " + e.getKey());
            }
        }
        System.out.printf("[axiom] Shadow verification: %d skipped tests checked, %d soundness violations, %d missing results%n",
                Math.max(0, res.toSkip.size() - missing), violations, missing);
        int code = violations > 0 ? 2 : missing > 0 ? 1 : 0;
        if (reportOut != null) {
            // Read by scripts/shadow-scorecard.py
            Set<String> newFailures = new TreeSet<>();
            int knownFailures = 0;
            for (var e : outcomes.entrySet()) {
                if (Boolean.TRUE.equals(e.getValue())) continue;
                WitnessRecord before = golden.tests.get(e.getKey());
                if (before == null || before.passed) newFailures.add(e.getKey());
                else knownFailures++;
            }
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("axiomVerifyReport", 1);
            report.put("result", code == 0 ? "verified" : code == 1 ? "incomplete" : "missed");
            report.put("tests", outcomes.size());
            report.put("selected", res.toRun.size());
            report.put("missingResults", missing);
            report.put("unreadableResults", malformedLines);
            report.put("knownFailures", knownFailures);
            report.put("newFailures", newFailures);
            report.put("missedFailures", missed);
            report.put("flaky", flaky);
            Files.createDirectories(reportOut.toAbsolutePath().getParent());
            Files.writeString(reportOut, new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(report) + "\n");
        }
        return code;
    }

    /**
     * A test's atoms on its {@code T} line of a {@code .axg}, comma-separated. An atom can hold a
     * comma (a Kotlin test named {@code `a, b`} gives {@code M:...#a, b()V}), so {@code ,} is
     * percent-encoded as well as what {@link #encodeField} encodes.
     */
    static String joinAtoms(java.util.Collection<String> atoms) {
        StringBuilder sb = new StringBuilder(atoms.size() * 48);
        for (String a : atoms) {
            if (sb.length() > 0) sb.append(',');
            String field = encodeField(a);
            sb.append(field.indexOf(',') < 0 ? field : field.replace(",", "%2C"));
        }
        return sb.toString();
    }

    /** Inverse of {@link #joinAtoms}. */
    static List<String> splitAtoms(String field) {
        if (field.isEmpty()) return List.of();
        String[] parts = field.split(",");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].indexOf('%') >= 0) parts[i] = decodeField(parts[i].replace("%2C", ","));
        }
        return List.of(parts);
    }

    /** One column of a tab-separated line. A parameterized test name can hold a tab or a line end. */
    public static String encodeField(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' || c == '\t' || c == '\n' || c == '\r') {
                return s.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A").replace("\r", "%0D");
            }
        }
        return s;
    }

    /** Inverse of {@link #encodeField}. */
    public static String decodeField(String s) {
        if (s.indexOf('%') < 0) return s;
        // %25 last: every other % starts an escape
        return s.replace("%09", "\t").replace("%0A", "\n").replace("%0D", "\r").replace("%25", "%");
    }

    /**
     * Gives every test that ran a method the code the method creates without running it: its
     * lambdas, coroutine bodies, local and anonymous classes and method references (see
     * {@link AxiomCanonicalHasher.Enclosures}). Whether that code ran inside the test's window
     * was up to scheduling.
     */
    static Map<String, WitnessRecord> withCreatedCode(
            Map<String, WitnessRecord> witnesses, AxiomCanonicalHasher.Enclosures enclosures, Map<String, String> hashed) {
        if (enclosures == null || enclosures.isEmpty()) return witnesses;
        Map<String, WitnessRecord> out = new TreeMap<>();
        // Reads the maps only. The atoms of a large suite take longer to expand than its classes to hash
        for (WitnessRecord rec : witnesses.values().parallelStream()
                .map(rec -> new WitnessRecord(rec.testId, rec.passed, rec.sealed, rec.durationUs,
                        new ArrayList<>(enclosures.expand(rec.atoms, hashed)))).toList()) {
            out.put(rec.testId, rec);
        }
        return out;
    }

    private static final String RESNAPSHOT = "Run `axiomatic snapshot` again, or restore a complete copy of the file.";

    public static GoldenStore readGolden(Path goldenFile) throws IOException {
        if (goldenFile.toString().endsWith(".axb")) {
            return AxiomBinaryStore.readGoldenStore(goldenFile);
        }
        Map<String, String> atoms = new HashMap<>();
        Map<String, WitnessRecord> tests = new TreeMap<>();
        try (BufferedReader r = Files.newBufferedReader(goldenFile, StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null || !header.startsWith("#AXIOM-GOLDEN-V4 ")) {
                throw new IOException((header != null && header.startsWith("#AXIOM-GOLDEN-V")
                        ? goldenFile + " was made by another version of Axiomatic" : goldenFile + " is not an .axg baseline")
                        + ". Run a full capture and `axiomatic snapshot` with this version, and change the cache key if CI"
                        + " restores this file.");
            }
            int number = 1;
            for (String line; (line = r.readLine()) != null;) {
                number++;
                String[] p = line.split("\t", -1);
                if (p.length == 3 && p[0].equals("A") && !p[1].isEmpty() && !p[2].isEmpty()
                        && atoms.putIfAbsent(decodeField(p[1]), p[2]) == null) continue;
                String id = p.length == 6 && p[0].equals("T") ? decodeField(p[1]) : "";
                if (!id.isEmpty() && !tests.containsKey(id)
                        && ("1".equals(p[2]) || "0".equals(p[2])) && ("1".equals(p[3]) || "0".equals(p[3]))) {
                    tests.put(id, new WitnessRecord(id, "1".equals(p[2]), "1".equals(p[3]),
                            Long.parseLong(p[4]), splitAtoms(p[5])));
                    continue;
                }
                throw new IOException("Malformed or duplicate record on line " + number + " of " + goldenFile + ". " + RESNAPSHOT);
            }
            if (!header.equals("#AXIOM-GOLDEN-V4 " + atoms.size() + " " + tests.size())) {
                throw new IOException(goldenFile + " is incomplete. " + RESNAPSHOT);
            }
        }
        try (var channel = Files.newByteChannel(goldenFile)) {
            var last = java.nio.ByteBuffer.allocate(1);
            if (channel.position(channel.size() - 1).read(last) != 1 || last.get(0) != '\n') {
                throw new IOException(goldenFile + " is truncated. " + RESNAPSHOT);
            }
        }
        return new GoldenStore(atoms, tests);
    }

    /**
     * The tests of a golden store and how long each took in microseconds, ascending by test
     * id: the ids and durations of {@code readGolden(goldenFile).tests()}, read without the
     * atoms and the witnesses. Those are nearly all of a store. The runner only balances its
     * workers with the durations, and what it loads stays in its heap, or in the heap the JVM
     * grew to load it, for as long as the tests run.
     */
    public static Map<String, Long> readTestDurations(Path goldenFile) throws IOException {
        Map<String, Long> durations = new TreeMap<>();
        if (goldenFile.toString().endsWith(".axb")) {
            AxiomBinaryStore.TestTable table = AxiomBinaryStore.readTestTable(goldenFile);
            for (int t = 0; t < table.testIds().length; t++) {
                durations.put(table.testIds()[t], table.durationsUs()[t]);
            }
            return durations;
        }
        // A test is the line "T \t id \t passed \t sealed \t duration \t atoms". Only the part
        // before the fifth tab is kept; the atoms, megabytes on one line, are passed over as bytes.
        byte[] head = new byte[256];
        int headLen = 0;
        int tabs = 0;
        boolean skip = false; // not a test line, or past its fifth tab
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(goldenFile)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\n' || b == '\r') {
                        if (tabs == 5) putTestDuration(head, headLen, durations);
                        headLen = 0;
                        tabs = 0;
                        skip = false;
                        continue;
                    }
                    if (skip) continue;
                    if (b == '\t') {
                        tabs++;
                        if (tabs == 5 || (tabs == 1 && !(headLen == 1 && head[0] == 'T'))) {
                            skip = true;
                            continue;
                        }
                    }
                    if (headLen == head.length) head = java.util.Arrays.copyOf(head, headLen * 2);
                    head[headLen++] = b;
                }
            }
        }
        if (tabs == 5) putTestDuration(head, headLen, durations); // a last line without a line end
        return durations;
    }

    /** {@code head} is a test line up to its fifth tab: {@code T \t id \t passed \t sealed \t duration}. */
    private static void putTestDuration(byte[] head, int headLen, Map<String, Long> durations) throws IOException {
        // Fails on bytes that are not UTF-8, as reading the store does
        String line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(head, 0, headLen)).toString();
        int idEnd = line.indexOf('\t', 2);
        int durationStart = line.lastIndexOf('\t') + 1;
        durations.put(decodeField(line.substring(2, idEnd)), Long.parseLong(line.substring(durationStart)));
    }

    /**
     * Witnesses of a run, with lookups left unresolved: a test that looked anything up is
     * reported unsealed. Enough for callers that only need pass/fail.
     */
    static Map<String, WitnessRecord> readWitnessDir(Path witnessDir) throws IOException {
        return readWitnesses(witnessDir, null).records();
    }

    /**
     * @param records witnesses by test id
     * @param unsealedTests for each unsealed test, why: {@code KIND @ call site} entries
     * @param dynamicAtoms the {@code FILE:} / {@code RES:} atoms the records refer to
     * @param testsWithTrackedLookups tests that are sealed although they looked something up
     */
    public record WitnessSet(
            Map<String, WitnessRecord> records,
            Map<String, List<String>> unsealedTests,
            Set<String> dynamicAtoms,
            int testsWithTrackedLookups,
            Map<String, Set<String>> testTasks,
            Set<String> testsWithUntaggedTask,
            Map<String, Integer> testRecorderVersions,
            Set<String> archUnitAbsent,
            Map<String, Loads> loads) {
        public WitnessSet(
                Map<String, WitnessRecord> records,
                Map<String, List<String>> unsealedTests,
                Set<String> dynamicAtoms,
                int testsWithTrackedLookups,
                Map<String, Set<String>> testTasks,
                Set<String> testsWithUntaggedTask,
                Map<String, Integer> testRecorderVersions) {
            this(records, unsealedTests, dynamicAtoms, testsWithTrackedLookups, testTasks,
                    testsWithUntaggedTask, testRecorderVersions, Set.of(), Map.of());
        }

        public WitnessSet(
                Map<String, WitnessRecord> records,
                Map<String, List<String>> unsealedTests,
                Set<String> dynamicAtoms,
                int testsWithTrackedLookups) {
            this(records, unsealedTests, dynamicAtoms, testsWithTrackedLookups, Map.of(), Set.of(), Map.of());
        }

        public WitnessSet(
                Map<String, WitnessRecord> records,
                Map<String, List<String>> unsealedTests,
                Set<String> dynamicAtoms,
                int testsWithTrackedLookups,
                Map<String, Set<String>> testTasks) {
            this(records, unsealedTests, dynamicAtoms, testsWithTrackedLookups, testTasks, Set.of(), Map.of());
        }

        public WitnessSet(
                Map<String, WitnessRecord> records,
                Map<String, List<String>> unsealedTests,
                Set<String> dynamicAtoms,
                int testsWithTrackedLookups,
                Map<String, Set<String>> testTasks,
                Set<String> testsWithUntaggedTask) {
            this(records, unsealedTests, dynamicAtoms, testsWithTrackedLookups, testTasks, testsWithUntaggedTask, Map.of());
        }
    }

    /**
     * Classes that the JVMs of one Gradle test task loaded. A JVM without a witness does not count: Gradle also hands
     * the helper classes among the tests to a test engine, and some JVMs get nothing else.
     *
     * @param complete whether each JVM with a witness left its whole list, and no other one was killed
     */
    record Loads(boolean complete, Set<String> classes) {
        static final Loads UNKNOWN = new Loads(false, Set.of());

        Loads and(Loads other) {
            if (!complete || !other.complete) return UNKNOWN;
            Set<String> all = new HashSet<>(classes);
            all.addAll(other.classes);
            return new Loads(true, all);
        }
    }

    private static Loads readLoads(Path witnessFile, java.util.Collection<RawWitness> witnesses) {
        Set<String> started = new HashSet<>();
        Set<String> ended = new HashSet<>();
        Map<String, Set<String>> classes = new HashMap<>();
        Path list = Path.of(witnessFile + dev.axiom.boot.AxiomProbes.LOADED_CLASSES_SUFFIX);
        if (!Files.isRegularFile(list)) return Loads.UNKNOWN;
        try (BufferedReader reader = Files.newBufferedReader(list, StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null; ) {
                String[] f = line.split("\t", -1);
                switch (f[0] + f.length) {
                    case "S2" -> started.add(f[1]);
                    case "C3" -> classes.computeIfAbsent(f[1], k -> new HashSet<>())
                            .add(dev.axiom.boot.AxiomProbes.decodeField(f[2]));
                    case "E3" -> {
                        if (!f[2].equals(Integer.toString(classes.getOrDefault(f[1], Set.of()).size()))) return Loads.UNKNOWN;
                        ended.add(f[1]);
                    }
                    default -> { return Loads.UNKNOWN; }
                }
            }
        } catch (IOException e) {
            return Loads.UNKNOWN;
        }
        if (!started.equals(ended)) return Loads.UNKNOWN;
        Set<String> withTests = new HashSet<>();
        for (RawWitness w : witnesses) {
            if (w.hasUntaggedTask || w.minRecorderVersion < 2 || !ended.containsAll(w.jvms)) return Loads.UNKNOWN;
            withTests.addAll(w.jvms);
        }
        Set<String> all = new HashSet<>();
        for (String jvm : withTests) all.addAll(classes.getOrDefault(jvm, Set.of()));
        return new Loads(true, all);
    }

    /**
     * Per {@code TASK:} atom, the classes that a JVM of the task loaded and no witness of the task names: a test engine
     * looked at them, or they were first used after the last test. A change to one still selects the whole task. A task
     * for which this is not known has no entry.
     *
     * @param carried tests whose record is from an earlier capture, and so are the JVMs that ran them
     */
    private static Map<String, Set<String>> loadedUnread(WitnessSet set, Map<String, String> taskOf,
            Map<String, String> atoms, Set<String> carried, Refresh promotion) {
        Map<String, Loads> byTask = new HashMap<>();
        set.loads().forEach((task, loads) -> {
            String atom = taskOf.get(task);
            if (atom != null) byTask.merge(atom, loads, Loads::and);
        });
        if (promotion != null) {
            Set<String> tasks = new HashSet<>();
            for (String id : carried) {
                for (String atom : set.records().get(id).atoms()) if (TaskEnvironments.isTaskAtom(atom)) tasks.add(atom);
            }
            Map<String, Set<String>> before = new HashMap<>();
            TaskEnvironmentAnalysis.loadedUnread(promotion.baseAtoms(), tasks)
                    .forEach((task, classes) -> before.put(task, new HashSet<>(classes)));
            // A replaced record may have been the only one to name a class that a JVM of a carried test loaded
            for (WitnessRecord record : promotion.previous().values()) {
                if (carried.contains(record.testId())) continue;
                for (String task : record.atoms()) {
                    Set<String> classes = TaskEnvironments.isTaskAtom(task) ? before.get(task) : null;
                    if (classes != null) for (String a : record.atoms()) if (a.startsWith("H:")) classes.add(a.substring(2));
                }
            }
            for (String task : tasks) {
                Set<String> classes = before.get(task);
                byTask.merge(task, classes == null ? Loads.UNKNOWN : new Loads(true, classes), Loads::and);
            }
        }
        Map<String, Set<String>> out = new HashMap<>();
        byTask.forEach((task, loads) -> {
            if (!loads.complete()) return;
            Set<String> unread = new HashSet<>(loads.classes());
            unread.removeIf(cls -> !atoms.containsKey(CLASS_INPUT + cls));
            out.put(task, unread);
        });
        for (WitnessRecord record : set.records().values()) {
            for (String task : record.atoms()) {
                Set<String> unread = TaskEnvironments.isTaskAtom(task) ? out.get(task) : null;
                if (unread == null || unread.isEmpty()) continue;
                for (String a : record.atoms()) if (a.startsWith("H:")) unread.remove(a.substring(2));
            }
        }
        return out;
    }

    private static final class RawWitness {
        boolean passed = true;
        long durationUs;
        final TreeSet<String> atoms = new TreeSet<>();
        final TreeSet<String> taints = new TreeSet<>();
        final TreeSet<String> lookups = new TreeSet<>();
        final TreeSet<String> tasks = new TreeSet<>();
        boolean hasUntaggedTask;
        boolean hasEmptyExecution;
        int minRecorderVersion = Integer.MAX_VALUE;
        boolean archUnitAbsent = true;
        /** The JVMs it ran in; null for one that did not say. */
        final Set<String> jvms = new HashSet<>();
        /** Library code got no method probes ({@code "ext":true}): its jars must be tracked otherwise. */
        boolean externalUnprobed;
    }

    /**
     * Reads every witness under {@code witnessDir} and settles each recorded lookup against
     * {@code repo}: a trackable lookup becomes an atom, an untrackable one keeps the test
     * unsealed. With {@code repo == null} nothing can be settled and every lookup unseals.
     */
    public static WitnessSet readWitnesses(Path witnessDir, Path repo) throws IOException {
        return settleWitnesses(witnessDir, repo != null ? new DynamicAtoms.RepoIndex(repo) : null);
    }

    /** The witnesses of one file by test id; lines of the same test are merged. */
    private static Map<String, RawWitness> readWitnessFile(Path f, boolean requireCurrent,
            CaptureInventory.Reconciliation gradleResults) throws IOException {
        var inventory = CaptureInventory.open(f);
        Map<String, RawWitness> raws = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                Map<String, Object> obj = parseJsonObject(trimmed);
                if (obj == null) {
                    String fallbackId = extractBestEffortTestId(trimmed);
                    if (fallbackId == null) {
                        throw new IOException("Malformed witness record (invalid JSON / missing test id) in " + f);
                    }
                    RawWitness raw = raws.computeIfAbsent(fallbackId, k -> new RawWitness());
                    raw.passed = false;
                    raw.taints.add("MALFORMED_WITNESS_RECORD");
                    raw.hasUntaggedTask = true;
                    raw.minRecorderVersion = 0;
                    raw.archUnitAbsent = false;
                    continue;
                }
                if (requireCurrent && (!(obj.get("capture_v") instanceof Number n) || n.doubleValue() != 5)) {
                    throw new IOException(f + " was recorded by another version of Axiomatic. Run the capture again with this version.");
                }
                inventory.record(obj, requireCurrent);
                Object testVal = obj.get("test");
                if (!(testVal instanceof String testId) || testId.isEmpty()) {
                    throw new IOException("Malformed witness record (missing test id) in " + f);
                }
                RawWitness raw = raws.computeIfAbsent(testId, k -> new RawWitness());
                Object passedVal = obj.get("passed");
                List<String> lineAtoms = asStringList(obj.get("atoms"));
                List<String> lineTaints = obj.containsKey("taints") ? asStringList(obj.get("taints")) : List.of();
                List<String> lineLookups = obj.containsKey("lookups") ? asStringList(obj.get("lookups")) : List.of();
                boolean sealedTypeOk = !obj.containsKey("sealed") || obj.get("sealed") instanceof Boolean;
                boolean schemaOk = (passedVal instanceof Boolean)
                        && lineAtoms != null
                        && lineTaints != null
                        && lineLookups != null
                        && sealedTypeOk;
                if (!schemaOk) {
                    raw.taints.add("MALFORMED_WITNESS_RECORD");
                    raw.passed = false;
                } else {
                    raw.passed &= (Boolean) passedVal;
                }
                Object durVal = obj.get("duration_us");
                if (durVal instanceof Number n) {
                    raw.durationUs = Math.max(raw.durationUs, n.longValue());
                }
                raw.externalUnprobed |= Boolean.TRUE.equals(obj.get("ext"));
                raw.jvms.add(obj.get("jvm") instanceof String jvm ? jvm : null);
                Object recV = obj.get("rec_v");
                int lineRecV = (recV instanceof Number n) ? n.intValue() : 0;
                raw.minRecorderVersion = Math.min(raw.minRecorderVersion, lineRecV);
                raw.archUnitAbsent &= schemaOk && lineRecV >= 2 && Boolean.TRUE.equals(obj.get("archunit_absent"));
                List<String> safeAtoms = lineAtoms != null ? lineAtoms : List.of();
                List<String> safeTaints = lineTaints != null ? lineTaints : List.of();
                List<String> safeLookups = lineLookups != null ? lineLookups : List.of();
                // Preserve per-execution emptiness BEFORE merging across files/flavors so an empty
                // execution in one flavor cannot be masked by a populated execution in another.
                // A witness with lookups (e.g. FILE:/RES:/SVC:/CLASS) settles its atoms at snapshot time.
                if (!hasNonTaskAtom(safeAtoms) && safeLookups.isEmpty()) {
                    raw.hasEmptyExecution = true;
                }
                raw.atoms.addAll(safeAtoms);
                raw.taints.addAll(safeTaints);
                raw.lookups.addAll(safeLookups);
                String taskDir = obj.get("task_dir") instanceof String s ? s : null;
                String taskName = obj.get("task_name") instanceof String s ? s : null;
                if (taskDir != null && !taskDir.isBlank() && taskName != null && !taskName.isBlank()) {
                    raw.tasks.add(TaskEnvironments.dirAndTaskKey(Path.of(taskDir), taskName));
                } else {
                    raw.hasUntaggedTask = true;
                }
                boolean sealedTrue = Boolean.TRUE.equals(obj.get("sealed"));
                if (!sealedTrue && safeTaints.isEmpty()) {
                    raw.taints.add("UNSEALED_BY_RECORDER"); // witness from an agent that gives no reason
                }
            }
        }
        var results = inventory.finish();
        results.unsealed().forEach((id, reason) -> raws.get(id).taints.add(reason));
        for (String id : results.failedTests()) raws.get(id).passed = false;
        // Callers that only need pass or fail find a failed class under Gradle's name for it
        if (gradleResults != null) gradleResults.addClasses(results);
        else results.failedClasses().forEach((cls, name) ->
                raws.computeIfAbsent(cls + "#" + name, k -> new RawWitness()).passed = false);
        return raws;
    }

    private static List<String> asStringList(Object val) {
        if (!(val instanceof List<?> rawList)) return null;
        List<String> out = new ArrayList<>(rawList.size());
        for (Object item : rawList) {
            if (!(item instanceof String s)) return null;
            out.add(s);
        }
        return out;
    }

    /**
     * Best-effort extraction of the {@code "test"} string field from a malformed JSONL line so
     * a corrupted record can still unseal/fail the test it belongs to.
     */
    private static String extractBestEffortTestId(String s) {
        int i = 0;
        while (i < s.length()) {
            int q = s.indexOf("\"test\"", i);
            if (q < 0) return null;
            int p = q + 6;
            while (p < s.length() && isJsonWhitespace(s.charAt(p))) p++;
            if (p < s.length() && s.charAt(p) == ':') {
                p++;
                while (p < s.length() && isJsonWhitespace(s.charAt(p))) p++;
                if (p < s.length() && s.charAt(p) == '"') {
                    JsonLineParser parser = new JsonLineParser(s, p);
                    String parsed = parser.parseString();
                    if (parsed != null && !parsed.isEmpty()) return parsed;
                }
            }
            i = q + 6;
        }
        return null;
    }

    private static boolean isJsonWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    /**
     * Strict RFC-8259 JSON object parser for witness JSONL lines. Returns {@code null} on any
     * syntax error (trailing tokens such as {@code trueBROKEN}, unclosed structures, invalid
     * escapes, missing/trailing commas, or non-object top-level values).
     */
    static Map<String, Object> parseJsonObject(String s) {
        if (s == null || s.isEmpty()) return null;
        JsonLineParser parser = new JsonLineParser(s, 0);
        parser.skipWs();
        Map<String, Object> obj = parser.parseObject(0);
        if (obj == null) return null;
        parser.skipWs();
        return parser.pos == s.length() ? obj : null;
    }

    private static final class JsonLineParser {
        private static final int MAX_DEPTH = 64;
        private final String s;
        int pos;

        JsonLineParser(String s, int pos) {
            this.s = s;
            this.pos = pos;
        }

        void skipWs() {
            while (pos < s.length() && isJsonWhitespace(s.charAt(pos))) pos++;
        }

        Map<String, Object> parseObject(int depth) {
            if (depth > MAX_DEPTH || pos >= s.length() || s.charAt(pos) != '{') return null;
            pos++;
            skipWs();
            Map<String, Object> map = new HashMap<>();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                if (key == null) return null;
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') return null;
                pos++;
                skipWs();
                Object val = parseValue(depth + 1);
                if (val == INVALID) return null;
                if (map.containsKey(key)) return null; // duplicate JSON object keys are ambiguous -> reject
                map.put(key, val);
                skipWs();
                if (pos >= s.length()) return null;
                char c = s.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') return null;
            }
        }

        private static final Object INVALID = new Object();

        Object parseValue(int depth) {
            if (depth > MAX_DEPTH || pos >= s.length()) return INVALID;
            char c = s.charAt(pos);
            if (c == '"') {
                String str = parseString();
                return str == null ? INVALID : str;
            }
            if (c == '{') {
                Map<String, Object> o = parseObject(depth);
                return o == null ? INVALID : o;
            }
            if (c == '[') {
                List<Object> arr = parseArray(depth);
                return arr == null ? INVALID : arr;
            }
            if (c == 't') {
                if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
                return INVALID;
            }
            if (c == 'f') {
                if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
                return INVALID;
            }
            if (c == 'n') {
                if (s.startsWith("null", pos)) { pos += 4; return null; }
                return INVALID;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            return INVALID;
        }

        List<Object> parseArray(int depth) {
            if (depth > MAX_DEPTH || pos >= s.length() || s.charAt(pos) != '[') return null;
            pos++;
            skipWs();
            List<Object> list = new ArrayList<>();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWs();
                Object val = parseValue(depth + 1);
                if (val == INVALID) return null;
                list.add(val);
                skipWs();
                if (pos >= s.length()) return null;
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') return null;
            }
        }

        String parseString() {
            if (pos >= s.length() || s.charAt(pos) != '"') return null;
            pos++;
            int start = pos;
            StringBuilder sb = null;
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb == null ? s.substring(start, pos - 1) : sb.toString();
                }
                if (c < 0x20) return null;
                if (c == '\\') {
                    if (pos >= s.length()) return null;
                    if (sb == null) sb = new StringBuilder(s.substring(start, pos - 1));
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) return null;
                            int code = 0;
                            for (int k = 0; k < 4; k++) {
                                int d = Character.digit(s.charAt(pos++), 16);
                                if (d < 0) return null;
                                code = (code << 4) | d;
                            }
                            sb.append((char) code);
                        }
                        default -> { return null; }
                    }
                } else if (sb != null) {
                    sb.append(c);
                }
            }
            return null;
        }

        Object parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
                if (pos >= s.length()) return INVALID;
            }
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            } else {
                return INVALID;
            }
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (pos >= s.length() || s.charAt(pos) < '0' || s.charAt(pos) > '9') return INVALID;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                if (pos >= s.length() || s.charAt(pos) < '0' || s.charAt(pos) > '9') return INVALID;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            }
            String numStr = s.substring(start, pos);
            try {
                return isFloat ? Double.parseDouble(numStr) : Long.parseLong(numStr);
            } catch (NumberFormatException e) {
                try {
                    return Double.parseDouble(numStr);
                } catch (NumberFormatException e2) {
                    return INVALID;
                }
            }
        }
    }

    private static List<Path> witnessFiles(Path witnessDir) throws IOException {
        if (!Files.exists(witnessDir)) return List.of();
        CaptureInventory.checkDirectory(witnessDir);
        if (Files.isRegularFile(witnessDir)) return List.of(witnessDir);
        try (var stream = Files.walk(witnessDir)) {
            return stream.filter(p -> p.toString().endsWith(".jsonl")).sorted().toList();
        }
    }

    /**
     * Whether none of the jars listed next to {@code witnessFile} holds a class of the repository.
     * False as well when the list is missing or a jar cannot be read.
     */
    private static boolean externalJarsHoldNoneOf(
            Path witnessFile, Map<String, String> repoAtoms, Map<String, Boolean> seen) {
        Path list = Path.of(witnessFile + dev.axiom.boot.AxiomProbes.EXTERNAL_JARS_SUFFIX);
        try {
            for (String jar : new TreeSet<>(Files.readAllLines(list, StandardCharsets.UTF_8))) {
                if (!jar.isBlank() && seen.computeIfAbsent(jar, j -> mayHoldClassOf(j, repoAtoms))) return false;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean mayHoldClassOf(String jar, Map<String, String> repoAtoms) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar)) {
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                String name = e.nextElement().getName();
                if (name.endsWith(".class")
                        && repoAtoms.containsKey("H:" + name.substring(0, name.length() - ".class".length()))) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private static WitnessSet settleWitnesses(Path witnessDir, DynamicAtoms.RepoIndex index) throws IOException {
        return settleWitnesses(witnessDir, index, file -> true, null, false, null);
    }

    /** @param externalTracked whether the library code that ran for a witness file without probes is tracked otherwise
     * @param absent tells which resources that were not found can be tracked; null without a manifest */
    private static WitnessSet settleWitnesses(Path witnessDir, DynamicAtoms.RepoIndex index,
            java.util.function.Predicate<Path> externalTracked, AbsentResources absent, boolean requireCurrent,
            CaptureInventory.Reconciliation gradleResults) throws IOException {
        Map<String, RawWitness> raws = new TreeMap<>();
        Map<String, Loads> loads = new java.util.concurrent.ConcurrentHashMap<>();
        List<Path> files = witnessFiles(witnessDir);
        if (!files.isEmpty()) {
            // Files are parsed in parallel. Merging the witnesses of a test is a union of sets, an
            // AND and a maximum: the result does not depend on the order, which is kept anyway.
            List<Map<String, RawWitness>> perFile;
            try {
                perFile = files.parallelStream()
                        .map(f -> {
                            try {
                                Map<String, RawWitness> fileRaws = readWitnessFile(f, requireCurrent, gradleResults);
                                if (absent != null && !fileRaws.isEmpty()) {
                                    Loads fileLoads = readLoads(f, fileRaws.values());
                                    Set<String> tasks = new HashSet<>();
                                    for (RawWitness w : fileRaws.values()) tasks.addAll(w.tasks);
                                    for (String task : tasks) loads.merge(task, fileLoads, Loads::and);
                                }
                                if (fileRaws.values().stream().anyMatch(w -> w.externalUnprobed) && !externalTracked.test(f)) {
                                    for (RawWitness w : fileRaws.values()) {
                                        if (w.externalUnprobed) w.taints.add("EXTERNAL_CODE_NEEDS_MANIFEST");
                                    }
                                }
                                for (RawWitness w : fileRaws.values()) settleAbsentResources(f, w, absent);
                                return fileRaws;
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        })
                        .collect(java.util.stream.Collectors.toList());
            } catch (java.io.UncheckedIOException e) {
                throw e.getCause();
            }
            for (Map<String, RawWitness> fileRaws : perFile) {
                for (Map.Entry<String, RawWitness> e : fileRaws.entrySet()) {
                    RawWitness more = e.getValue();
                    RawWitness raw = raws.putIfAbsent(e.getKey(), more);
                    if (raw != null) {
                        raw.passed &= more.passed;
                        raw.durationUs = Math.max(raw.durationUs, more.durationUs);
                        raw.atoms.addAll(more.atoms);
                        raw.taints.addAll(more.taints);
                        raw.lookups.addAll(more.lookups);
                        raw.tasks.addAll(more.tasks);
                        raw.hasUntaggedTask |= more.hasUntaggedTask;
                        raw.hasEmptyExecution |= more.hasEmptyExecution;
                        raw.minRecorderVersion = Math.min(raw.minRecorderVersion, more.minRecorderVersion);
                        raw.archUnitAbsent &= more.archUnitAbsent;
                    }
                }
            }
        }

        Map<String, DynamicAtoms.Resolution> resolved = new HashMap<>();
        Map<String, WitnessRecord> records = new TreeMap<>();
        Map<String, List<String>> unsealedTests = new TreeMap<>();
        Set<String> dynamicAtoms = new TreeSet<>();
        Map<String, Set<String>> testTasks = new HashMap<>();
        Set<String> testsWithUntaggedTask = new HashSet<>();
        Map<String, Integer> testRecorderVersions = new HashMap<>();
        Set<String> archUnitAbsent = new HashSet<>();
        int testsWithTrackedLookups = 0;

        for (Map.Entry<String, RawWitness> e : raws.entrySet()) {
            RawWitness raw = e.getValue();
            if (raw.archUnitAbsent) archUnitAbsent.add(e.getKey());
            testRecorderVersions.put(e.getKey(),
                    raw.minRecorderVersion == Integer.MAX_VALUE ? 0 : raw.minRecorderVersion);
            if (!raw.tasks.isEmpty()) {
                testTasks.put(e.getKey(), Collections.unmodifiableSet(new TreeSet<>(raw.tasks)));
            }
            if (raw.hasUntaggedTask) {
                testsWithUntaggedTask.add(e.getKey());
            }
            List<String> reasons = new ArrayList<>();
            for (String taint : raw.taints) {
                int colon = taint.indexOf(':');
                reasons.add(colon < 0 ? taint : taint.substring(0, colon) + " @ " + taint.substring(colon + 1));
            }
            for (String rawLookup : raw.lookups) {
                DynamicAtoms.Lookup lookup = DynamicAtoms.Lookup.parse(rawLookup);
                if (lookup == null) {
                    reasons.add("MALFORMED_LOOKUP");
                    continue;
                }
                if (index == null) {
                    reasons.add("LOOKUP_NOT_RESOLVED @ " + lookup.site());
                    continue;
                }
                // The same file is read by many tests: settle each (kind, target, urls) once
                String cacheKey = lookup.kind() + "|" + lookup.target() + "|" + lookup.urls();
                DynamicAtoms.Resolution res = resolved.computeIfAbsent(cacheKey, k -> DynamicAtoms.resolve(lookup, index));
                if (res.unsealedReason() != null) {
                    reasons.add(res.unsealedReason() + " @ " + lookup.site());
                } else {
                    raw.atoms.addAll(res.atoms());
                    for (String atom : res.atoms()) {
                        if (DynamicAtoms.isDynamic(atom)) dynamicAtoms.add(atom);
                    }
                }
            }
            // If a test had an empty execution alongside a populated one (including one populated
            // only via settled lookups), preserve that empty execution as unsealed so merging
            // cannot mask it. (A standalone empty execution is flagged by the empty-witness floor.)
            if (raw.hasEmptyExecution && hasNonTaskAtom(new ArrayList<>(raw.atoms))) {
                reasons.add("EMPTY_WITNESS");
            }
            boolean sealed = reasons.isEmpty();
            if (!sealed) {
                unsealedTests.put(e.getKey(), reasons);
            } else if (!raw.lookups.isEmpty()) {
                testsWithTrackedLookups++;
            }
            records.put(e.getKey(), new WitnessRecord(e.getKey(), raw.passed, sealed, raw.durationUs, new ArrayList<>(raw.atoms)));
        }
        return new WitnessSet(
                records, unsealedTests, dynamicAtoms, testsWithTrackedLookups, testTasks,
                testsWithUntaggedTask, testRecorderVersions, archUnitAbsent, loads);
    }

    /** Leaves the lookups of absent resources that can be tracked without their class path, and taints for the others. */
    private static void settleAbsentResources(Path file, RawWitness raw, AbsentResources absent) {
        List<String> settled = new ArrayList<>();
        for (java.util.Iterator<String> it = raw.lookups.iterator(); it.hasNext(); ) {
            DynamicAtoms.Lookup lookup = DynamicAtoms.Lookup.parse(it.next());
            if (lookup == null || !lookup.kind().equals("RES") || !lookup.urls().startsWith(dev.axiom.boot.AxiomProbes.ABSENT)) continue;
            it.remove();
            String digest = lookup.urls().substring(dev.axiom.boot.AxiomProbes.ABSENT.length());
            if (absent != null && !raw.hasUntaggedTask && absent.tracked(file, digest, lookup.target(), raw.tasks)) {
                settled.add("RES|" + dev.axiom.boot.AxiomProbes.encodeField(lookup.target()) + "||" + dev.axiom.boot.AxiomProbes.encodeField(lookup.site()));
            } else {
                raw.taints.add("CLASSPATH_RESOURCE_LOOKUP:" + lookup.site());
            }
        }
        raw.lookups.addAll(settled);
    }

    private static void checkFreshTasks(Set<String> fresh, WitnessSet attached, Map<String, String> atoms,
            Map<String, WitnessRecord> previous) throws IOException {
        Map<String, Set<String>> memberships = new HashMap<>();
        for (String key : atoms.keySet()) {
            if (!key.startsWith(TaskEnvironments.TMEM_PREFIX)) continue;
            int sep = key.indexOf('|');
            String task = TaskEnvironments.TASK_PREFIX + key.substring(TaskEnvironments.TMEM_PREFIX.length(), sep);
            memberships.computeIfAbsent(key.substring(sep + 1), ignored -> new HashSet<>()).add(task);
        }
        for (String id : fresh) {
            WitnessRecord record = attached.records().get(id);
            if (attached.testsWithUntaggedTask().contains(id)
                    || attached.unsealedTests().getOrDefault(id, List.of()).stream().anyMatch(r -> r.startsWith("TASK_ENV_MISSING"))) {
                throw new IOException("Expected explicit current task tags for " + id);
            }
            Set<String> expected = new HashSet<>(memberships.getOrDefault(id, Set.of()));
            String method = baseMethodTestId(id);
            if (method != null) expected.addAll(memberships.getOrDefault(method, Set.of()));
            WitnessRecord old = previous.get(id);
            if (old != null) {
                for (String atom : old.atoms()) {
                    if (TaskEnvironments.isTaskAtom(atom) && atoms.containsKey(atom)) expected.add(atom);
                }
            }
            expected.removeAll(record.atoms());
            if (!expected.isEmpty()) throw new IOException("Missing fresh results for " + id + " in " + expected);
        }
    }

    private static Set<String> tasksWithoutArchUnit(WitnessSet set) {
        Set<String> observed = new HashSet<>();
        Set<String> unknown = new HashSet<>();
        for (WitnessRecord witness : set.records().values()) {
            boolean absent = set.archUnitAbsent().contains(witness.testId())
                    && !set.testsWithUntaggedTask().contains(witness.testId());
            for (String atom : witness.atoms()) {
                if (TaskEnvironments.isTaskAtom(atom)) (absent ? observed : unknown).add(atom);
            }
        }
        observed.removeAll(unknown);
        return observed;
    }

    /**
     * Per {@code TASK:} atom key, whether every sealed witnessed execution attributed to that task
     * was recorded by a v2+ recorder ({@link dev.axiom.boot.AxiomProbes#RECORDER_CAPABILITY_VERSION})
     * with full class-availability probes. Tasks with zero sealed witnesses or any execution from
     * an older recorder return {@code false} so narrowing stays disabled.
     */
    private static Map<String, Boolean> computeTaskWitnessCapability(WitnessSet witnessSet) {
        Map<String, Boolean> capable = new HashMap<>();
        Map<String, Integer> versions = witnessSet.testRecorderVersions();
        for (WitnessRecord rec : witnessSet.records().values()) {
            if (!rec.sealed) continue;
            boolean testCapable = versions.getOrDefault(rec.testId, 0)
                    >= dev.axiom.boot.AxiomProbes.RECORDER_CAPABILITY_VERSION;
            for (String a : rec.atoms) {
                if (TaskEnvironments.isTaskAtom(a)) {
                    capable.merge(a, testCapable, Boolean::logicalAnd);
                }
            }
        }
        return capable;
    }

    /**
     * Links every witnessed test to the {@code TASK:} (and for Robolectric witnesses,
     * {@code TASK_RES:}) atom(s) of the Gradle test task(s) that ran it, and emits
     * {@code TMEM:<taskKey>#<className>} membership atoms for every witnessed {@code (task, class)}
     * pair.
     *
     * <p>Safeguards:
     * <ul>
     *   <li>A witness with zero non-environment atoms is marked unsealed ({@code EMPTY_WITNESS})
     *       before attaching {@code TASK:} atoms so attaching an environment never defeats the
     *       empty-witness floor.</li>
     *   <li>Mixed tagged and untagged witness lines for the same test union exact task attribution
     *       with class-index fallback attribution so no unattributed execution is lost.</li>
     *   <li>A test matching no task in the manifest is marked unsealed ({@code TASK_ENV_MISSING}).</li>
     * </ul>
     */
    private static WitnessSet attachTaskEnvironments(
            WitnessSet witnessSet,
            TaskEnvironments.Computed taskEnv,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            Map<String, String> outAtoms,
            TaskEnvironments.ManifestContext manifestCtx, Map<String, WitnessRecord> carried) {
        AxiomRunner.TestClassIndexes combinedIndexes = AxiomRunner.indexTestClassRowsCombined(manifestRows);
        Map<String, List<AxiomRunner.ClassLocation>> classIndex = combinedIndexes.runnerIndex();
        Map<String, WitnessRecord> updatedRecords = new TreeMap<>();
        Map<String, List<String>> updatedUnsealed = new TreeMap<>(witnessSet.unsealedTests());

        for (WitnessRecord rec : witnessSet.records().values()) {
            Set<String> recordedTasks = witnessSet.testTasks().get(rec.testId);
            boolean hasExact = recordedTasks != null && !recordedTasks.isEmpty();
            boolean needsFallback = !hasExact || witnessSet.testsWithUntaggedTask().contains(rec.testId);
            Set<String> taskAtomKeys = new TreeSet<>();
            List<String> extraUnsealedReasons = new ArrayList<>();

            // Preserve the empty-witness safeguard before attaching any environmental atoms
            if (!hasNonTaskAtom(rec.atoms)) {
                extraUnsealedReasons.add("EMPTY_WITNESS");
            }

            if (hasExact) {
                for (String dt : recordedTasks) {
                    String atomKey = taskEnv.dirAndTaskToAtom().get(dt);
                    if (atomKey != null) {
                        taskAtomKeys.add(atomKey);
                    } else {
                        extraUnsealedReasons.add("TASK_ENV_MISSING @ " + dt.replace('\0', '|'));
                    }
                }
            }
            AxiomRunner.TestSpec spec = AxiomRunner.parseTestSpec(rec.testId, 1_000L);
            if (needsFallback) {
                if (classIndex == null) {
                    classIndex = AxiomRunner.indexTestClassRows(manifestRows);
                }
                List<AxiomRunner.ClassLocation> locs =
                        spec != null ? AxiomRunner.locateAll(classIndex, spec.className()) : List.of();
                boolean foundFallback = false;
                for (AxiomRunner.ClassLocation loc : locs) {
                    String atomKey = taskEnv.rowKeyToAtom().get(loc.moduleId());
                    if (atomKey != null) {
                        taskAtomKeys.add(atomKey);
                        foundFallback = true;
                    }
                }
                if (!foundFallback && taskAtomKeys.isEmpty()) {
                    extraUnsealedReasons.add("TASK_ENV_MISSING");
                }
            }

            // Attach TASK_RES: (packaged android_resource_apk & merged assets) to Robolectric witnesses
            Set<String> attachedEnvAtoms = new TreeSet<>(taskAtomKeys);
            boolean isRobolectric = rec.atoms.contains("ENV:robolectric");
            if (isRobolectric) {
                for (String tAtom : taskAtomKeys) {
                    String resAtom = taskEnv.taskToResAtom().get(tAtom);
                    if (resAtom != null) {
                        attachedEnvAtoms.add(resAtom);
                    }
                }
            }

            boolean sealed = rec.sealed && extraUnsealedReasons.isEmpty();
            if (!extraUnsealedReasons.isEmpty()) {
                List<String> allReasons = new ArrayList<>(updatedUnsealed.getOrDefault(rec.testId, List.of()));
                allReasons.addAll(extraUnsealedReasons);
                updatedUnsealed.put(rec.testId, allReasons);
            }
            if (attachedEnvAtoms.isEmpty()) {
                updatedRecords.put(rec.testId, new WitnessRecord(rec.testId, rec.passed, sealed, rec.durationUs, rec.atoms));
            } else {
                TreeSet<String> mergedAtoms = new TreeSet<>(rec.atoms);
                mergedAtoms.addAll(attachedEnvAtoms);
                updatedRecords.put(rec.testId, new WitnessRecord(
                        rec.testId, rec.passed, sealed, rec.durationUs, new ArrayList<>(mergedAtoms)));
            }
        }
        // Keep exact task bindings for skipped tests. Missing recorder metadata disables narrowing.
        updatedRecords.putAll(carried);
        // Record per-method baseline runnable (task, testId) membership with discovery hashes via
        // the exact same helper used by `select`, covering direct, inherited, nested, and witnessed tests.
        outAtoms.putAll(computeTaskMemberships(
                outAtoms, updatedRecords.keySet(), manifestRows, taskEnv,
                classIndex, combinedIndexes.membershipIndex(), manifestCtx, null));

        return new WitnessSet(
                updatedRecords,
                updatedUnsealed,
                witnessSet.dynamicAtoms(),
                witnessSet.testsWithTrackedLookups(),
                witnessSet.testTasks(),
                witnessSet.testsWithUntaggedTask(),
                witnessSet.testRecorderVersions(),
                witnessSet.archUnitAbsent(),
                witnessSet.loads());
    }

    private static String extractJsonString(String s, String marker) {
        int i = s.indexOf(marker);
        if (i < 0) return null;
        int start = i + marker.length();
        StringBuilder sb = new StringBuilder();
        for (int idx = start; idx < s.length(); idx++) {
            char c = s.charAt(idx);
            if (c == '\\' && idx + 1 < s.length()) {
                sb.append(s.charAt(++idx));
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static long extractJsonLong(String s, String marker) {
        int i = s.indexOf(marker);
        if (i < 0) return 0L;
        int start = i + marker.length();
        int end = start;
        while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        return end > start ? Long.parseLong(s.substring(start, end)) : 0L;
    }

    private static List<String> extractJsonStringArray(String s, String marker) {
        int i = s.indexOf(marker);
        if (i < 0) return List.of();
        int idx = i + marker.length();
        List<String> out = new ArrayList<>();
        while (idx < s.length()) {
            char c = s.charAt(idx);
            if (c == ']') break;
            if (c == '"') {
                idx++;
                StringBuilder sb = new StringBuilder();
                while (idx < s.length()) {
                    char ch = s.charAt(idx++);
                    if (ch == '\\' && idx < s.length()) {
                        sb.append(s.charAt(idx++));
                    } else if (ch == '"') {
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                out.add(sb.toString());
            } else {
                idx++;
            }
        }
        return out;
    }

    private static Map<String, String> parseFlags(String[] args, int offset) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = offset; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                String k = args[i].substring(2);
                // --flag=value, for values that themselves start with "--" (--worker-jvm-args=--add-opens=...)
                int eq = k.indexOf('=');
                if (eq > 0) {
                    map.put(k.substring(0, eq), k.substring(eq + 1));
                } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    map.put(k, args[++i]);
                } else {
                    map.put(k, "true");
                }
            }
        }
        return map;
    }

    private static String require(Map<String, String> flags, String key) {
        String v = flags.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing required flag: --" + key);
        }
        return v;
    }

    private static void printUsage() {
        String[] usage = {
            "Usage: axiomatic <command> [flags]   (a flag whose value starts with -- is written --flag=value)",
            "",
            "  snapshot --repo <dir> --witness-dir <dir> --out <golden.axg> [--manifest <classpaths.tsv>] [--target android] [--unsealed-out <file.tsv>]",
            "      --allow-empty               allow a zero-witness APKSim seed",
            "",
            "  select   --repo <dir> --golden <golden.axg|.axb> [flags]",
            "      --target android            hash only the class output of that platform (as for snapshot)",
            "      --out <file>                the selected test ids, one per line",
            "      --verbose                   list every selected test with why it was selected",
            "      --manifest <classpaths.tsv> the test tasks (from axiom-export); also reports the selected tests",
            "                                  in heavy (ArchUnit) classes",
            "      --gradle-filter-out <file>  the selection for axiom-filter.init.gradle.kts (needs --manifest)",
            "      --gradle-tasks-out <file>   the test tasks that have a selected test (needs --manifest)",
            "      --heavy-out <file>          the selected tests in heavy classes, one per line, may be empty",
            "                                  (needs --manifest)",
            "      --build-status <file>       refuse (exit 3) unless the compile build succeeded (any failed",
            "                                  task refuses: write the stamp from a compile-only invocation)",
            "      --profile                   print internal selection phase timings, counts, and byte totals",
            "      --durations-out <file>      selected IDs and historical durations (microseconds) for sharding",
            "      --reasons-out <file>        per-task selected counts and historical durations by reason",
            "      --profile-out <file>        write selection phase timings as key=value lines (no local paths)",
            "",
            "  run      --manifest <classpaths.tsv> [flags]",
            "      --junit-xml <dir>           per-task XML for run or daemon",
            "      --prewarm <n>               daemon only, single-use forked workers",
            "      --tests <ALL|@file|id,id>   what to run (default ALL: every test of --golden)",
            "      --golden <golden.axg>       test durations for balancing, and the list behind ALL",
            "      --lane <all|fast|heavy>     all (default); heavy: only tests of heavy (ArchUnit) classes;",
            "                                  fast: everything else. Two jobs with fast and heavy run what all runs",
            "      --build-status <file>       refuse (exit 3) unless the compile build succeeded",
            "      --stop-build-daemons        stop the Gradle/Kotlin daemons and Gradle workers that are alive",
            "                                  (never one this run is part of) before sizing the workers",
            "      --threads <n>               exactly n workers",
            "      --max-workers <n>           at most n workers (also AXIOM_MAX_WORKERS); memory may give fewer",
            "      --worker-heap <size>        -Xmx of each worker (default 2g, reduced to 1g when memory is short)",
            "      --heavy-heap <size>         -Xmx of the worker for heavy classes (default 4g)",
            "      --memory-reserve <size>     memory to leave free (default 15% of what is available, at least 2g)",
            "      --memory-budget <size>      plan with at most this much memory (also AXIOM_MEMORY_BUDGET)",
            "      --isolated-retries <n>      how many classes that failed after others may be retried alone",
            "      --memory-log-seconds <s>    how often to log free memory during the run on Linux (default 30, 0 off)",
            "      --worker-jvm-args=<args>    extra JVM arguments for every worker",
            "      --in-process                run inside this JVM instead of forked workers (--forked is the default)",
            "      --allow-unmatched           exit 0 even if requested tests are on no module classpath (they do not run)",
            "      --reconcile-out <file>      write what became of every requested id (TSV, one row per --tests line):",
            "                                  passed, failed, skipped, aborted, covered_by_class, duplicate, other_lane,",
            "                                  filtered_out, unmatched, invalid or unaccounted",
            "      --strict-reconcile          exit 1 if a requested id is unmatched, invalid or unaccounted, even with",
            "                                  --allow-unmatched",
            "      --trace                     log every worker start, chunk and exit",
            "      --metrics-out <file>        write the run's numbers as key=value lines: time to the first failure,",
            "                                  when the normal workers and the heavy classes were done, worker JVM cost",
            "",
            "  attest --repo DIR --golden FILE --witness-dir DIR --pr ID --base-commit SHA --head-commit SHA --repo-id ID --suite NAME --out FILE",
            "  merge-batch --golden FILE --main-commit SHA --attestations FILE,... --heads SHA,... [--base-stores FILE,...] --repo-id ID --suite NAME --out TSV",
            "  merge-check --golden FILE --attestations FILE,... --trusted-batch TSV --repo-id ID --suite NAME --main-commit SHA",
            "              [--repo DIR [--manifest FILE] [--target NAME] --reused-out IDS]   (checks the compiled merge too)",
            "  verify   --repo <dir> --golden <golden.axg> --actual-witness-dir <dir> [--manifest <classpaths.tsv>] [--target android]",
            "      [--report-out <verify.json>]",
            "",
            "  audit    --manifest <classpaths.tsv> --golden <golden.axg|.axb> [flags]",
            "      Runs a sample of tests each alone in a fresh JVM with the recorder attached. Code a test",
            "      runs alone that its recorded witness lacks is a dependency the recording lost (exit 2).",
            "      --witness-dir <dir>         compare with raw witnesses instead of --golden",
            "      --sample <n>                how many tests (default 100); --seed <n> picks which (default 1)",
            "      --tests <@file|id,id>       these tests instead of a sample",
            "      --packages <a.b;c.d>        record and count only these packages (as given to the agent)",
            "      --jobs <n>                  isolated runs at a time (default: half the CPUs, at most 4)",
            "      --out <dir>                 keep missing.tsv, the isolated witnesses and the logs",
            "      --timeout-seconds <s>       give up on one test after this long (default 600)",
            "      --agent-jar, --boot-jar     the recorder to attach (default: this installation's)",
            "      --worker-jvm-args=<args>    extra JVM arguments for every worker",
            "",
            "  promote | apksim-promote --repo DIR --golden FILE --inventory IDS --build-status FILE",
            "      --target-revision SHA --results-revision FILE --out NEW_DIR",
            "      promote: --witness-dir DIR [--manifest FILE] [--target NAME]",
            "               [--pull-request]   (prototype: for later pushes of one pull request; no --inventory, tests may fail)",
            "      apksim-promote: --baseline FILE --deps FILE --target NAME --variant NAME --base-revision SHA",
            "          --diff-file FILE [--fresh-deps FILE --xml FILE_OR_DIR] [--required IDS]",
            "  apksim-baseline --golden FILE --deps FILE --base-revision SHA --target NAME --variant NAME --out FILE",
            "  apksim-select --repo DIR --golden FILE --deps FILE [--inventory IDS] [--out FILTER]",
            "      [--baseline FILE --base-revision SHA --target NAME --variant NAME] [--report FILE --target-revision SHA]",
            "      [--required IDS] [--max-cases N] [--max-time-ms N] [--durations TSV] [--strict-build-files --diff-file FILE]",
            "  apksim-verify --report FILE --xml FILE_OR_DIR --target-revision SHA [--compare IDS] [--strict|--report-only] [--wall-ms N] [--out FILE]",
            "  stage1   --repo <dir> [--graph <module-graph.tsv>] [--diff-file <patch>|--base <git-ref>|--changed <csv>]",
            "      [--golden <golden.axb|.axg>] [--plan-out <plan.json>] [--gradle-tasks-out <tasks.txt>]",
            "      [--export-task <name>] [--baseline-manifest <prev.tsv>] [--reused-manifest-out <out.tsv>]",
            "      [--expected-java-home <dir>]",
            "",
            "  Also: daemon, daemon-run, graph, pack, replay, delta, apply-delta, attest, merge-batch, merge-check, test-tasks.",
            "",
            "  Exit codes: 0 ok; 1 test failures, requested tests that did not run, incomplete verification or a",
            "              usage error; 2 verify found a soundness violation or audit an incomplete witness;",
            "              3 --build-status refused the build; 4 select --manifest: a selected test has no test task.",
        };
        for (String line : usage) System.err.println(line);
    }

    /** Selection reasons that do not come from the change under test: these tests run on every PR. */
    private static final Set<String> ALWAYS_RUN_REASONS = Set.of("UNSEALED", "PREVIOUSLY_FAILED", "EMPTY_WITNESS");

    public record WitnessRecord(String testId, boolean passed, boolean sealed, long durationUs, List<String> atoms) {}
    public record GoldenStore(Map<String, String> atoms, Map<String, WitnessRecord> tests) {}
    /**
     * @param classesGoneAtHead classes of selected tests that no longer exist at HEAD (deleted or renamed)
     * @param inheritedClasses {@code @Nested} classes that a test class at HEAD inherits
     */
    public record SelectionResult(
            Set<String> changedAtoms,
            Set<String> toRun,
            Set<String> toSkip,
            Map<String, List<String>> reasons,
            int totalTests,
            Set<String> classesGoneAtHead,
            Map<String, TaskEnvironmentAnalysis.TaskChangeDetail> taskChanges,
            Set<String> inheritedClasses) {
        public SelectionResult(Set<String> changedAtoms, Set<String> toRun, Set<String> toSkip,
                Map<String, List<String>> reasons, int totalTests) {
            this(changedAtoms, toRun, toSkip, reasons, totalTests, Set.of(), Map.of(), Set.of());
        }

        public SelectionResult(Set<String> changedAtoms, Set<String> toRun, Set<String> toSkip,
                Map<String, List<String>> reasons, int totalTests, Set<String> classesGoneAtHead) {
            this(changedAtoms, toRun, toSkip, reasons, totalTests, classesGoneAtHead, Map.of(), Set.of());
        }
    }
}
