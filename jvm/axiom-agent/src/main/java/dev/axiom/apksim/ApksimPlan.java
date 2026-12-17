package dev.axiom.apksim;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Advisory budgets. The runner always gets the complete union, even when it does not fit. */
record ApksimPlan(Set<String> tests, Set<String> required, Set<String> notPlanned, String notPlannedReason,
                  Long maxCases, Long maxTimeMs, long knownTimeMs, Set<String> unknownDurations,
                  Long excessCases, Long minimumExcessMs, String budgetStatus) {

    static ApksimPlan create(Set<String> selected, Set<String> skipped, Set<String> required,
                             Long maxCases, Long maxTimeMs, Path durations) throws IOException {
        if ((maxCases != null && maxCases < 0) || (maxTimeMs != null && maxTimeMs < 0)) {
            throw new IOException("Test budgets must be nonnegative");
        }
        Set<String> tests = selected;
        Set<String> notPlanned = skipped;
        if (!selected.containsAll(required)) {
            tests = new TreeSet<>(selected);
            tests.addAll(required);
            notPlanned = new TreeSet<>(skipped);
            notPlanned.removeAll(required);
        }
        Map<String, Long> history = new HashMap<>();
        if (durations != null) {
            try (var reader = Files.newBufferedReader(durations)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    if (line.isBlank()) continue;
                    int tab = line.lastIndexOf('\t');
                    if (tab < 1) throw new IOException("Expected Class#method<TAB>milliseconds in " + durations);
                    String id = ApksimInputs.testId(line.substring(0, tab));
                    long ms;
                    try {
                        ms = Long.parseLong(line.substring(tab + 1));
                    } catch (NumberFormatException e) {
                        throw new IOException("Expected integer milliseconds for " + id + " in " + durations, e);
                    }
                    if (ms < 0 || history.put(id, ms) != null) throw new IOException("Invalid duration for " + id);
                }
            }
        }
        long known = 0;
        Set<String> unknown = tests;
        if (!history.isEmpty()) {
            unknown = new TreeSet<>();
            for (String id : tests) {
                Long ms = history.get(id);
                if (ms == null) unknown.add(id);
                else known = Math.addExact(known, ms);
            }
        }
        Long excess = maxCases == null ? null : Math.max(0, tests.size() - maxCases);
        Long overMs = maxTimeMs == null ? null : Math.max(0, known - maxTimeMs);
        String status;
        if (maxCases == null && maxTimeMs == null) status = "UNLIMITED";
        else if ((excess != null && excess > 0) || (overMs != null && overMs > 0)) status = "OVER";
        else if (maxTimeMs != null && !unknown.isEmpty()) status = "UNKNOWN";
        else status = "FITS";
        return new ApksimPlan(tests, required, notPlanned, "NO_RECORDED_IMPACT", maxCases, maxTimeMs,
                known, unknown, excess, overMs, status);
    }
}
