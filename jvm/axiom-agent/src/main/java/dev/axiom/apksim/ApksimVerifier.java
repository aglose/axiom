package dev.axiom.apksim;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Compares the impact decision (before smoke tests) with exact APKSim Class#method identities. */
final class ApksimVerifier {

    private enum Outcome { PASS, FAIL, IGNORED, AMBIGUOUS }

    record Comparison(Set<String> overlap, Set<String> onlyAxiom, Set<String> onlyOther,
                      Set<String> failuresOnlyAxiom, Set<String> failuresOnlyOther) {}

    record Result(int version, String targetRevision, boolean complete, boolean safe,
                  boolean inventoryProvided, Set<String> missedFailures, Set<String> caughtFailures,
                  Set<String> missing, Set<String> ignored, Set<String> ambiguous, Set<String> unexpected,
                  Set<String> inconsistentSuites, Map<String, BigDecimal> observedMs, Set<String> missingDurations,
                  BigDecimal summedTestMs, BigDecimal summedSelectedMs, Long wallMs, Comparison comparison) {}

    private final Map<String, Outcome> outcomes = new HashMap<>();
    private final Map<String, BigDecimal> times = new TreeMap<>();
    private final Set<String> untimed = new TreeSet<>();
    private final Set<String> inconsistent = new TreeSet<>();
    private final XMLInputFactory xml = XMLInputFactory.newDefaultFactory();

    private ApksimVerifier() {
        xml.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        xml.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    }

    static int verify(Path report, Path input, String revision, Path compare, Path out, boolean strict, Long wallMs)
            throws IOException {
        var selection = ApksimInputs.read(report, ApksimCli.Report.class);
        if (selection.version() != 1 || !revision.equals(selection.targetRevision())) {
            throw new IOException("Selection report version or target revision mismatch");
        }
        if (wallMs != null && wallMs < 0) throw new IOException("--wall-ms must be nonnegative");
        Set<String> selected = selection.selected();
        Set<String> skipped = selection.skipped();
        if (selected == null || skipped == null || !java.util.Collections.disjoint(selected, skipped)
                || (selection.fullSuiteFallback() && !skipped.isEmpty())) {
            throw new IOException("Invalid APKSim selection partition");
        }
        Set<String> suite = new HashSet<>(selected);
        suite.addAll(skipped);
        if (suite.isEmpty()) throw new IOException("No tests in selection report");
        for (String id : suite) ApksimInputs.testId(id);
        ApksimVerifier verifier = load(input);
        Result result = verifier.evaluate(selection, suite, compare, wallMs);
        if (out != null) ApksimInputs.write(out, result);
        else System.out.println(ApksimInputs.JSON.toJson(result));
        if (!strict || result.safe()) return 0;
        return result.missedFailures().isEmpty() ? 1 : 2;
    }

    static void requirePassing(Path input, Set<String> fresh) throws IOException {
        ApksimVerifier verifier = load(input);
        if (!verifier.inconsistent.isEmpty() || !verifier.outcomes.keySet().equals(fresh)
                || verifier.outcomes.values().stream().anyMatch(outcome -> outcome != Outcome.PASS)) {
            throw new IOException("Expected exactly one passing XML result per fresh APKSim recording");
        }
    }

