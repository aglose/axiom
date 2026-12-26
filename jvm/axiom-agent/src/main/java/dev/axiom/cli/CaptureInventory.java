package dev.axiom.cli;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.axiom.runner.AxiomRunner;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Results observed by Gradle, independently of the worker agent. Reconcile before merging retries,
 * parameterized invocations or tasks. A missing witness must not disappear from both sides of verify.
 * Non-Gradle capture sources (and older directories) have no Gradle ledger.
 */
final class CaptureInventory {
    private static final String RECAPTURE = "Run the capture again into an empty witness directory.";
    /** What Gradle calls the result of a class whose setup or teardown failed. No test has these names. */
    private static final Set<String> CLASS_RESULTS = Set.of("classMethod", "initializationError", "executionError");
    private static final Set<String> SUPPORTED_ENGINES =
            Set.of("junit-jupiter", "junit-vintage", "archunit", "junit-platform-suite");

    private enum State { PASSED, FAILED, SKIPPED }

    private record Key(String id, State state) {}

    private static final class Result {
        final String cls, name;
        final State state;
        boolean used;

        Result(String cls, String name, State state) {
            this.cls = cls;
            this.name = name;
            this.state = state;
        }

        String id() {
            return cls + "#" + name;
        }
    }

    /** @param key what Gradle would call the test; @param classes candidates, best first */
    private record Witness(String id, boolean passed, String key, List<String> classes, boolean uniqueId,
            boolean supportedEngine) {
        /** The one witness of a TestNG class, a Spock spec or a Kotest spec. */
        boolean isWholeClass() {
            return !uniqueId && id.indexOf('#') < 0;
        }
    }

    /**
     * What the witnesses alone do not show.
     *
     * @param failedTests recorded tests for which Gradle reported a failure that their witness lacks
     * @param unsealed recorded tests whose result could not be told from others, with the reason
     * @param failedClasses classes whose setup or teardown failed, with Gradle's name for the result
     * @param unrecordedClasses classes with a result that may belong to a test without a witness
     */
    record Reconciliation(Map<String, String> unsealed, Set<String> failedTests, Map<String, String> failedClasses,
            Set<String> unrecordedClasses) {
        Reconciliation() {
            this(new TreeMap<>(), new TreeSet<>(), new TreeMap<>(), new TreeSet<>());
        }

        synchronized void addClasses(Reconciliation other) {
            failedClasses.putAll(other.failedClasses);
            unrecordedClasses.addAll(other.unrecordedClasses);
        }
    }

    private final List<Result> results = new ArrayList<>();
    private final List<Witness> witnesses = new ArrayList<>();
    private final Path file;
    private boolean parallel;
    private String directory, task;

    private CaptureInventory(Path file) {
        this.file = file;
    }

