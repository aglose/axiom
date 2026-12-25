package dev.axiom.cli;

import dev.axiom.cli.AxiomMain.WitnessRecord;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * {@code axiom audit}: is everything a test runs in its witness?
 *
 * <p>Witnesses are recorded while many tests share a JVM, where a value computed once (by a
 * static initializer, a lazy, a cache) is read by later tests without its code running again.
 * Whether the recorder attributed that code to every test that depends on it cannot be seen
 * from the witnesses themselves. It can be measured: a test that runs <em>alone in a fresh
 * JVM</em> has to run all of it itself. So the audit runs a sample of tests one per JVM with
 * the recorder attached and compares. Code the test ran alone that its recorded witness lacks
 * is a dependency the recording lost: a change to it would not select the test.
 *
 * <p>This needs no mutation and no failing test. It is the check that showed how wide the
 * cached-state gap of v0.3.5 was (177 of 180 sampled tests on a 3,679-test suite).
 */
public final class WitnessAudit {

    /** Exit code when a sampled test ran code its witness lacks; the same as a {@code verify} violation. */
    public static final int EXIT_INCOMPLETE = 2;

    private WitnessAudit() {}

    /** What one test recorded when it ran alone. */
    public record Isolated(Set<String> atoms, boolean passed) {}

    /** Runs one test alone in a fresh JVM; null when it did not run or left no witness. */
    public interface IsolatedRunner {
        Isolated run(int index, String testId) throws Exception;
    }

    /** A test and the code it ran alone that its recorded witness does not have. */
    public record Finding(String testId, List<String> missing) {}

    /**
     * @param candidates how many tests could be audited: recorded as passed and sealed
     * @param audited tests that ran alone, passed and were compared
     * @param failedAlone tests that pass in the shared run and fail alone: they depend on state another test leaves
     * @param notRun tests the isolated run produced no witness for
     */
    public record Report(
            int candidates,
            List<String> audited,
            List<Finding> findings,
            List<String> failedAlone,
            List<String> notRun) {

        public int missingAtoms() {
            int n = 0;
            for (Finding f : findings) n += f.missing().size();
            return n;
        }

        /**
         * 2 if a test ran code its witness lacks; 1 if the audit checked less than it was asked
         * to (no test compared, or a test left no witness to compare: a timeout, an unknown id);
         * 0 when every test asked for was compared and complete. A test that fails alone is
         * reported but does not fail the audit: its run took another path.
         */
        public int exitCode() {
            if (!findings.isEmpty()) return EXIT_INCOMPLETE;
            return audited.isEmpty() || !notRun.isEmpty() ? 1 : 0;
        }
    }

    /**
     * Tests whose witness decides whether they are skipped: an unsealed test and one that
     * failed run on every PR whatever their witness says. Sorted, so a sample only depends on
     * the seed.
     */
    static List<String> candidates(Map<String, WitnessRecord> shared) {
        List<String> out = new ArrayList<>();
        for (WitnessRecord r : shared.values()) {
            if (r.passed() && r.sealed()) out.add(r.testId());
        }
        Collections.sort(out);
        return out;
    }

    /** {@code n} of the candidates, the same ones for the same seed; all of them when there are no more than {@code n}. */
    static List<String> sample(List<String> sortedCandidates, int n, long seed) {
        if (n >= sortedCandidates.size()) return new ArrayList<>(sortedCandidates);
        List<String> shuffled = new ArrayList<>(sortedCandidates);
        Collections.shuffle(shuffled, new Random(seed));
        List<String> out = new ArrayList<>(shuffled.subList(0, Math.max(0, n)));
        Collections.sort(out);
        return out;
    }

    /** {@code com.foo;com.bar} or {@code com/foo,com/bar} as internal-name prefixes that end in a slash. */
    static List<String> packagePrefixes(String packages) {
        List<String> out = new ArrayList<>();
        if (packages == null) return out;
        for (String p : packages.split("[;:,]")) {
            String norm = p.trim().replace('.', '/');
            if (norm.isEmpty()) continue;
            out.add(norm.endsWith("/") ? norm : norm + "/");
        }
        return out;
    }