    private static ApksimVerifier load(Path input) throws IOException {
        ApksimVerifier verifier = new ApksimVerifier();
        if (Files.isDirectory(input)) {
            try (var paths = Files.walk(input)) {
                for (Path path : paths.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".xml")).sorted().toList()) {
                    verifier.read(path);
                }
            }
        } else verifier.read(input);
        return verifier;
    }

    private Result evaluate(ApksimCli.Report report, Set<String> suite, Path compare, Long wallMs) throws IOException {
        Set<String> missing = minus(suite, outcomes.keySet());
        Set<String> unexpected = minus(outcomes.keySet(), suite);
        Set<String> failures = new TreeSet<>();
        Set<String> ignored = new TreeSet<>();
        Set<String> ambiguous = new TreeSet<>();
        outcomes.forEach((id, outcome) -> {
            switch (outcome) {
                case FAIL -> failures.add(id);
                case IGNORED -> ignored.add(id);
                case AMBIGUOUS -> ambiguous.add(id);
                default -> {}
            }
        });
        Set<String> caught = intersection(failures, report.selected());
        Set<String> missed = intersection(failures, report.skipped());
        Comparison comparison = null;
        if (compare != null) {
            Set<String> other = ApksimInputs.ids(compare);
            if (!suite.containsAll(other)) throw new IOException("--compare contains IDs outside the selection report");
            Set<String> otherCaught = intersection(failures, other);
            comparison = new Comparison(intersection(report.selected(), other), minus(report.selected(), other),
                    minus(other, report.selected()), minus(caught, otherCaught), minus(otherCaught, caught));
        }
        boolean complete = report.inventoryProvided() && missing.isEmpty() && ignored.isEmpty()
                && ambiguous.isEmpty() && unexpected.isEmpty() && inconsistent.isEmpty();
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal selectedSum = BigDecimal.ZERO;
        for (var entry : times.entrySet()) {
            sum = sum.add(entry.getValue());
            if (report.selected().contains(entry.getKey())) selectedSum = selectedSum.add(entry.getValue());
        }
        return new Result(1, report.targetRevision(), complete, complete && missed.isEmpty(),
                report.inventoryProvided(), missed, caught, missing, ignored, ambiguous, unexpected,
                inconsistent, times, untimed, sum, selectedSum, wallMs, comparison);
    }

    private static Set<String> minus(Set<String> left, Set<String> right) {
        Set<String> result = new TreeSet<>();
        for (String id : left) if (!right.contains(id)) result.add(id);
        return result;
    }

    private static Set<String> intersection(Set<String> left, Set<String> right) {
        Set<String> result = new TreeSet<>();
        for (String id : left) if (right.contains(id)) result.add(id);
        return result;
    }

    private void read(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            XMLStreamReader reader = xml.createXMLStreamReader(input);
            try {
                parse(reader, path);
            } finally {
                reader.close();
            }
        } catch (NumberFormatException | ArithmeticException | XMLStreamException ex) {
            throw new IOException("Invalid JUnit XML in " + path + ": " + ex.getMessage(), ex);
        }
    }

    // Store each suite's expected counter values at its end, including nested cases.
    private record Suite(int tests, int failures, int errors, int skipped) {
        private static int end(XMLStreamReader reader, String field, int start) throws IOException {
            String value = reader.getAttributeValue(null, field);
            if (value == null) return -1;
            int n = Integer.parseInt(value);
            if (n < 0) throw new IOException("Negative JUnit " + field);
            return Math.addExact(start, n);
        }

        boolean matches(int count, int failed, int errored, int ignored) {
            return (tests == -1 || tests == count) && (failures == -1 || failures == failed)
                    && (errors == -1 || errors == errored) && (skipped == -1 || skipped == ignored);
        }
    }

    private void parse(XMLStreamReader reader, Path path) throws XMLStreamException, IOException {
        ArrayDeque<Suite> suites = new ArrayDeque<>();
        int count = 0, failed = 0, errored = 0, ignored = 0;
        boolean retried = false;
        String id = null;
        Outcome outcome = Outcome.PASS;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.DTD) throw new IOException("DTD not allowed in " + path);
            if (event == XMLStreamConstants.START_ELEMENT) {
                String name = reader.getLocalName();
                switch (name) {
                    case "testsuite", "testsuites" -> {
                        if (id != null) throw new IOException("Suite inside testcase in " + path);
                        suites.push(new Suite(Suite.end(reader, "tests", count), Suite.end(reader, "failures", failed),
                                Suite.end(reader, "errors", errored), Suite.end(reader, "skipped", ignored)));
                    }
                    case "testcase" -> {
                        String cls = reader.getAttributeValue(null, "classname");
                        String method = reader.getAttributeValue(null, "name");
                        if (suites.isEmpty() || id != null || cls == null || method == null) {
                            throw new IOException("Malformed testcase in " + path);
                        }
                        id = ApksimInputs.testId(cls + "#" + method);
                        outcome = Outcome.PASS;
                        retried = false;
                        String time = reader.getAttributeValue(null, "time");
                        if (time == null || time.isBlank()) untimed.add(id);
                        else {
                            BigDecimal ms = new BigDecimal(time).movePointRight(3);
                            if (ms.signum() < 0) throw new IOException("Negative time in " + path);
                            times.put(id, ms);
                        }
                    }
                    case "property" -> {
                        String key = reader.getAttributeValue(null, "name");
                        if (id != null && ("apksim.shared_failure".equals(key) || "apksim.retried".equals(key))) {
                            retried = true;
                        }
                    }
                    case "failure", "error", "skipped", "ignored", "flakyFailure", "flakyError", "rerunFailure", "rerunError" -> {
                        if (id == null) throw new IOException("Outcome outside testcase in " + path);
                        Outcome next = switch (name) {
                            case "failure" -> { failed++; yield Outcome.FAIL; }
                            case "error" -> { errored++; yield Outcome.FAIL; }
                            case "skipped", "ignored" -> { ignored++; yield Outcome.IGNORED; }
                            default -> Outcome.AMBIGUOUS;
                        };
                        outcome = outcome == Outcome.PASS || outcome == next ? next : Outcome.AMBIGUOUS;
                    }
                    default -> {} // properties, attachments and failure messages are not evidence
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                switch (reader.getLocalName()) {
                    case "testcase" -> {
                        // APKSim can keep only the last result and put an earlier failure in properties.
                        if (retried && outcome != Outcome.FAIL) outcome = Outcome.AMBIGUOUS;
                        // Repeated IDs could be retries, duplicate shards or parameter-name collisions.
                        // They cannot supply a unique verdict or a trustworthy duration.
                        if (outcomes.put(id, outcome) != null) {
                            outcomes.put(id, Outcome.AMBIGUOUS);
                            times.remove(id);
                            untimed.remove(id);
                        }
                        count++;
                        id = null;
                    }
                    case "testsuite", "testsuites" -> {
                        Suite suite = suites.pop();
                        if (!suite.matches(count, failed, errored, ignored)) {
                            inconsistent.add(path.toString());
                        }
                    }
                    default -> {}
                }
            }
        }
        if (count == 0) inconsistent.add(path.toString());
    }
}