    /**
     * The manifest rows whose task this capture ran. Without its row in the baseline, every test of the
     * other tasks is a new member for {@code select} and runs.
     */
    static Map<String, AxiomRunner.ModuleClasspath> checkTasks(Path root, Map<String, AxiomRunner.ModuleClasspath> rows)
            throws IOException {
        if (rows.isEmpty() || !Files.isDirectory(root)) return rows;
        var seen = new HashSet<String>();
        var skipped = new HashSet<String>();
        boolean requested = false;
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(f -> f.toString().endsWith(".jsonl.expected")).toList()) {
                String[] fields = expectation(path);
                requested |= fields.length == 3 && fields[2].equals("REQUESTED");
                (fields[0].equals("SKIPPED") ? skipped : seen).add(new CaptureInventory(path).decode(fields[1]));
            }
        }
        if (seen.isEmpty() && skipped.isEmpty()) return rows; // not from the shadow init script
        var captured = new LinkedHashMap<String, AxiomRunner.ModuleClasspath>();
        var notRun = new ArrayList<String>();
        var turnedOff = new ArrayList<String>();
        for (var row : rows.entrySet()) {
            var task = row.getValue();
            String identity = task.moduleDir() == null ? "" : task.moduleDir().toAbsolutePath() + "\n" + task.taskName();
            if (seen.contains(identity)) captured.put(row.getKey(), task);
            else (skipped.contains(identity) ? turnedOff : notRun).add(task.taskPath());
        }
        if (requested && !notRun.isEmpty()) {
            throw new IOException("axiom.export.tasks names " + sample(notRun) + ", but the capture did not run "
                    + (notRun.size() == 1 ? "it" : "them") + ". Add the missing test tasks to the capture command, or"
                    + " take them out of axiom.export.tasks.");
        }
        if (captured.isEmpty()) {
            throw new IOException("The capture ran none of the manifest's test tasks: " + sample(rows.values().stream()
                    .map(AxiomRunner.ModuleClasspath::taskPath).toList()) + ". Export the manifest in the capture build.");
        }
        notRun.addAll(turnedOff);
        if (!notRun.isEmpty()) {
            System.err.println("[axiom] WARNING: the manifest has " + notRun.size() + " test task(s) that the capture did not"
                    + " run: " + sample(notRun) + ". Their tests will always be selected. Run them in the capture, or"
                    + " export only the captured tasks with -Daxiom.export.tasks.");
        }
        return captured;
    }

    private static String[] expectation(Path path) throws IOException {
        String[] fields = Files.readString(path).split("\t", -1);
        if (fields.length != 2 && fields.length != 3) throw new IOException("Invalid task expectation in " + path + ". " + RECAPTURE);
        return fields;
    }

    static void checkDirectory(Path root) throws IOException {
        var problems = new ArrayList<String>();
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".jsonl.expected")) {
                    String state = expectation(path)[0];
                    if (Set.of("NO-SOURCE", "EXCLUDED", "SKIPPED").contains(state)) continue;
                    if (!state.equals("EXPECTED")) throw new IOException("Invalid task expectation in " + path + ". " + RECAPTURE);
                    Path result = path.resolveSibling(name.substring(0, name.length() - ".expected".length()) + ".gradle");
                    if (!Files.isRegularFile(result)) problems.add("no test results " + result);
                } else if (name.endsWith(".jsonl.gradle")) {
                    Path witness = path.resolveSibling(name.substring(0, name.length() - ".gradle".length()));
                    if (!Files.isRegularFile(witness)) problems.add("no Axiomatic witnesses " + witness);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IOException("The capture in " + root + " is incomplete: " + sample(problems)
                    + ". A test task may have been stopped, or files were not copied. " + RECAPTURE);
        }
    }

    static CaptureInventory open(Path witness) throws IOException {
        var inventory = new CaptureInventory(Path.of(witness + ".gradle"));
        Path expected = Path.of(witness + ".expected");
        if (Files.exists(inventory.file)) {
            inventory.read();
            if (!Files.isRegularFile(expected)) throw inventory.invalid("the file " + expected.getFileName() + " is missing");
            String[] fields = expectation(expected);
            if (!fields[0].equals("EXPECTED")
                    || !inventory.decode(fields[1]).equals(inventory.directory + "\n" + inventory.task)) {
                throw inventory.invalid("the results belong to another task");
            }
        } else if (Files.exists(expected)) {
            throw inventory.invalid("the file is missing");
        }
        return inventory;
    }

    private IOException invalid(String reason) {
        return new IOException("Incomplete capture in " + file + ": " + reason + ". " + RECAPTURE);
    }

    private String decode(String text) throws IOException {
        try {
            return new String(Base64.getUrlDecoder().decode(text), UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalid("invalid encoded identity");
        }
    }

    private void read() throws IOException {
        try (var reader = Files.newBufferedReader(file, UTF_8)) {
            String first = reader.readLine();
            String[] header = first == null ? new String[0] : first.split("\t", -1);
            if (header.length != 3 || !header[0].equals("AXIOM1")) throw invalid("invalid header");
            directory = decode(header[1]);
            task = decode(header[2]);
            for (String line; (line = reader.readLine()) != null;) {
                String[] row = line.split("\t", -1);
                if (row.length != 2) throw invalid("invalid result");
                if (row[0].equals("END")) {
                    if (!Integer.toString(results.size()).equals(row[1]) || reader.readLine() != null) {
                        throw invalid("result count mismatch");
                    }
                    return;
                }
                String id = decode(row[1]);
                State state = switch (row[0]) {
                    case "SUCCESS" -> State.PASSED;
                    case "FAILURE" -> State.FAILED;
                    case "SKIPPED" -> State.SKIPPED;
                    default -> throw invalid("unexpected result " + row[0] + " for " + id);
                };
                int hash = id.indexOf('#');
                if (hash < 0) throw invalid("invalid result");
                results.add(new Result(id.substring(0, hash), id.substring(hash + 1), state));
            }
            throw invalid("the test task did not finish");
        }
    }

    // Platform reports foo(), foo(String)[1], foo()[1][2] etc. The listener records a MethodSource
    // without arguments. Only Gradle's names are shortened: a Kotlin method can itself end in "(x)".
    private static final Pattern ARGUMENTS = Pattern.compile("\\([^()]*\\)(?:\\[\\d+])*$");
    private static final Pattern SEGMENT = Pattern.compile("\\[([^:\\]]+):([^\\]]*)]");

    void record(Map<String, Object> obj, boolean requireCurrent) throws IOException {
        if (task == null) {
            if (requireCurrent && obj.get("capture_v") instanceof Number version && version.intValue() >= 3
                    && (obj.get("task_name") != null || obj.get("task_dir") != null)) {
                throw invalid("the file is missing. Keep it beside the .jsonl file, or capture with the shadow init script"
                        + " of this version");
            }
            return;
        }
        if (!directory.equals(obj.get("task_dir")) || !task.equals(obj.get("task_name"))) {
            throw invalid("a witness belongs to another task: " + obj.get("test"));
        }
        if (!(obj.get("test") instanceof String id) || !(obj.get("passed") instanceof Boolean passed)) {
            throw invalid("a witness has no test ID or outcome");
        }
        parallel |= Boolean.TRUE.equals(obj.get("parallel"));
        witnesses.add(witness(id, passed));
    }

    private static Witness witness(String id, boolean passed) {
        if (!id.startsWith("[engine:")) {
            int hash = id.indexOf('#');
            return new Witness(id, passed, id, List.of(hash < 0 ? id : id.substring(0, hash)), false, true);
        }
        var classes = new ArrayList<String>();
        String member = null;
        boolean supported = true;
        for (var m = SEGMENT.matcher(id); m.find();) {
            String value = URLDecoder.decode(m.group(2).replaceAll("%(?![0-9A-Fa-f]{2})", "%25"), UTF_8);
            switch (m.group(1)) {
                case "engine" -> supported &= SUPPORTED_ENGINES.contains(value);
                case "class", "class-template", "runner", "spec", "suite" -> classes.add(0, value);
                case "nested-class", "nested-class-template" -> {
                    if (!classes.isEmpty()) classes.set(0, classes.get(0) + "$" + value);
                }
                case "method", "test-factory", "test-template", "field" ->
                        member = ARGUMENTS.matcher(value).replaceFirst("");
                default -> { /* an invocation or a container */ }
            }
        }
        String key = classes.isEmpty() || member == null ? id : classes.get(0) + "#" + member;
        return new Witness(id, passed, key, classes, true, supported);
    }

    /** Tests of which every failed invocation also passed in this task, as with Gradle's test retry plugin. */
    Set<String> passedOnRetry() {
        var passed = new HashSet<String>();
        for (Result r : results) if (r.state == State.PASSED) passed.add(r.id());
        var flaky = new TreeSet<String>();
        var broken = new HashSet<String>();
        for (Result r : results) {
            if (r.state == State.FAILED) (passed.contains(r.id()) ? flaky : broken).add(ARGUMENTS.matcher(r.id()).replaceFirst(""));
        }
        flaky.removeAll(broken);
        return flaky;
    }

    /** Compares the witnesses with Gradle's results. Throws when a result has no witness that covers it. */
    Reconciliation finish() throws IOException {
        var out = new Reconciliation();
        if (task == null) return out;
        Map<Key, ArrayDeque<Result>> exact = new HashMap<>(results.size() * 2);
        Map<Key, ArrayDeque<Result>> shortened = new HashMap<>();
        var classesSeen = new HashSet<String>();
        var bracketed = new HashSet<String>();
        for (Result r : results) {
            classesSeen.add(r.cls);
            exact.computeIfAbsent(new Key(r.id(), r.state), k -> new ArrayDeque<>(2)).add(r);
            var m = ARGUMENTS.matcher(r.name);
            if (m.find()) {
                shortened.computeIfAbsent(new Key(r.cls + "#" + r.name.substring(0, m.start()), r.state),
                        k -> new ArrayDeque<>(2)).add(r);
            }
            int bracket = r.name.indexOf('[');
            if (bracket > 0) bracketed.add(r.cls + "#" + r.name.substring(0, bracket));
        }

        matchWholeClasses(out);
        List<Witness> open = new ArrayList<>();
        for (Witness w : witnesses) {
            if (w.isWholeClass()) continue;
            if (!w.supportedEngine) out.unsealed.put(w.id, "UNSUPPORTED_TEST_ENGINE");
            if (!take(exact, shortened, w.key, w.passed ? State.PASSED : State.FAILED)) open.add(w);
        }
        List<Witness> unmatched = new ArrayList<>();
        for (Witness w : open) {
            // Vintage reports a[0] to the JUnit 4 hook and a to the Platform listener: two witnesses, one result
            if (!w.uniqueId && bracketed.contains(w.key)) continue;
            // A failed assumption: the agent saw a test, Gradle calls it skipped
            if (take(exact, shortened, w.key, State.SKIPPED)) continue;
            if (take(exact, shortened, w.key, w.passed ? State.FAILED : State.PASSED)) {
                out.failedTests.add(w.id);
                continue;
            }
            unmatched.add(w);
        }

        List<Result> left = new ArrayList<>();
        for (Result r : results) {
            if (r.used || r.state == State.SKIPPED) continue;
            if (r.state == State.FAILED && CLASS_RESULTS.contains(r.name)) out.failedClasses.put(r.cls, r.name);
            else left.add(r);
        }
        if (parallel && !left.isEmpty()) left = concurrentInvocations(left, out);
        if (!left.isEmpty() || !unmatched.isEmpty()) matchClasses(left, unmatched, classesSeen, out);
        return out;
    }

    /**
     * Gives every result of a class with a witness of its own to that witness, whatever Gradle calls the
     * test. The classes of a TestNG factory can have a witness and no result of their own.
     */
    private void matchWholeClasses(Reconciliation out) {
        var ids = new HashSet<String>();
        for (Witness w : witnesses) if (w.isWholeClass()) ids.add(w.id);
        if (ids.isEmpty()) return;
        for (Result r : results) {
            String cls = r.cls;
            while (!ids.contains(cls) && cls.lastIndexOf('$') > 0) cls = cls.substring(0, cls.lastIndexOf('$'));
            if (!ids.contains(cls)) continue;
            r.used = true;
            if (r.state == State.FAILED) out.failedTests.add(cls);
            // What it would do when it does run is not in the witness
            else if (r.state == State.SKIPPED) out.unsealed.putIfAbsent(cls, "SKIPPED_TESTS");
        }
    }

    private static boolean take(Map<Key, ArrayDeque<Result>> exact, Map<Key, ArrayDeque<Result>> shortened,
            String id, State state) {
        Key key = new Key(id, state);
        for (var index : List.of(exact, shortened)) {
            var queue = index.get(key);
            while (queue != null && !queue.isEmpty()) {
                Result r = queue.poll();
                if (r.used) continue;
                r.used = true;
                return true;
            }
        }
        return false;
    }

    /** Overlapping invocations of one parameterized method share an ID, and the agent writes one witness for them. */
    private List<Result> concurrentInvocations(List<Result> left, Reconciliation out) {
        Map<String, Set<String>> recorded = new HashMap<>();
        for (Witness w : witnesses) recorded.computeIfAbsent(w.key, k -> new TreeSet<>()).add(w.id);
        List<Result> missing = new ArrayList<>();
        for (Result r : left) {
            Set<String> ids = recorded.get(r.id());
            if (ids == null) ids = recorded.get(r.cls + "#" + ARGUMENTS.matcher(r.name).replaceFirst(""));
            if (ids == null) {
                missing.add(r);
                continue;
            }
            for (String id : ids) out.unsealed.putIfAbsent(id, "CONCURRENT_TESTS");
            if (r.state == State.FAILED) out.failedTests.addAll(ids);
        }
        return missing;
    }

    /** Names differ between the engine and Gradle (ArchUnit, or captures of older versions with Spock and Kotest): compare the counts per class. */
    private void matchClasses(List<Result> left, List<Witness> unmatched, Set<String> classesSeen, Reconciliation out)
            throws IOException {
        Map<String, List<Result>> resultsOf = new TreeMap<>();
        for (Result r : left) resultsOf.computeIfAbsent(r.cls, k -> new ArrayList<>()).add(r);
        Map<String, List<Witness>> witnessesOf = new TreeMap<>();
        List<Witness> classless = new ArrayList<>();
        for (Witness w : unmatched) {
            String cls = w.classes.stream().filter(resultsOf::containsKey).findFirst()
                    .or(() -> w.classes.stream().filter(classesSeen::contains).findFirst()).orElse(null);
            // Gradle never saw this class: a test ran a launcher of its own. There is no result to lose.
            if (cls != null) witnessesOf.computeIfAbsent(cls, k -> new ArrayList<>()).add(w);
            else if (!w.supportedEngine) classless.add(w);
        }
        for (var e : witnessesOf.entrySet()) {
            List<Witness> ws = e.getValue();
            List<Result> rs = resultsOf.getOrDefault(e.getKey(), List.of());
            var failed = rs.stream().filter(r -> r.state == State.FAILED).findFirst();
            resultsOf.remove(e.getKey());
            boolean clear = ws.size() == rs.size() && failed.isEmpty()
                    && ws.stream().allMatch(w -> w.passed && w.uniqueId && w.supportedEngine);
            if (clear) continue;
            for (Witness w : ws) out.unsealed.putIfAbsent(w.id, "GRADLE_RESULT_NOT_MATCHED");
            // Nothing proves that these are the same tests: another test of the class may have no witness.
            // Spock has one witness for all rows of a feature.
            if (!rs.isEmpty()) out.unrecordedClasses.add(e.getKey());
            if (failed.isEmpty()) continue;
            if (ws.size() < rs.size()) out.failedClasses.put(e.getKey(), failed.get().name);
            else for (Witness w : ws) out.failedTests.add(w.id);
        }
        List<Result> missing = resultsOf.values().stream().flatMap(List::stream).toList();
        if (missing.isEmpty()) return;
        // Cucumber and the like have no classes at all
        if (missing.size() <= classless.size()) {
            if (missing.stream().anyMatch(r -> r.state == State.FAILED)) {
                for (Witness w : classless) out.failedTests.add(w.id);
            }
            return;
        }
        throw new IOException("The build ran " + missing.size() + " test(s) in task " + task + " of " + directory
                + " that Axiomatic did not record: " + sample(missing.stream().map(Result::id).toList())
                + ". This capture cannot be used, because Axiomatic could then skip them without evidence. Run the capture"
                + " again. If it fails again, the tests probably use a framework that Axiomatic cannot record (such as Cucumber):"
                + " leave this task out of the capture command and run it without Axiomatic.");
    }

    private static String sample(List<String> items) {
        return String.join(", ", items.subList(0, Math.min(10, items.size())))
                + (items.size() > 10 ? " and " + (items.size() - 10) + " more" : "");
    }
}
