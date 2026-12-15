package dev.axiom.runner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Failures that are Mockito's report of a misuse, and where the misuse is.
 *
 * <p>Mockito keeps an unfinished {@code verify(mock)}, an argument matcher used outside a
 * stubbing or verification, and an unfinished stubbing on the thread, and only reports them at
 * the next Mockito call on that thread. The test that misused Mockito often passes; the test
 * that runs after it in the same JVM fails, with a message that points back at the misuse
 * ({@code -> at FooTest.b(FooTest.kt:14)}). Read naively, such a failure blames an innocent test
 * and looks like a runner problem. A Gradle run of the same class fails the same way, unless a
 * retry of the failed test alone hides it.
 *
 * <p>Each such failure gets the tag {@value #TAG} after its path tag, and a statement of where
 * the misuse is. A test is named only when the failure proves which test failed: a JUnit 4
 * failure, whose text starts with the test's own {@code name(Class)}. A JUnit Platform failure
 * names its test by display name ({@code [1] 1, 2}, a {@code @DisplayName}) and a {@code @Nested}
 * test by its outer class, so it gets the location only.
 * <ul>
 *   <li>in this test, when the reported frame is the failing test's own method (or a lambda in it);</li>
 *   <li>in another test, when the frame is a different test method the run asked for: that test
 *       ran before this one in the same JVM, or this test called it;</li>
 *   <li>otherwise only the location, which may be this test's setup, a helper, or an earlier test.</li>
 * </ul>
 * One note lists the lines to fix. Nothing else changes: the failure still counts.
 */
public final class MockitoMisuse {

    /** Tag put in front of the message of a failure that is a Mockito misuse report. */
    public static final String TAG = "test misuses Mockito";
    /** Start of the run note that lists where the misuses are. */
    public static final String NOTE_PREFIX = "Mockito misuse: ";

    /** Most misuse locations listed in the note. */
    private static final int MAX_LISTED = 10;

    /** Start of each Mockito message whose location may be in another test, and what it means. */
    private static final String[][] KINDS = {
        {"Missing method call for verify(mock) here:", "verify(mock) without a method call"},
        {"Misplaced or misused argument matcher detected here:", "an argument matcher outside a stubbing or verification"},
        {"Unfinished stubbing detected here:", "an unfinished stubbing"},
    };

    /**
     * {@code -> at pkg.Cls.method(File.kt:12)}. A Kotlin method name may hold spaces and
     * parentheses, so the frame runs up to the parenthesised source position, not the first '('.
     */
    private static final Pattern LOCATION = Pattern.compile(
            "-> at (\\S.{0,1000}?)\\(([^()\\s]{1,500}:\\d+|[^()\\s]{1,500}\\.\\w+|Unknown Source|Native Method)\\)");
    /** Mockito prints the location right after the kind: the search stops this far after it. */
    private static final int LOCATION_WINDOW = 4096;

    /** The path tags {@link ForkedRun} puts after a failure's id; nothing else is skipped as one. */
    private static final Set<String> PATH_TAGS = Set.of(
            ForkedRun.FAILED_ALONE, ForkedRun.FAILED_AGAIN_ALONE, ForkedRun.NOT_RETRIED_BUDGET, ForkedRun.NOT_RETRIED_OFF,
            ForkedRun.WORKER_DIED, ForkedRun.NO_RESULT, ForkedRun.DID_NOT_RUN_NO_ROW, ForkedRun.DID_NOT_RUN_NO_JVM);
    /** A JUnit 4 variant at the end of a name: {@code adds[0]}, {@code adds[28]} (Robolectric SDK), {@code adds[0: 1 -> 2]}. */
    private static final Pattern JUNIT4_INDEX = Pattern.compile("^(.+?)\\[[^\\[\\]]*\\]$");
    /** A JUnitParams name: the method, its parameters, an index ({@code adds(1, 2) [0]}). */
    private static final Pattern JUNITPARAMS_NAME = Pattern.compile("^(.+)\\([^()]*\\) \\[\\d+\\]$");

    private MockitoMisuse() {}

    /** Where the misuse is, as far as the failure line and the run's tests can tell. */
    enum Blame {
        /** The failing test's own method (or a lambda in it). */
        THIS_TEST,
        /** Another test the run asked for: it ran before this one in the same JVM, or this test called it. */
        EARLIER_TEST,
        /** Only the location is known: this test's setup or a helper, or an earlier test. */
        LOCATION_ONLY
    }

    /**
     * One misuse report.
     *
     * @param kind what was misused
     * @param frame the reported frame, {@code pkg.Cls.method}
     * @param source the reported source position, {@code File.kt:12}
     * @param testClass the class the frame belongs to (a lambda's or anonymous class's enclosing class)
     * @param testMethod the method the frame belongs to, or null if it cannot be told
     * @param blame where the misuse is
     */
    record Misuse(String kind, String frame, String source, String testClass, String testMethod, Blame blame) {

        boolean inThisTest() {
            return blame == Blame.THIS_TEST;
        }

        /** Where the misuse is, for the note: {@code pkg.Cls#method (File.kt:12)} or the raw frame. */
        String where() {
            return (blame != Blame.LOCATION_ONLY ? testClass + "#" + testMethod : frame) + " (" + source + ")";
        }
    }

    /** {@link #diagnose(String, Set)} with no knowledge of the run's tests. */
    static Misuse diagnose(String failure) {
        return diagnose(failure, Set.of());
    }

    /**
     * The misuse a failure line reports, or null if it is not a Mockito misuse report (or the
     * report names no location).
     *
     * @param failure a failure line, {@code class#name -> message}, possibly with path tags
     * @param runTests the run's tests ({@link #runTestSet})
     */
    static Misuse diagnose(String failure, Set<String> runTests) {
        // The first " -> " ends the id, as ForkedRun.tagged has it
        int arrow = failure.indexOf(" -> ");
        if (arrow < 0) return null;
        String message = failure.substring(arrow + 4);
        int at = -1;
        String kind = null;
        for (String[] k : KINDS) {
            int i = message.indexOf(k[0]);
            if (i >= 0 && (at < 0 || i < at)) {
                at = i;
                kind = k[1];
            }
        }
        if (at < 0) return null;
        Matcher m = LOCATION.matcher(message);
        m.region(at, Math.min(message.length(), at + LOCATION_WINDOW));
        if (!m.find()) return null;
        String frame = m.group(1).strip();
        String source = m.group(2).strip();
        // Method names hold no '.', so the last one ends the class
        int dot = frame.lastIndexOf('.');
        if (dot <= 0 || dot == frame.length() - 1) return null;

        String id = failure.substring(0, arrow).strip();
        int hash = id.indexOf('#');
        String failingClass = hash < 0 ? id : id.substring(0, hash);
        String rawName = hash < 0 ? null : id.substring(hash + 1);
        // Only a JUnit 4 failure proves its id: it starts with the test's own name(Class)
        String body = message.substring(afterPathTag(message, 0));
        boolean junit4 = rawName != null && !rawName.isEmpty() && body.startsWith(rawName + "(" + failingClass + ")");
        String failingName = junit4 ? resolveName(failingClass, rawName, runTests) : null;

        String[] owner = owner(frame.substring(0, dot), frame.substring(dot + 1), failingClass);
        String testClass = owner[0];
        String testMethod = owner[1];

        Blame blame = Blame.LOCATION_ONLY;
        // A frame in another class may be an inherited test or a helper: nothing to tell
        if (testMethod != null && failingName != null && testClass.equals(failingClass)) {
            if (ownMethods(rawName).contains(testMethod)) {
                // The failing test's own method, under this or another variant (adds[28] / adds)
                blame = Blame.THIS_TEST;
            } else if (!looseMethod(rawName).equals(testMethod)
                    && runTests.contains(testClass + "#" + testMethod) && runTests.contains(failingClass + "#" + failingName)) {
                // Both are tests the run asked for, and the frame's is not this one (adds (fast) is
                // not told apart from adds: that stays the location only)
                blame = Blame.EARLIER_TEST;
            }
        }
        return new Misuse(kind, frame, source, testClass, testMethod, blame);
    }

    /**
     * The class and method a frame belongs to: a lambda or an anonymous class counts as the
     * method it was written in. Returns {class, method or null}.
     */
    static String[] owner(String cls, String method, String failingClass) {
        String m = method;
        int lambda = m.indexOf("$lambda");
        if (m.startsWith("lambda$")) {
            // Java lambda: lambda$test$0
            String[] parts = m.split("\\$");
            m = parts.length >= 3 && !parts[1].isEmpty() ? parts[1] : null;
        } else if (lambda > 0) {
            // Kotlin 2 indy lambda: test$lambda$0, test$lambda$1$lambda$0, test$lambda-0
            m = m.substring(0, lambda);
        } else if (m.endsWith("$default") || m.endsWith("$suspendImpl")) {
            // A helper's synthetic body: it may be any overload of that name, never surely a test
            m = null;
        }
        if (m != null && m.isEmpty()) m = null;
        // Any other '$' is part of the name (a Java method may be called adds$edge)
        List<String> segs = new ArrayList<>(Arrays.asList(cls.split("\\$", -1)));
        int numeric = 0;
        while (segs.size() > 1 && isNumber(segs.get(segs.size() - 1))) {
            segs.remove(segs.size() - 1);
            numeric++;
        }
        if (numeric == 0) {
            // A plain class or a nested class (Outer$Inner) whose own method this is
            return new String[] {cls, m};
        }
        // A Kotlin lambda class (Encl$test name$1) or an anonymous class (Encl$1): its method
        // (invoke, run, invokeSuspend) is not the test; the segment before the numbers may be
        String all = String.join("$", segs);
        if (all.equals(failingClass) || segs.size() == 1) {
            return new String[] {all, null};
        }
        String enclosing = String.join("$", segs.subList(0, segs.size() - 1));
        String last = segs.get(segs.size() - 1);
        if (!last.isEmpty() && !looksLikeClassName(last)) {
            return new String[] {enclosing, last};
        }
        // An anonymous class in a nested class (Outer$Inner$1)
        return new String[] {all, null};
    }

    /**
     * The Java methods a JUnit 4 test's name certainly stands for: the name itself, without a
     * variant ({@code adds[0]}, {@code adds[28]}), and a JUnitParams name's method.
     */
    static Set<String> ownMethods(String name) {
        Set<String> out = new LinkedHashSet<>();
        out.add(name);
        Matcher idx = JUNIT4_INDEX.matcher(name);
        if (idx.matches()) out.add(idx.group(1));
        Matcher params = JUNITPARAMS_NAME.matcher(name);
        if (params.matches()) out.add(params.group(1));
        return out;
    }

    /** The name cut at its first '(' or '[' after the first character: a method it may stand for. */
    private static String looseMethod(String name) {
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '(' || c == '[') return name.substring(0, i).strip();
        }
        return name;
    }

    /**
     * The method a JUnit 4 test's name stands for, or null if it cannot be told: the name itself
     * (Kotlin names may hold spaces and parentheses), without an index ({@code adds[0]}), or a
     * JUnitParams name's method ({@code adds(1, 2) [0]}). When the run's tests of the class are
     * known ({@link #runTestSet}), the first of these that is one of them; otherwise the name
     * with its index or parameters cut off.
     */
    static String resolveName(String cls, String name, Set<String> runTests) {
        List<String> candidates = new ArrayList<>();
        candidates.add(name);
        Matcher idx = JUNIT4_INDEX.matcher(name);
        if (idx.matches()) candidates.add(idx.group(1));
        Matcher params = JUNITPARAMS_NAME.matcher(name);
        if (params.matches()) candidates.add(params.group(1));
        if (!runTests.contains(cls + "#")) {
            // The run's tests say nothing about this class (unique ids, or not known)
            return candidates.get(candidates.size() - 1);
        }
        for (String c : candidates) {
            if (runTests.contains(cls + "#" + c)) return c;
        }
        return null;
    }

    /**
     * The failure line with {@code [}{@value #TAG}{@code ]} and where the misuse is after its
     * path tags, or the line unchanged if it is no misuse report.
     */
    static String label(String failure, Misuse misuse) {
        if (misuse == null) return failure;
        String statement = switch (misuse.blame()) {
            case THIS_TEST -> "this test misuses Mockito at " + misuse.source() + " (" + misuse.kind() + ")";
            case EARLIER_TEST -> "the misuse (" + misuse.kind() + ") is in test " + misuse.testClass() + "#"
                    + misuse.testMethod() + " at " + misuse.source() + ", which ran before this one in the same JVM"
                    + " (or this test called it); Mockito reports a misuse at the next Mockito call on the thread,"
                    + " so this test fails in its place. Fix " + misuse.source();
            case LOCATION_ONLY -> "the misuse (" + misuse.kind() + ") is at " + misuse.frame() + "(" + misuse.source()
                    + "): in this test, its setup or a helper, or in a test that ran before it in the same JVM";
        };
        // After the path tag ("[failed alone] "), so the line still reads id -> [path] [misuse] ...
        int insert = afterPathTag(failure, failure.indexOf(" -> ") + 4);
        return failure.substring(0, insert) + "[" + TAG + "] " + statement + ". " + failure.substring(insert);
    }

    /** {@link #annotate(AxiomRunner.RunSummary, Collection)} with no knowledge of the run's tests. */
    static AxiomRunner.RunSummary annotate(AxiomRunner.RunSummary s) {
        return annotate(s, List.of());
    }

    /**
     * The summary with every Mockito misuse report labelled ({@link #label}) and, if there was
     * any, a note that lists the lines to fix. Counts and everything else are unchanged.
     *
     * @param runTestIds the ids the run was asked for ({@code class#method}; others are ignored)
     */
    static AxiomRunner.RunSummary annotate(AxiomRunner.RunSummary s, Collection<String> runTestIds) {
        if (s.failures() == null || s.failures().isEmpty()) return s;
        boolean anyReport = false;
        for (String f : s.failures()) {
            if (mentionsMisuse(f)) {
                anyReport = true;
                break;
            }
        }
        if (!anyReport) return s;
        Set<String> runTests = runTestSet(runTestIds);
        List<String> failures = new ArrayList<>(s.failures().size());
        Set<String> places = new LinkedHashSet<>();
        int reports = 0;
        int earlier = 0;
        for (String f : s.failures()) {
            Misuse m = mentionsMisuse(f) ? diagnose(f, runTests) : null;
            if (m != null) {
                reports++;
                if (m.blame() == Blame.EARLIER_TEST) earlier++;
                places.add(m.where());
            }
            failures.add(label(f, m));
        }
        if (reports == 0) return s;
        List<String> notes = new ArrayList<>(s.notes());
        List<String> listed = new ArrayList<>(places);
        String shown = String.join(", ", listed.subList(0, Math.min(MAX_LISTED, listed.size())))
                + (listed.size() > MAX_LISTED ? ", and " + (listed.size() - MAX_LISTED) + " more" : "");
        notes.add(NOTE_PREFIX + reports + " failure(s) are Mockito's report of a misuse [" + TAG + "]"
                + (earlier > 0 ? ", " + earlier + " of them made in another test" : "")
                + ". Fix the misuse at: " + shown
                + ". Mockito reports a misuse at the next Mockito call on the thread, so the test that fails is often"
                + " not the one that made it. Gradle fails the same way unless it retries the failed test alone");
        return new AxiomRunner.RunSummary(
                s.totalRequested(), s.passed(), s.failed(), s.setupMs(), s.execMs(), s.totalMs(), failures, notes,
                s.timeline(), s.skipped(), s.reconciliation());
    }

    /** Where the text after {@code from} continues past one of ForkedRun's path tags, if one starts there. */
    private static int afterPathTag(String text, int from) {
        for (String tag : PATH_TAGS) {
            if (text.startsWith("[" + tag + "] ", from)) return from + tag.length() + 3;
        }
        return from;
    }

    /**
     * The run's {@code class#method} ids, plus {@code class#} for each class they name, which
     * says the class's tests are known ({@link #resolveName}). Unique ids are left out.
     */
    static Set<String> runTestSet(Collection<String> runTestIds) {
        Set<String> out = new HashSet<>();
        for (String id : runTestIds) {
            int hash = id.indexOf('#');
            if (hash <= 0 || id.startsWith("[")) continue;
            String t = id.strip();
            out.add(t);
            out.add(t.substring(0, t.indexOf('#') + 1));
        }
        return out;
    }

    private static boolean mentionsMisuse(String failure) {
        for (String[] k : KINDS) {
            if (failure.contains(k[0])) return true;
        }
        return false;
    }

    /** A nested class's simple name: starts with an upper-case letter and has no space. */
    private static boolean looksLikeClassName(String s) {
        return !s.isEmpty() && Character.isUpperCase(s.charAt(0)) && s.indexOf(' ') < 0;
    }

    private static boolean isNumber(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }
}