    /**
     * Which atoms of an isolated run count when the recorded witness lacks them: executed code
     * ({@code M:}, {@code H:}), of the given packages if any were named, and, when the golden
     * store is known, only what the store hashes. A class the store has no hash for (the JDK,
     * a library jar outside the repository) cannot select a test however complete the witness.
     *
     * @param hashedAtoms the atom keys of the golden store, or null when auditing raw witnesses
     */
    static Predicate<String> counted(Set<String> hashedAtoms, List<String> packagePrefixes) {
        return atom -> {
            if (!atom.startsWith("M:") && !atom.startsWith("H:")) return false;
            if (hashedAtoms != null && !hashedAtoms.contains(atom)) return false;
            if (packagePrefixes.isEmpty()) return true;
            for (String prefix : packagePrefixes) {
                if (atom.startsWith(prefix, 2)) return true;
            }
            return false;
        };
    }

    /** Runs every test of {@code tests} alone, {@code jobs} at a time, and compares with {@code shared}. */
    static Report audit(
            Map<String, WitnessRecord> shared,
            int candidates,
            List<String> tests,
            Predicate<String> counted,
            IsolatedRunner runner,
            int jobs) throws Exception {
        List<Future<Isolated>> runs = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, jobs), r -> {
            Thread t = new Thread(r, "axiom-audit");
            t.setDaemon(true);
            return t;
        });
        try {
            for (int i = 0; i < tests.size(); i++) {
                final int index = i;
                runs.add(pool.submit(() -> runner.run(index, tests.get(index))));
            }
            List<String> audited = new ArrayList<>();
            List<Finding> findings = new ArrayList<>();
            List<String> failedAlone = new ArrayList<>();
            List<String> notRun = new ArrayList<>();
            for (int i = 0; i < tests.size(); i++) {
                String id = tests.get(i);
                Isolated alone = runs.get(i).get();
                WitnessRecord recorded = shared.get(id);
                if (alone == null || recorded == null) {
                    notRun.add(id);
                } else if (!alone.passed()) {
                    // It took another path than in the shared run: its atoms say nothing about the witness
                    failedAlone.add(id);
                } else {
                    audited.add(id);
                    Set<String> have = new java.util.HashSet<>(recorded.atoms());
                    List<String> missing = new ArrayList<>();
                    for (String atom : alone.atoms()) {
                        if (!have.contains(atom) && counted.test(atom)) missing.add(atom);
                    }
                    if (!missing.isEmpty()) {
                        Collections.sort(missing);
                        findings.add(new Finding(id, missing));
                    }
                }
            }
            findings.sort(Comparator.comparingInt((Finding f) -> -f.missing().size()).thenComparing(Finding::testId));
            return new Report(candidates, audited, findings, failedAlone, notRun);
        } finally {
            pool.shutdownNow();
        }
    }

    /** {@code M:com/foo/Bar#baz()V} and {@code H:com/foo/Bar} give {@code com/foo/Bar}. */
    static String classOf(String atom) {
        int hash = atom.indexOf('#');
        return atom.substring(2, hash < 0 ? atom.length() : hash);
    }

    static void print(Report report, PrintStream out) {
        int complete = report.audited().size() - report.findings().size();
        out.printf("[axiom-audit] %d tests run alone and compared: %d have every atom they ran alone, %d ran code their witness lacks (%d atoms)%n",
                report.audited().size(), complete, report.findings().size(), report.missingAtoms());
        if (!report.findings().isEmpty()) {
            Map<String, Integer> byClass = new TreeMap<>();
            for (Finding f : report.findings()) {
                Set<String> classes = new TreeSet<>();
                for (String atom : f.missing()) classes.add(classOf(atom));
                for (String c : classes) byClass.merge(c, 1, Integer::sum);
            }
            out.println("  classes whose code is missing, by number of tests:");
            byClass.entrySet().stream()
                    .sorted((x, y) -> y.getValue() - x.getValue())
                    .limit(15)
                    .forEach(e -> out.printf("    %6d  %s%n", e.getValue(), e.getKey()));
            out.println("  tests with the most missing atoms:");
            for (Finding f : report.findings().subList(0, Math.min(10, report.findings().size()))) {
                out.printf("    %6d  %s  (%s%s)%n", f.missing().size(), f.testId(), f.missing().get(0),
                        f.missing().size() > 1 ? ", ..." : "");
            }
        }
        if (!report.failedAlone().isEmpty()) {
            out.printf("[axiom-audit] %d tests pass in the recorded run and fail alone (they need state another test leaves): not compared%n",
                    report.failedAlone().size());
            for (String id : report.failedAlone().subList(0, Math.min(10, report.failedAlone().size()))) {
                out.println("    " + id);
            }
        }
        if (!report.notRun().isEmpty()) {
            out.printf("[axiom-audit] %d tests left no witness when run alone (see the logs under --out), first: %s%n",
                    report.notRun().size(), report.notRun().get(0));
        }
        if (report.findings().isEmpty() && report.exitCode() != 0) {
            out.println(report.audited().isEmpty()
                    ? "[axiom-audit] No test was compared: the audit checked nothing (exit code 1)"
                    : "[axiom-audit] Not every test asked for was compared (exit code 1)");
        }
    }

    /** {@code missing.tsv} (test id, atom), {@code failed-alone.txt} and {@code not-run.txt}. */
    static void writeDetails(Report report, Path dir) throws IOException {
        Files.createDirectories(dir);
        StringBuilder sb = new StringBuilder("# test id\tatom the test ran alone that its recorded witness lacks\n");
        for (Finding f : report.findings()) {
            for (String atom : f.missing()) sb.append(f.testId()).append('\t').append(atom).append('\n');
        }
        Files.writeString(dir.resolve("missing.tsv"), sb.toString(), StandardCharsets.UTF_8);
        Files.write(dir.resolve("failed-alone.txt"), report.failedAlone(), StandardCharsets.UTF_8);
        Files.write(dir.resolve("not-run.txt"), report.notRun(), StandardCharsets.UTF_8);
    }

    // ---- The isolated runs ------------------------------------------------------------------

    /** Each test in its own {@code axiom run} with one worker JVM, which carries the recording agent. */
    static final class ForkedRunner implements IsolatedRunner {
        private final Path manifest;
        private final Path work;
        private final Path agentJar;
        private final Path bootJar;
        private final List<String> packagePrefixes;
        private final String extraJvmArgs;
        private final long timeoutSeconds;

        ForkedRunner(Path manifest, Path work, Path agentJar, Path bootJar, List<String> packagePrefixes,
                String extraJvmArgs, long timeoutSeconds) throws IOException {
            this.manifest = manifest;
            this.work = work;
            this.agentJar = agentJar;
            this.bootJar = bootJar;
            this.packagePrefixes = packagePrefixes;
            this.extraJvmArgs = extraJvmArgs;
            this.timeoutSeconds = timeoutSeconds;
            Files.createDirectories(work.resolve("ids"));
            Files.createDirectories(work.resolve("witness"));
            Files.createDirectories(work.resolve("logs"));
        }

        /** The {@code axiom run} of one test; the witness goes to {@code witness}. */
        List<String> command(Path idFile, Path witness) {
            StringBuilder agent = new StringBuilder("-javaagent:").append(agentJar)
                    .append("=boot=").append(bootJar).append(",out=").append(witness)
                    // What a test loads without running depends on what the JVM had loaded: only alone it loads it all
                    .append(",loads=false");
            if (!packagePrefixes.isEmpty()) {
                agent.append(",packages=").append(String.join(";", packagePrefixes));
            }
            String jvmArgs = extraJvmArgs == null || extraJvmArgs.isBlank() ? agent.toString() : extraJvmArgs.trim() + " " + agent;
            List<String> cmd = new ArrayList<>();
            cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            cmd.add("-cp");
            cmd.add(agentJar.toString());
            cmd.add("dev.axiom.cli.AxiomMain");
            cmd.add("run");
            cmd.add("--manifest");
            cmd.add(manifest.toString());
            // A file: a test name may hold commas and spaces
            cmd.add("--tests");
            cmd.add("@" + idFile);
            cmd.add("--threads");
            cmd.add("1");
            cmd.add("--worker-jvm-args=" + jvmArgs);
            return cmd;
        }

        @Override
        public Isolated run(int index, String testId) throws Exception {
            Path idFile = work.resolve("ids").resolve(index + ".txt");
            Path witness = work.resolve("witness").resolve(index + ".jsonl");
            Path log = work.resolve("logs").resolve(index + ".log");
            Files.writeString(idFile, testId + "\n", StandardCharsets.UTF_8);
            Files.deleteIfExists(witness);
            Process process = new ProcessBuilder(command(idFile, witness))
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                Files.writeString(log, "\n[axiom-audit] stopped after " + timeoutSeconds + " s\n",
                        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
                return null;
            }
            if (!Files.isRegularFile(witness)) return null;
            WitnessRecord record = AxiomMain.readWitnessDir(witness).get(testId);
            if (record == null) return null;
            return new Isolated(new java.util.HashSet<>(record.atoms()), process.exitValue() == 0 && record.passed());
        }
    }

    /** The jar this class was loaded from, or null when it runs from a class directory. */
    private static Path ownJar() {
        try {
            Path p = Path.of(WitnessAudit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(p) ? p : null;
        } catch (URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    /** {@code axiom-boot.jar} of the install or the checkout the agent jar belongs to. */
    private static Path bootJarFor(Path agentJar) {
        List<Path> places = new ArrayList<>();
        places.add(agentJar.resolveSibling("axiom-boot.jar")); // libexec/
        Path libs = agentJar.getParent(); // jvm/axiom-agent/build/libs in a checkout
        if (libs != null && libs.getParent() != null && libs.getParent().getParent() != null) {
            Path jvm = libs.getParent().getParent().getParent();
            if (jvm != null) places.add(jvm.resolve("axiom-boot/build/libs/axiom-boot.jar"));
        }
        String home = System.getenv("AXIOM_HOME");
        if (home != null && !home.isBlank()) {
            places.add(Path.of(home, "libexec", "axiom-boot.jar"));
            places.add(Path.of(home, "jvm", "axiom-boot", "build", "libs", "axiom-boot.jar"));
        }
        for (Path p : places) {
            if (Files.isRegularFile(p)) return p.toAbsolutePath().normalize();
        }
        return null;
    }

    private static boolean hasWhitespace(Path p) {
        return p.toString().chars().anyMatch(Character::isWhitespace);
    }

    private static int positiveInt(Map<String, String> flags, String flag, int fallback) {
        if (!flags.containsKey(flag)) return fallback;
        try {
            int v = Integer.parseInt(flags.get(flag).trim());
            if (v > 0) return v;
        } catch (NumberFormatException ignored) {
            // falls through
        }
        throw new IllegalArgumentException("--" + flag + " expects a positive number, got: " + flags.get(flag));
    }

    /** {@code axiom audit}; see {@code printUsage} of {@link AxiomMain} for the flags. */
    public static int run(Map<String, String> flags) throws Exception {
        if (!flags.containsKey("manifest")) throw new IllegalArgumentException("Missing required flag: --manifest");
        Path manifest = Path.of(flags.get("manifest")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(manifest)) {
            throw new IllegalArgumentException("--manifest " + manifest + " does not exist");
        }
        if (flags.containsKey("golden") == flags.containsKey("witness-dir")) {
            throw new IllegalArgumentException(
                    "audit compares with recorded witnesses: pass --golden <golden.axg|.axb> or --witness-dir <dir>");
        }
        int sampleSize = positiveInt(flags, "sample", 100);
        int jobs = positiveInt(flags, "jobs", Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
        long timeoutSeconds = positiveInt(flags, "timeout-seconds", 600);
        long seed = 1L;
        if (flags.containsKey("seed")) {
            try {
                seed = Long.parseLong(flags.get("seed").trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--seed expects a number, got: " + flags.get("seed"));
            }
        }
        List<String> packages = packagePrefixes(flags.get("packages"));

        Path agentJar = flags.containsKey("agent-jar") ? Path.of(flags.get("agent-jar")).toAbsolutePath().normalize() : ownJar();
        if (agentJar == null || !Files.isRegularFile(agentJar)) {
            throw new IllegalArgumentException("cannot find axiom-agent-all.jar"
                    + (agentJar == null ? "" : " at " + agentJar) + ": pass --agent-jar <file>");
        }
        Path bootJar = flags.containsKey("boot-jar") ? Path.of(flags.get("boot-jar")).toAbsolutePath().normalize() : bootJarFor(agentJar);
        if (bootJar == null || !Files.isRegularFile(bootJar)) {
            throw new IllegalArgumentException("cannot find axiom-boot.jar"
                    + (bootJar == null ? " next to " + agentJar : " at " + bootJar) + ": pass --boot-jar <file>");
        }

        Map<String, WitnessRecord> shared;
        Set<String> hashedAtoms = null;
        if (flags.containsKey("golden")) {
            Path golden = Path.of(flags.get("golden"));
            if (!Files.isRegularFile(golden)) throw new IllegalArgumentException("--golden " + golden + " does not exist");
            AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
            shared = store.tests();
            hashedAtoms = store.atoms().keySet();
        } else {
            Path dir = Path.of(flags.get("witness-dir"));
            if (!Files.exists(dir)) throw new IllegalArgumentException("--witness-dir " + dir + " does not exist");
            // Lookups are not settled here: a test that read a file counts as unsealed and is not sampled
            shared = AxiomMain.readWitnessDir(dir);
        }

        List<String> candidates = candidates(shared);
        List<String> tests;
        String what;
        if (flags.containsKey("tests")) {
            tests = new ArrayList<>(new java.util.LinkedHashSet<>(dev.axiom.runner.AxiomRunner.parseTestsArg(flags.get("tests"))));
            if (tests.size() == 1 && "ALL".equalsIgnoreCase(tests.get(0))) tests = new ArrayList<>(candidates);
            what = tests.size() + " named tests";
        } else {
            tests = sample(candidates, sampleSize, seed);
            what = tests.size() < candidates.size()
                    ? "a sample of " + tests.size() + " (seed " + seed + ")"
                    : "all " + tests.size();
        }
        if (tests.isEmpty()) {
            System.err.println("[axiom-audit] No test to audit: the recorded witnesses hold no test that passed and is sealed");
            return 1;
        }

        boolean keep = flags.containsKey("out");
        Path work = keep
                ? Files.createDirectories(Path.of(flags.get("out"))).toAbsolutePath().normalize()
                : Files.createTempDirectory("axiom-audit-");
        // Worker JVM arguments are split at spaces
        if (hasWhitespace(work)) {
            throw new IllegalArgumentException("--out must be a path without spaces, got: " + work);
        }
        if (hasWhitespace(agentJar) || hasWhitespace(bootJar)) {
            agentJar = Files.copy(agentJar, work.resolve("axiom-agent-all.jar"), StandardCopyOption.REPLACE_EXISTING);
            bootJar = Files.copy(bootJar, work.resolve("axiom-boot.jar"), StandardCopyOption.REPLACE_EXISTING);
        }

        System.out.printf("[axiom-audit] %d recorded tests, %d of them passed and sealed; running %s alone, %d at a time%n",
                shared.size(), candidates.size(), what, jobs);
        long t0 = System.nanoTime();
        Report report;
        try {
            ForkedRunner runner = new ForkedRunner(manifest, work, agentJar, bootJar, packages,
                    flags.get("worker-jvm-args"), timeoutSeconds);
            report = audit(shared, candidates.size(), tests, counted(hashedAtoms, packages), runner, jobs);
            print(report, System.out);
            if (keep) {
                writeDetails(report, work);
                System.out.println("[axiom-audit] Details: " + work.resolve("missing.tsv"));
            } else if (!report.findings().isEmpty() || !report.notRun().isEmpty()) {
                System.out.println("[axiom-audit] Pass --out <dir> to keep every missing atom, the isolated witnesses and the logs");
            }
        } finally {
            if (!keep) deleteTree(work);
        }
        System.out.printf("[axiom-audit] Done in %.1f s%n", (System.nanoTime() - t0) / 1e9);
        return report.exitCode();
    }

    private static void deleteTree(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // a temporary directory: the system removes it eventually
        }
    }
}
