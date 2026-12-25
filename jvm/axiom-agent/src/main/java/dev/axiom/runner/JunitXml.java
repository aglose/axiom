package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import dev.axiom.runner.AxiomRunner.TestSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** One suite per task, one case per requested id on that task, after all isolated retries. */
final class JunitXml {
    private final Path directory;
    private final Map<String, ModuleClasspath> rows;
    private final Map<String, Suite> suites = new TreeMap<>();

    private JunitXml(Path directory, Map<String, ModuleClasspath> rows) {
        this.directory = directory;
        this.rows = rows;
    }

    static JunitXml open(Path directory, Map<String, ModuleClasspath> rows) throws IOException {
        if (directory == null) return null;
        Files.createDirectories(directory);
        // A daemon's previous request may have run a disjoint set of tasks.
        try (var files = Files.newDirectoryStream(directory, "TEST-axiom-*.xml")) {
            for (Path file : files) {
                if (file.getFileName().toString().matches("TEST-axiom-[0-9a-f-]{36}\\.xml")) Files.delete(file);
            }
        }
        return new JunitXml(directory, rows);
    }

    private static final class Suite {
        final List<String> cases = new ArrayList<>();
        final StringBuilder stdout = new StringBuilder();
        final StringBuilder stderr = new StringBuilder();
        final StringBuilder times = new StringBuilder();
        long wallMs;
        int errors;
        int failures;
        int skipped;

        void add(String cls, String name, String result, String detail, long nanos) {
            String tag = switch (result) {
                case TestExecution.FAILED -> { failures++; yield "failure"; }
                case TestExecution.SKIPPED, TestExecution.ABORTED -> { skipped++; yield "skipped"; }
                case "error" -> { errors++; yield "error"; }
                default -> "";
            };
            String body = tag.isEmpty() ? "" : "<" + tag + " message=\"" + escape(detail) + "\">"
                    + escape(detail) + "</" + tag + ">";
            cases.add("  <testcase classname=\"" + escape(cls) + "\" name=\"" + escape(name) + "\""
                    + (nanos < 0 ? "" : " time=\"" + java.math.BigDecimal.valueOf(nanos, 9).toPlainString() + "\"") + ">" + body + "</testcase>\n");
        }

        String render(String name) {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"" + escape(name)
                    + "\" tests=\"" + cases.size() + "\" failures=\"" + failures + "\" errors=\"" + errors
                    + "\" skipped=\"" + skipped + "\" time=\"" + wallMs / 1000.0 + "\">\n"
                    + "  <properties>\n" + times + "  </properties>\n" + String.join("", cases)
                    + "  <system-out>" + escape(stdout.toString()) + "</system-out>\n"
                    + "  <system-err>" + escape(stderr.toString()) + "</system-err>\n</testsuite>\n";
        }
    }

    private Suite suite(String key) {
        return suites.computeIfAbsent(key, ignored -> new Suite());
    }

    synchronized void completed(String key, List<TestSpec> specs, ForkedRun.ClassOutcome o) {
        Suite suite = suite(key);
        long ms = o.stats() == null ? -1L : o.stats().wallMs();
        if (ms >= 0) {
            suite.wallMs += ms;
            suite.times.append("    <property name=\"").append(escape(o.className()))
                    .append(".wallMs\" value=\"").append(ms).append("\"/>\n");
        }
        suite.stdout.append(o.stdout());
        suite.stderr.append(o.stderr());
        int index = 0;
        int failuresBefore = suite.failures;
        List<List<String>> own = new ArrayList<>();
        List<String> noTest = new ArrayList<>(o.failures());
        for (TestSpec spec : specs) {
            int i = own.size();
            List<String> lines = i < o.failuresById().size() ? o.failuresById().get(i) : List.of();
            if (lines.isEmpty()) lines = o.failures().stream().filter(f -> f.startsWith(spec.id() + " ->")).toList();
            own.add(lines);
            noTest.removeAll(lines);
        }
        // A class that cannot be loaded or an engine that fails has no failure per test
        String otherFailures = String.join("\n", noTest.isEmpty() ? o.failures() : noTest);
        for (TestSpec spec : specs) {
            TestExecution.Outcome outcome = o.outcomes() == null ? null : o.outcomes().get(spec.id());
            String kind = outcome != null ? outcome.kind()
                    : o.outcomes() == null && o.failed() == 0 && o.passed() >= specs.size() ? TestExecution.PASSED : "error";
            String reason = switch (kind) {
                case TestExecution.FAILED -> own.get(index).isEmpty() ? otherFailures : String.join("\n", own.get(index));
                case "error" -> "No outcome from worker";
                default -> kind;
            };
            long nanos = index < o.nanos().size() ? o.nanos().get(index) : -1;
            // Setup, teardown and class-level failures may have no individual method events.
            if (nanos < 0 && specs.size() == 1 && ms >= 0) nanos = ms * 1_000_000L;
            suite.add(spec.reportedClass(), name(spec), kind, reason, nanos);
            index++;
        }
        // A platform container can fail in addition to the individual method outcomes.
        if (o.outcomes() != null) {
            for (int i = suite.failures - failuresBefore; i < o.failed(); i++) {
                suite.add(o.className(), "container failure " + (i + 1), TestExecution.FAILED, otherFailures, -1);
            }
        }
    }

    private static String name(TestSpec spec) {
        return spec.uniqueId() != null || spec.methodName().isEmpty() ? spec.id() : spec.methodName();
    }

    synchronized void error(String key, List<TestSpec> specs, String reason) {
        for (TestSpec spec : specs) suite(key).add(spec.reportedClass(), name(spec), "error", reason, -1);
    }

    void unmatched(List<String> ids) {
        for (String id : ids) suite("").add("Axiom", id, "error", "No matching manifest row", -1);
    }

    void abort(Exception e) {
        if (!(e instanceof AxiomRunner.NothingMatchedException)) suite("").add("Axiom", "run", "error", e.toString(), -1);
    }

    void write() throws IOException {
        for (var entry : suites.entrySet()) {
            String key = entry.getKey();
            String name = rows.containsKey(key) ? rows.get(key).taskPath() : "Axiom";
            UUID id = UUID.nameUUIDFromBytes((key + "\n" + name).getBytes(StandardCharsets.UTF_8));
            Path file = directory.resolve("TEST-axiom-" + id + ".xml");
            Path staging = Files.createTempFile(directory, "axiom-", ".tmp");
            try {
                Files.writeString(staging, entry.getValue().render(name), StandardCharsets.UTF_8);
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staging);
            }
        }
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder();
        text.codePoints().forEach(c -> {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\n' -> out.append("&#10;");
                case '\r' -> out.append("&#13;");
                case '\t' -> out.append("&#9;");
                default -> out.appendCodePoint(c < 32 || c >= 0xd800 && c <= 0xdfff
                        || c == 0xfffe || c == 0xffff ? 0xfffd : c);
            }
        });
        return out.toString();
    }
}
