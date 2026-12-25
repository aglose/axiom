package dev.axiom.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What became of every requested test id of one run, so that the number of ids asked for can
 * be squared with the number of tests that ran.
 *
 * <p>Every line of the request gets exactly one outcome, duplicates included, so the report
 * has as many rows as {@code --tests @file} has ids. An id that ran gets what its runs came to
 * ({@link TestExecution#PASSED}, {@link TestExecution#FAILED}, {@link TestExecution#SKIPPED},
 * {@link TestExecution#ABORTED}, {@link #COVERED_BY_CLASS}); one that did not run says why
 * ({@link #DUPLICATE}, {@link #INVALID}, {@link #UNMATCHED}, {@link #FILTERED_OUT},
 * {@link #OTHER_LANE}). {@link #UNACCOUNTED} is an id that was handed to a test task and came
 * back without an outcome; it should never happen, and {@code --strict-reconcile} fails on it.
 *
 * <p>An id whose class several test tasks have (product flavors) runs in each of them. Its
 * outcome is the worst of its runs: it fails if one run failed, and passes if one passed.
 */
public final class Reconciliation {

    /** The name is not in its class any more; the rest of the class ran in its place and passed. */
    public static final String COVERED_BY_CLASS = "covered_by_class";
    /** The same id appears earlier in the request; it ran once, under that line. */
    public static final String DUPLICATE = "duplicate";
    /** Neither {@code fqcn#method} nor a JUnit Platform unique id. */
    public static final String INVALID = "invalid";
    /** The class is on no module classpath of the manifest: the test did not run. */
    public static final String UNMATCHED = "unmatched";
    /** The include/exclude patterns of every test task with the class leave it out: Gradle does not run it either. */
    public static final String FILTERED_OUT = "filtered_out";
    /** The test belongs to the other lane ({@code --lane}), which runs it. */
    public static final String OTHER_LANE = "other_lane";
    /** Handed to a test task, but no outcome came back. */
    public static final String UNACCOUNTED = "unaccounted";

    /** The order outcomes are listed in. */
    static final List<String> ORDER = List.of(
            TestExecution.PASSED, TestExecution.FAILED, TestExecution.SKIPPED, TestExecution.ABORTED,
            COVERED_BY_CLASS, DUPLICATE, OTHER_LANE, FILTERED_OUT, UNMATCHED, INVALID, UNACCOUNTED);

    /** First line of a {@code --reconcile-out} file. */
    public static final String HEADER = "id\toutcome\ttasks\tinvocations\tdetail";

    /** Outcomes that mean the id was not run although it should have been. */
    public static final List<String> NOT_ACCOUNTED_FOR = List.of(UNMATCHED, INVALID, UNACCOUNTED);

    private static final class Entry {
        final String id;
        /** Why it did not run, or null if it was handed to test tasks. */
        String notRun;
        String detail = "";
        /** How often it runs: once in each test class of each test task that has it. */
        int runs;
        final java.util.Set<String> tasks = new java.util.HashSet<>();
        int reported;
        int invocations;
        boolean failed;
        boolean passed;
        boolean aborted;
        boolean skipped;
        boolean coveredByClass;
        String failure;

        Entry(String id) {
            this.id = id;
        }
    }

    /** Every line of the request, in order; a duplicate line points at the entry of its first line. */
    private final List<Entry> lines = new ArrayList<>();
    private final List<Boolean> duplicateLine = new ArrayList<>();
    private final Map<String, Entry> byId = new HashMap<>();

    /**
     * Adds the next line of the request.
     *
     * @return false if the id was requested before (the line is a duplicate and must not run again)
     */
    public synchronized boolean add(String id) {
        Entry first = byId.get(id);
        if (first != null) {
            lines.add(first);
            duplicateLine.add(true);
            return false;
        }
        Entry e = new Entry(id);
        byId.put(id, e);
        lines.add(e);
        duplicateLine.add(false);
        return true;
    }

    /** The id will not run, and why. */
    public synchronized void notRun(String id, String outcome, String detail) {
        Entry e = byId.get(id);
        if (e == null) return;
        e.notRun = outcome;
        e.detail = detail == null ? "" : detail;
    }

    /** The id is handed to {@code task}, for one test class. Several can inherit a {@code @Nested} class. */
    public synchronized void dispatched(String id, String task) {
        Entry e = byId.get(id);
        if (e == null) return;
        e.runs++;
        e.tasks.add(task);
    }

    /** Ids that were added and neither ruled out nor dispatched: the lane left them out. */
    public synchronized void markUndispatched(String outcome, String detail) {
        for (Entry e : byId.values()) {
            if (e.notRun == null && e.runs == 0) {
                e.notRun = outcome;
                e.detail = detail;
            }
        }
    }

    /**
     * What one test task's run of the id came to.
     *
     * @param kind one of {@link TestExecution}'s outcomes
     * @param detail why it failed, if it is known here (a worker that died); may be null
     */
    public synchronized void reported(String id, String kind, int invocations, String detail) {
        Entry e = byId.get(id);
        if (e == null) return;
        e.reported++;
        e.invocations += Math.max(0, invocations);
        switch (kind) {
            case TestExecution.PASSED -> e.passed = true;
            case TestExecution.SKIPPED -> e.skipped = true;
            case TestExecution.ABORTED -> e.aborted = true;
            case TestExecution.CLASS -> e.coveredByClass = true;
            default -> {
                e.failed = true;
                if (e.failure == null && detail != null && !detail.isBlank()) e.failure = detail;
            }
        }
    }

    private static String outcomeOf(Entry e) {
        if (e.notRun != null) return e.notRun;
        if (e.runs == 0 || e.reported < e.runs) return UNACCOUNTED;
        if (e.failed) return TestExecution.FAILED;
        if (e.passed) return TestExecution.PASSED;
        if (e.coveredByClass) return COVERED_BY_CLASS;
        if (e.aborted) return TestExecution.ABORTED;
        if (e.skipped) return TestExecution.SKIPPED;
        return UNACCOUNTED;
    }

    private static String detailOf(Entry e, String outcome) {
        if (e.notRun != null) return e.detail;
        List<String> parts = new ArrayList<>();
        if (UNACCOUNTED.equals(outcome)) {
            parts.add(e.reported + " of " + e.runs + " run(s) reported an outcome");
        }
        if (TestExecution.FAILED.equals(outcome) && e.failure != null) parts.add(e.failure);
        if (COVERED_BY_CLASS.equals(outcome)) {
            parts.add("not in its class any more; the rest of the class ran in its place");
        }
        if (e.tasks.size() > 1) parts.add("ran in " + e.tasks.size() + " test tasks");
        if (e.runs > e.tasks.size()) parts.add("ran " + e.runs + " times, once per test class that inherits its nested class");
        return String.join("; ", parts);
    }

    /** The outcome of every line of the request, and the totals. */
    public synchronized Report report() {
        List<Line> out = new ArrayList<>(lines.size());
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String k : ORDER) counts.put(k, 0);
        int inSeveralTasks = 0;
        int moreThanOneInvocation = 0;
        long invocations = 0L;
        for (int i = 0; i < lines.size(); i++) {
            Entry e = lines.get(i);
            Line line;
            if (duplicateLine.get(i)) {
                String first = outcomeOf(e);
                line = new Line(e.id, DUPLICATE, 0, 0, "the same id is requested earlier"
                        + (e.notRun == null ? "; it ran once there (" + first + ")" : " (" + first + ")"));
            } else {
                String outcome = outcomeOf(e);
                line = new Line(e.id, outcome, e.tasks.size(), e.invocations, detailOf(e, outcome));
                if (e.tasks.size() > 1) inSeveralTasks++;
                if (e.invocations > Math.max(1, e.runs)) moreThanOneInvocation++;
                invocations += e.invocations;
            }
            out.add(line);
            counts.merge(line.outcome(), 1, Integer::sum);
        }
        return new Report(out, counts, inSeveralTasks, moreThanOneInvocation, invocations);
    }

    /** One line of the request and what became of it. */
    public record Line(String id, String outcome, int tasks, int invocations, String detail) {}

    /**
     * @param counts how many lines have each outcome, in {@link #ORDER}, zeros included
     * @param inSeveralTasks ids that ran in more than one test task
     * @param moreThanOneInvocation ids that stood for more test executions than test tasks
     *     (parameterized tests, test factories, a class that ran for a name that is gone)
     * @param invocations test executions over all ids
     */
    public record Report(
            List<Line> lines, Map<String, Integer> counts, int inSeveralTasks, int moreThanOneInvocation, long invocations) {

        public int requested() {
            return lines.size();
        }

        public int count(String outcome) {
            return counts.getOrDefault(outcome, 0);
        }

        /** Lines whose outcome means a test that should have run did not. */
        public List<Line> notAccountedFor() {
            List<Line> out = new ArrayList<>();
            for (Line l : lines) {
                if (NOT_ACCOUNTED_FOR.contains(l.outcome())) out.add(l);
            }
            return out;
        }

        /**
         * One line for the log: every requested id and where it went, for example
         * {@code 409 requested ids: 395 passed, 4 skipped, 10 duplicate; 0 unaccounted}.
         */
        public String describe() {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> c : counts.entrySet()) {
                if (c.getValue() > 0 && !UNACCOUNTED.equals(c.getKey())) parts.add(c.getValue() + " " + label(c.getKey()));
            }
            StringBuilder sb = new StringBuilder();
            sb.append(requested()).append(" requested ids: ").append(parts.isEmpty() ? "none" : String.join(", ", parts));
            sb.append("; ").append(count(UNACCOUNTED)).append(" unaccounted");
            if (inSeveralTasks > 0) sb.append(". ").append(inSeveralTasks).append(" ran in several test tasks (product flavors)");
            if (moreThanOneInvocation > 0) {
                sb.append(inSeveralTasks > 0 ? ", " : ". ").append(moreThanOneInvocation)
                        .append(" stand for more than one test execution (parameterized, or a class run for a name that is gone)");
            }
            return sb.toString();
        }

        private static String label(String outcome) {
            return switch (outcome) {
                case COVERED_BY_CLASS -> "covered by their class";
                case OTHER_LANE -> "in the other lane";
                case FILTERED_OUT -> "left out by the task's filters";
                case UNMATCHED -> "on no module classpath";
                default -> outcome;
            };
        }

        /** The {@code --reconcile-out} file: {@link #HEADER}, then one row per requested line, in order. */
        public List<String> tsv() {
            List<String> out = new ArrayList<>(lines.size() + 1);
            out.add(HEADER);
            for (Line l : lines) {
                out.add(escape(l.id()) + "\t" + l.outcome() + "\t" + l.tasks() + "\t" + l.invocations() + "\t"
                        + escape(l.detail()));
            }
            return out;
        }

        public void write(Path file) throws IOException {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.write(file, tsv(), StandardCharsets.UTF_8);
        }
    }

    /** A field of the TSV: backslash, tab, newline and carriage return are escaped. */
    static String escape(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\t' -> sb.append("\\t");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
