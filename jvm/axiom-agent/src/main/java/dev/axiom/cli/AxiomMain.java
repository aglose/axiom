package dev.axiom.cli;

import dev.axiom.apksim.ApksimBridge;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.BytecodeSymbolGraph;
import dev.axiom.hash.DynamicAtoms;
import dev.axiom.merge.MergeQueueVerifier;
import dev.axiom.replay.CommitReplayOracle;
import dev.axiom.runner.AxiomDaemon;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.select.Stage1Selector;
import dev.axiom.store.AxiomBinaryStore;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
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
 * </pre>
 */
public final class AxiomMain {

    private AxiomMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            System.exit(1);
        }
        String cmd = args[0];
        Map<String, String> flags = parseFlags(args, 1);

        String target = flags.get("target");
        switch (cmd) {
            case "snapshot" -> runSnapshot(
                    Path.of(require(flags, "repo")),
                    Path.of(require(flags, "witness-dir")),
                    Path.of(require(flags, "out")),
                    target,
                    flags.containsKey("unsealed-out") ? Path.of(flags.get("unsealed-out")) : null);
            case "select" -> runSelect(
                    Path.of(require(flags, "repo")),
                    Path.of(require(flags, "golden")),
                    target,
                    flags.containsKey("verbose"),
                    flags.containsKey("out") ? Path.of(flags.get("out")) : null,
                    flags.containsKey("manifest") ? Path.of(flags.get("manifest")) : null,
                    flags.containsKey("gradle-filter-out") ? Path.of(flags.get("gradle-filter-out")) : null,
                    flags.containsKey("gradle-tasks-out") ? Path.of(flags.get("gradle-tasks-out")) : null);
            case "stage1" -> runStage1(
                    Path.of(require(flags, "repo")),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    flags.getOrDefault("changed", ""),
                    flags.getOrDefault("diff-file", ""),
                    flags.containsKey("graph") ? Path.of(flags.get("graph")) : null);
            case "graph" -> runGraph(
                    Path.of(require(flags, "repo")),
                    target);
            case "run" -> {
                // --retry-cwd is accepted and ignored: every worker now runs in its module's working directory
                if (flags.containsKey("isolated-retries")) {
                    System.setProperty("axiom.runner.isolated.retries", flags.get("isolated-retries"));
                }
                if (flags.containsKey("worker-jvm-args")) {
                    System.setProperty("axiom.worker.jvmargs", flags.get("worker-jvm-args"));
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
                AxiomRunner.RunSummary summary = runDirect(
                        Path.of(require(flags, "manifest")),
                        flags.getOrDefault("tests", "ALL"),
                        flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                        resolveThreads(flags));
                if (summary.failed() > 0) {
                    System.exit(1);
                }
            }
            case "daemon" -> AxiomDaemon.startServer(
                    Integer.parseInt(flags.getOrDefault("port", "47831")),
                    Path.of(require(flags, "manifest")),
                    flags.containsKey("golden") ? Path.of(flags.get("golden")) : null,
                    resolveThreads(flags));
            case "daemon-run" -> {
                int code = AxiomDaemon.sendRunRequest(
                        Integer.parseInt(flags.getOrDefault("port", "47831")),
                        flags.getOrDefault("tests", "ALL"),
                        "true".equalsIgnoreCase(flags.getOrDefault("reload", "false")));
                if (code != 0) System.exit(code);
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
                    flags.getOrDefault("base-commit", "main"),
                    target,
                    Path.of(require(flags, "out")));
            case "apksim-select" -> runApksimSelect(
                    Path.of(require(flags, "repo")),
                    Path.of(require(flags, "golden")),
                    Path.of(require(flags, "deps")),
                    target,
                    flags.containsKey("out") ? Path.of(flags.get("out")) : null,
                    flags.containsKey("strict-build-files"),
                    flags.containsKey("diff-file") ? Path.of(flags.get("diff-file")) : null);
            case "merge-check" -> runMergeCheck(
                    Path.of(require(flags, "golden")),
                    require(flags, "attestations"),
                    flags.getOrDefault("main-drift", ""));
            case "verify" -> {
                int violations = runVerify(
                        Path.of(require(flags, "repo")),
                        Path.of(require(flags, "golden")),
                        Path.of(require(flags, "actual-witness-dir")),
                        target);
                if (violations > 0) {
                    System.exit(2);
                }
            }
            default -> {
                System.err.println("Unknown command: " + cmd);
                printUsage();
                System.exit(1);
            }
        }
    }

    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target) throws IOException {
        runSnapshot(repo, witnessDir, outFile, target, null);
    }

    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target, Path unsealedOut)
            throws IOException {
        long t0 = System.nanoTime();
        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(repo, target);
        Map<String, String> atoms = stats.atoms();
        // The walk that hashed the repository has listed its source files: no second and third walk
        DynamicAtoms.RepoIndex sources = new DynamicAtoms.RepoIndex(repo, stats);
        WitnessSet witnessSet = settleWitnesses(witnessDir, sources);
        Map<String, WitnessRecord> witnesses = witnessSet.records();
        // Files, resources and services that tests looked up: hashed now, re-hashed from the working tree by `select`
        atoms.putAll(DynamicAtoms.compute(sources, witnessSet.dynamicAtoms(), stats));

        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
            w.write("#AXIOM-GOLDEN-V1\n");
            for (Map.Entry<String, String> e : atoms.entrySet()) {
                w.write("A\t" + e.getKey() + "\t" + e.getValue() + "\n");
            }
            for (WitnessRecord rec : witnesses.values()) {
                w.write("T\t" + rec.testId + "\t" + (rec.passed ? "1" : "0")
                        + "\t" + (rec.sealed ? "1" : "0") + "\t" + rec.durationUs + "\t"
                        + String.join(",", rec.atoms) + "\n");
            }
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom] Snapshot complete in %d ms: %d .class files, %d canonical atoms, %d test witnesses -> %s%n",
                elapsedMs, stats.classFileCount(), atoms.size(), witnesses.size(), outFile);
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
                sb.append(e.getKey()).append('\t').append(String.join("; ", e.getValue())).append('\n');
            }
            Files.writeString(unsealedOut, sb.toString(), StandardCharsets.UTF_8);
        }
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
        GoldenStore golden;
        AxiomCanonicalHasher.HashStats stats;
        // The repository is hashed while the golden store loads: neither needs the other
        try (AxiomCanonicalHasher.PendingHash hashing = AxiomCanonicalHasher.startHashingRepository(repo, target)) {
            golden = readGolden(goldenFile);
            stats = hashing.await();
        }
        Map<String, String> currentAtoms = stats.atoms();
        // FILE:/RES:/SVC: atoms exist only because a test looked that up; re-hash exactly those
        List<String> dynamicKeys = DynamicAtoms.dynamicKeys(golden.atoms);
        if (!dynamicKeys.isEmpty()) {
            currentAtoms.putAll(DynamicAtoms.compute(repo, dynamicKeys, stats));
        }

        // Changed: another hash than in the baseline, gone since, or new
        dev.axiom.store.AtomDiff.Changed diff = dev.axiom.store.AtomDiff.between(golden.atoms, currentAtoms);
        int missingFromCurrent = diff.missingFromCurrent();
        Set<String> changedAtoms = diff.atoms();
        if (golden.atoms.size() >= 100 && missingFromCurrent > golden.atoms.size() / 2) {
            System.err.printf(
                    "[axiom] WARNING: %d / %d baseline atoms are missing under --repo %s (%d .class files hashed). "
                            + "Check that --repo matches the workspace root used for `snapshot` (including sibling composites) and that modules are compiled.%n",
                    missingFromCurrent, golden.atoms.size(), repo.toAbsolutePath(), stats.classFileCount());
        }

        Set<String> toRun = new TreeSet<>();
        Map<String, List<String>> reasons = new TreeMap<>();

        // A test is impacted by each changed atom its witness holds. Few atoms change, so the
        // witnesses are scanned for them; an atom -> tests index of every atom is not needed.
        Set<String> changedLookup = new HashSet<>(changedAtoms);
        if (!changedLookup.isEmpty()) {
            for (WitnessRecord rec : golden.tests.values()) {
                Set<String> impactedBy = null;
                for (String atom : rec.atoms) {
                    if (changedLookup.contains(atom)) {
                        if (impactedBy == null) impactedBy = new TreeSet<>();
                        impactedBy.add(atom);
                    }
                }
                if (impactedBy != null) {
                    toRun.add(rec.testId);
                    // Each atom once, in ascending order
                    reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).addAll(impactedBy);
                }
            }
        }

        // Conservative soundness: any previously failed, unsealed, or zero-atom test MUST run.
        for (WitnessRecord rec : golden.tests.values()) {
            if (!rec.passed) {
                toRun.add(rec.testId);
                reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("PREVIOUSLY_FAILED");
            } else if (!rec.sealed) {
                toRun.add(rec.testId);
                reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("UNSEALED");
            } else if (rec.atoms.isEmpty()) {
                toRun.add(rec.testId);
                reasons.computeIfAbsent(rec.testId, k -> new ArrayList<>()).add("EMPTY_WITNESS");
            }
        }

        // Soundness: newly added or renamed @Test methods present in HEAD but absent from
        // baseline golden.atoms MUST always be scheduled to run.
        for (String curKey : dev.axiom.hash.AscendingMaps.keysWithPrefix(currentAtoms, "TDECL:")) {
            if (curKey.startsWith("TDECL:") && !golden.atoms.containsKey(curKey)) {
                String newTestId = curKey.substring("TDECL:".length());
                if (!golden.tests.containsKey(newTestId)) {
                    toRun.add(newTestId);
                    reasons.computeIfAbsent(newTestId, k -> new ArrayList<>()).add("NEW_TEST");
                }
            }
        }

        Set<String> toSkip = new TreeSet<>(golden.tests.keySet());
        toSkip.removeAll(toRun);
        return new SelectionResult(changedAtoms, toRun, toSkip, reasons, golden.tests.size());
    }

    private static void runSelect(
            Path repo,
            Path goldenFile,
            String target,
            boolean verbose,
            Path outFile,
            Path manifestFile,
            Path gradleFilterOut,
            Path gradleTasksOut)
            throws IOException {
        long t0 = System.nanoTime();
        SelectionResult res = computeSelection(repo, goldenFile, target);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        if (outFile != null) {
            if (outFile.getParent() != null) {
                Files.createDirectories(outFile.getParent());
            }
            Files.writeString(
                    outFile,
                    res.toRun.isEmpty() ? "" : String.join("\n", res.toRun) + "\n",
                    StandardCharsets.UTF_8);
        }
        if (gradleFilterOut != null || gradleTasksOut != null) {
            Map<String, AxiomRunner.ModuleClasspath> rows = manifestFile != null && Files.isRegularFile(manifestFile)
                    ? AxiomRunner.readManifest(manifestFile)
                    : Map.of();
            GradleFilter filter = buildGradleFilterForRows(res, AxiomRunner.indexTestClassRows(rows));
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
                                + " (unsealed, previously failed or no witness). `axiom snapshot` lists what unseals tests.%n",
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
        System.out.printf("  SKIP (proven) : %d (%.1f%% skipped)%n", res.toSkip.size(), skipPct);

        if (verbose || res.toRun.size() <= 30) {
            for (String test : res.toRun) {
                List<String> why = res.reasons.getOrDefault(test, List.of());
                String sample = why.size() > 3
                        ? String.join(", ", why.subList(0, 3)) + " (+" + (why.size() - 3) + " more)"
                        : String.join(", ", why);
                System.out.println("  -> RUN " + test + "  [" + sample + "]");
            }
        }
    }

    /**
     * @param lines content of the {@code --gradle-filter-out} file: {@code row<TAB>test id},
     *     or a bare test id when no test task has the class. The row is the Gradle project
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
            if (locs.isEmpty()) {
                lines.add(tid);
                unlocated++;
                continue;
            }
            boolean whole = false;
            for (AxiomRunner.ClassLocation loc : locs) {
                rowHasImpactedTest.merge(loc.moduleId(), !floorOnly, Boolean::logicalOr);
                if (spec.uniqueId() == null && !namesAMethod(index, loc.moduleId(), spec, methodNames)) {
                    whole = true;
                    lines.add(AxiomRunner.gradlePathOfKey(loc.moduleId()) + "\t" + spec.className());
                } else {
                    lines.add(AxiomRunner.gradlePathOfKey(loc.moduleId()) + "\t" + tid);
                }
            }
            if (whole) wholeClass++;
        }
        long floorOnlyRows = rowHasImpactedTest.values().stream().filter(v -> !v).count();
        return new GradleFilter(
                new ArrayList<>(lines), rowHasImpactedTest.size(), (int) floorOnlyRows, floorTests, wholeClass,
                new java.util.LinkedHashSet<>(rowHasImpactedTest.keySet()), unlocated);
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
            Path repo, Path goldenFile, String changedCsv, String diffFile, Path graphFile) throws IOException {
        long t0 = System.nanoTime();
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(repo, graphFile);
        GoldenStore golden = goldenFile != null && Files.isRegularFile(goldenFile) ? readGolden(goldenFile) : null;

        Map<String, String> diffs = new LinkedHashMap<>();
        if (!diffFile.isBlank() && Files.isRegularFile(Path.of(diffFile))) {
            String raw = Files.readString(Path.of(diffFile), StandardCharsets.UTF_8);
            String curFile = null;
            StringBuilder curBuf = new StringBuilder();
            for (String line : raw.split("\n")) {
                if (line.startsWith("diff --git ")) {
                    if (curFile != null) diffs.put(curFile, curBuf.toString());
                    curBuf.setLength(0);
                    String[] parts = line.split(" ");
                    curFile = parts.length >= 4 && parts[3].startsWith("b/") ? parts[3].substring(2) : null;
                } else {
                    curBuf.append(line).append('\n');
                }
            }
            if (curFile != null) diffs.put(curFile, curBuf.toString());
        } else if (!changedCsv.isBlank()) {
            for (String f : changedCsv.split(",")) {
                String trimmed = f.trim();
                if (!trimmed.isEmpty()) diffs.put(trimmed, "+        val bodyOnly = 1\n");
            }
        }

        Stage1Selector.Stage1Plan plan = Stage1Selector.plan(repo, graph, golden, diffs);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom] Stage-1 pre-compile plan in %d ms%n", elapsedMs);
        System.out.printf("  Composites    : %d total | COMPILE=%d %s | SKIP=%d %s%n",
                graph.composites().size(),
                plan.compositesToCompile().size(), plan.compositesToCompile(),
                plan.compositesSkipped().size(), plan.compositesSkipped());
        System.out.printf("  Modules       : %d total | COMPILE=%d %s | SKIP=%d %s%n",
                graph.modules().size(),
                plan.modulesToCompile().size(), plan.modulesToCompile(),
                plan.modulesSkipped().size(), plan.modulesSkipped());
        for (Stage1Selector.FileClassification fc : plan.classifications()) {
            System.out.printf("  File %-60s -> %-24s (module=%s)%n", fc.relPath(), fc.kind(), fc.moduleId());
        }
        if (!plan.candidateTests().isEmpty()) {
            System.out.printf("  Candidate tests from Golden Index: %d%n", plan.candidateTests().size());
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
     * and the memory available right now, applies the result, and returns the worker count.
     */
    private static int resolveThreads(Map<String, String> flags) {
        Integer threads = flags.containsKey("threads") ? Integer.valueOf(flags.get("threads")) : null;
        String heap = flags.containsKey("worker-heap") ? flags.get("worker-heap") : System.getProperty("axiom.worker.xmx");
        String heavy = flags.containsKey("heavy-heap") ? flags.get("heavy-heap") : System.getProperty("axiom.worker.heavy.xmx");
        long available = AxiomRunner.availableMemoryBytes();
        long reserve = -1L;
        if (flags.containsKey("memory-reserve")) {
            reserve = AxiomRunner.parseMemorySize(flags.get("memory-reserve"));
            if (reserve < 0L) {
                throw new IllegalArgumentException("--memory-reserve expects a size such as 4g or 512m, got: " + flags.get("memory-reserve"));
            }
        } else if (available > 0L) {
            // Daemons of the build that just ran are still alive and may grow: leave them room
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
        System.out.printf("[axiom-runner] Up to %d workers x -Xmx%s (%d CPUs%s; %s; classes that need more get -Xmx%s)%n",
                sizing.workers(), sizing.heap(), cpus, cap < cpus ? ", capped at " + cap + " workers" : "",
                sizing.reason(), sizing.heavyHeap());
        return sizing.workers();
    }

    private static AxiomRunner.RunSummary runDirect(Path manifest, String testsArg, Path goldenFile, int threads) throws Exception {
        List<String> testIds = AxiomRunner.parseTestsArg(testsArg);
        AxiomRunner.RunSummary s;
        long lowestBytes;
        long startBytes;
        try (AxiomRunner.MemoryWatch watch = new AxiomRunner.MemoryWatch()) {
            s = AxiomRunner.run(manifest, testIds, goldenFile, threads);
            lowestBytes = watch.lowestBytes();
            startBytes = watch.startBytes();
        }
        System.out.printf("[axiom-runner] %d tests executed (%d passed, %d failed) | setup=%d ms | exec=%d ms | total=%d ms (threads=%d)%n",
                s.passed() + s.failed(), s.passed(), s.failed(), s.setupMs(), s.execMs(), s.totalMs(), threads);
        if (lowestBytes > 0L) {
            // Page cache is not counted as used: it is given back before anything is killed
            double gib = 1024.0 * 1024.0 * 1024.0;
            System.out.printf("[axiom-runner] Memory: %.1f GiB available at the start, never less than %.1f GiB during the run%n",
                    startBytes / gib, lowestBytes / gib);
        }
        for (String n : s.notes()) {
            System.err.println("  NOTE: " + n);
        }
        for (String f : s.failures()) {
            System.err.println("  FAIL: " + f);
        }
        return s;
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

    private static void runMergeCheck(Path goldenFile, String attestationsCsv, String mainDriftCsv) throws IOException {
        long t0 = System.nanoTime();
        GoldenStore golden = readGolden(goldenFile);
        List<MergeQueueVerifier.PrAttestation> batch = new ArrayList<>();
        for (String p : attestationsCsv.split(",")) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) batch.add(MergeQueueVerifier.readAttestation(Path.of(trimmed)));
        }
        Map<String, Set<String>> driftByBase = new HashMap<>();
        if (!mainDriftCsv.isBlank()) {
            Set<String> driftAtoms = new TreeSet<>();
            for (String a : mainDriftCsv.split(",")) {
                if (!a.isBlank()) driftAtoms.add(a.trim());
            }
            for (MergeQueueVerifier.PrAttestation pr : batch) {
                driftByBase.put(pr.baseCommit(), driftAtoms);
            }
        }
        MergeQueueVerifier.MergeCheckResult res = MergeQueueVerifier.verifyBatch(golden, driftByBase, batch);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("[axiom-mq] Verified %d PRs in %d ms | disjoint=%s | REUSED=%d | MUST_RUN=%d%n",
                batch.size(), ms, res.disjoint(), res.testsReusedFromPrProofs().size(), res.testsToRunInMergeGroup().size());
        for (String t : res.testsToRunInMergeGroup()) {
            System.out.println("  -> MERGE_RUN " + t + " " + res.conflictReasons().getOrDefault(t, List.of()));
        }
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
        long t0 = System.nanoTime();
        SelectionResult sel = computeSelection(repo, goldenFile, target);
        Map<String, WitnessRecord> actual = readWitnessDir(witnessDir);
        Set<String> passed = new TreeSet<>();
        for (WitnessRecord rec : actual.values()) {
            if (rec.passed()) passed.add(rec.testId());
        }
        Set<String> newTests = new TreeSet<>();
        for (Map.Entry<String, List<String>> e : sel.reasons().entrySet()) {
            if (e.getValue().contains("NEW_TEST")) newTests.add(e.getKey());
        }
        MergeQueueVerifier.PrAttestation att = new MergeQueueVerifier.PrAttestation(
                prId, baseCommit, sel.changedAtoms(), passed, newTests);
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
        long t0 = System.nanoTime();
        List<String> changedFiles = new ArrayList<>();
        if (diffFile != null && Files.isRegularFile(diffFile)) {
            for (String line : Files.readAllLines(diffFile, StandardCharsets.UTF_8)) {
                if (line.startsWith("diff --git ")) {
                    String[] parts = line.split(" ");
                    if (parts.length >= 4 && parts[3].startsWith("b/")) {
                        changedFiles.add(parts[3].substring(2));
                    }
                }
            }
        }
        ApksimBridge.ApksimSelection sel = ApksimBridge.select(
                repo, goldenFile, apksimDepsFile, target, strictBuildFiles, changedFiles);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (outFile != null) {
            if (outFile.getParent() != null) Files.createDirectories(outFile.getParent());
            Files.writeString(outFile, sel.amInstrumentClassArg(), StandardCharsets.UTF_8);
        }
        int total = sel.selectedTests().size() + sel.skippedTests().size();
        double skipPct = total == 0 ? 0.0 : (100.0 * sel.skippedTests().size() / total);
        System.out.printf(
                "[axiom-apksim] Selected in %d ms | changedClasses=%d | RUN=%d | SKIP=%d (%.1f%%)%s%n",
                ms, sel.changedClasses().size(), sel.selectedTests().size(), sel.skippedTests().size(), skipPct,
                sel.fullSuiteFallback() ? (" | FALLBACK=" + sel.fallbackReason()) : "");
        if (!sel.amInstrumentClassArg().isEmpty()) {
            System.out.println("  -e class " + sel.amInstrumentClassArg());
        }
        return sel;
    }

    private static int runVerify(Path repo, Path goldenFile, Path actualWitnessDir, String target) throws IOException {
        SelectionResult res = computeSelection(repo, goldenFile, target);
        Map<String, WitnessRecord> actual = readWitnessDir(actualWitnessDir);

        int violations = 0;
        for (String skipped : res.toSkip) {
            WitnessRecord rec = actual.get(skipped);
            if (rec != null && !rec.passed) {
                violations++;
                System.err.println("[axiom] P0 SOUNDNESS VIOLATION: Skipped test FAILED -> " + skipped);
            }
        }
        System.out.printf("[axiom] Shadow verification: %d skipped tests checked, %d soundness violations%n",
                res.toSkip.size(), violations);
        return violations;
    }

    public static GoldenStore readGolden(Path goldenFile) throws IOException {
        if (goldenFile.toString().endsWith(".axb")) {
            return AxiomBinaryStore.readGoldenStore(goldenFile);
        }
        Map<String, String> atoms = new HashMap<>();
        Map<String, WitnessRecord> tests = new TreeMap<>();
        try (BufferedReader r = Files.newBufferedReader(goldenFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", -1);
                if ("A".equals(parts[0]) && parts.length >= 3) {
                    atoms.put(parts[1], parts[2]);
                } else if ("T".equals(parts[0]) && parts.length >= 6) {
                    List<String> atomList = parts[5].isEmpty()
                            ? List.of()
                            : List.of(parts[5].split(","));
                    tests.put(parts[1], new WitnessRecord(
                            parts[1],
                            "1".equals(parts[2]),
                            "1".equals(parts[3]),
                            Long.parseLong(parts[4]),
                            atomList));
                }
            }
        }
        return new GoldenStore(atoms, tests);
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
            int testsWithTrackedLookups) {}

    private static final class RawWitness {
        boolean passed = true;
        long durationUs;
        final TreeSet<String> atoms = new TreeSet<>();
        final TreeSet<String> taints = new TreeSet<>();
        final TreeSet<String> lookups = new TreeSet<>();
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
    private static Map<String, RawWitness> readWitnessFile(Path f) throws IOException {
        Map<String, RawWitness> raws = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                String testId = extractJsonString(line, "\"test\":\"");
                if (testId == null) continue;
                RawWitness raw = raws.computeIfAbsent(testId, k -> new RawWitness());
                raw.passed &= line.contains("\"passed\":true");
                raw.durationUs = Math.max(raw.durationUs, extractJsonLong(line, "\"duration_us\":"));
                raw.atoms.addAll(extractJsonStringArray(line, "\"atoms\":["));
                raw.taints.addAll(extractJsonStringArray(line, "\"taints\":["));
                raw.lookups.addAll(extractJsonStringArray(line, "\"lookups\":["));
                if (!line.contains("\"sealed\":true") && !line.contains("\"taints\":[\"")) {
                    raw.taints.add("UNSEALED_BY_RECORDER"); // witness from an agent that gives no reason
                }
            }
        }
        return raws;
    }

    private static WitnessSet settleWitnesses(Path witnessDir, DynamicAtoms.RepoIndex index) throws IOException {
        Map<String, RawWitness> raws = new TreeMap<>();
        if (Files.exists(witnessDir)) {
            List<Path> files = new ArrayList<>();
            if (Files.isRegularFile(witnessDir)) {
                files.add(witnessDir);
            } else {
                try (var stream = Files.walk(witnessDir)) {
                    stream.filter(p -> p.toString().endsWith(".jsonl")).forEach(files::add);
                }
            }
            Collections.sort(files);
            // Files are parsed in parallel. Merging the witnesses of a test is a union of sets, an
            // AND and a maximum: the result does not depend on the order, which is kept anyway.
            List<Map<String, RawWitness>> perFile;
            try {
                perFile = files.parallelStream()
                        .map(f -> {
                            try {
                                return readWitnessFile(f);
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
                    }
                }
            }
        }

        Map<String, DynamicAtoms.Resolution> resolved = new HashMap<>();
        Map<String, WitnessRecord> records = new TreeMap<>();
        Map<String, List<String>> unsealedTests = new TreeMap<>();
        Set<String> dynamicAtoms = new TreeSet<>();
        int testsWithTrackedLookups = 0;

        for (Map.Entry<String, RawWitness> e : raws.entrySet()) {
            RawWitness raw = e.getValue();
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
            boolean sealed = reasons.isEmpty();
            if (!sealed) {
                unsealedTests.put(e.getKey(), reasons);
            } else if (!raw.lookups.isEmpty()) {
                testsWithTrackedLookups++;
            }
            records.put(e.getKey(), new WitnessRecord(e.getKey(), raw.passed, sealed, raw.durationUs, new ArrayList<>(raw.atoms)));
        }
        return new WitnessSet(records, unsealedTests, dynamicAtoms, testsWithTrackedLookups);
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
        System.err.println("Usage: axiom <snapshot|select|verify> [flags]");
        System.err.println("  snapshot --repo <dir> --witness-dir <dir> --out <golden.axg> [--unsealed-out <file.tsv>]");
        System.err.println("  select   --repo <dir> --golden <golden.axg> [--verbose]");
        System.err.println("  verify   --repo <dir> --golden <golden.axg> --actual-witness-dir <dir>");
    }

    /** Selection reasons that do not come from the change under test: these tests run on every PR. */
    private static final Set<String> ALWAYS_RUN_REASONS = Set.of("UNSEALED", "PREVIOUSLY_FAILED", "EMPTY_WITNESS");

    public record WitnessRecord(String testId, boolean passed, boolean sealed, long durationUs, List<String> atoms) {}
    public record GoldenStore(Map<String, String> atoms, Map<String, WitnessRecord> tests) {}
    public record SelectionResult(
            Set<String> changedAtoms,
            Set<String> toRun,
            Set<String> toSkip,
            Map<String, List<String>> reasons,
            int totalTests) {}
}
