package dev.axiom.apksim;

import dev.axiom.apksim.ApksimBridge.ApksimSelection;
import dev.axiom.apksim.ApksimInputs.Baseline;
import dev.axiom.cli.AxiomMain;
import dev.axiom.cli.Promotion;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.TreeMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Offline APKSim commands. No Android SDK, runner or device is invoked here. */
public final class ApksimCli {
    private ApksimCli() {}

    record Report(int version, String baselineStatus, Baseline baseline, String targetRevision,
                  boolean inventoryProvided, long selectionMs, Set<String> changedClasses,
                  boolean fullSuiteFallback, String fallbackReason, Set<String> selected, Set<String> skipped,
                  Set<String> unrecorded, ApksimPlan plan) {}

    private static String require(Map<String, String> flags, String key) {
        String value = flags.get(key);
        if (value == null || value.isBlank() || value.equals("true")) {
            throw new IllegalArgumentException("Missing value for --" + key);
        }
        return value;
    }

    private static Path file(Map<String, String> flags, String key) {
        return Path.of(require(flags, key));
    }

    private static Path optional(Map<String, String> flags, String key) {
        return flags.containsKey(key) ? file(flags, key) : null;
    }

    private static Long limit(Map<String, String> flags, String key) {
        return flags.containsKey(key) ? Long.valueOf(require(flags, key)) : null;
    }

    private static boolean enabled(Map<String, String> flags, String key) {
        return switch (flags.getOrDefault(key, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("--" + key + " expects true or false");
        };
    }

    public static int run(String command, Map<String, String> flags) throws IOException {
        if (command.equals("apksim-verify")) {
            if (enabled(flags, "strict") && enabled(flags, "report-only")) {
                throw new IllegalArgumentException("Choose --strict or --report-only");
            }
            return ApksimVerifier.verify(file(flags, "report"), file(flags, "xml"),
                    require(flags, "target-revision"), optional(flags, "compare"), optional(flags, "out"),
                    enabled(flags, "strict"), limit(flags, "wall-ms"));
        }
        if (command.equals("apksim-baseline")) {
            Path golden = file(flags, "golden");
            Path deps = file(flags, "deps");
            ApksimBridge.goldenAtoms(golden);
            if (!ApksimInputs.recording(deps).versioned()) throw new IOException("Record APKSim version 1 first");
            ApksimInputs.write(file(flags, "out"), identity(flags, golden, deps));
        } else {
            select(flags);
        }
        return 0;
    }

    private static Baseline identity(Map<String, String> flags, Path golden, Path deps) throws IOException {
        return Baseline.of(golden, deps, require(flags, "base-revision"), require(flags, "target"),
                require(flags, "variant"));
    }

    private static List<String> changedFiles(Path diff) throws IOException {
        List<String> changes = new ArrayList<>();
        try (var in = Files.newBufferedReader(diff)) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.startsWith("diff --git ")) addPaths(line, changes);
            }
        }
        return changes;
    }

    private static void addPaths(String line, List<String> changes) throws IOException {
        // Either or both names can be C-quoted. Build-file suffixes are ASCII.
        String paths = line.substring("diff --git ".length());
        int split;
        if (paths.startsWith("\"a/")) {
            split = paths.indexOf("\" ") + 1;
        } else if (paths.contains(" \"b/")) {
            split = paths.indexOf(" \"b/");
        } else {
            split = paths.indexOf(" b/");
            if (split != paths.lastIndexOf(" b/")) {
                // A literal " b/" within an unquoted path. Match identical old/new names.
                split = paths.length() / 2;
                if (!paths.startsWith(" b/", split)
                        || !paths.substring(2, split).equals(paths.substring(split + 3))) {
                    throw new IOException("Ambiguous git diff header: " + line);
                }
            }
        }
        if (split <= 0) throw new IOException("Cannot parse git diff header: " + line);
        String oldPath = paths.substring(0, split).replace("\"", "");
        String newPath = paths.substring(split + 1).replace("\"", "");
        if (!oldPath.startsWith("a/") || !newPath.startsWith("b/")) {
            throw new IOException("Cannot parse git diff header: " + line);
        }
        changes.add(oldPath.substring(2));
        changes.add(newPath.substring(2));
    }

    public static void promote(Promotion input, Map<String, String> flags, Path stage) throws IOException {
        Path deps = file(flags, "deps");
        Baseline baseline = identity(flags, input.golden(), deps);
        if (!baseline.equals(ApksimInputs.read(file(flags, "baseline"), Baseline.class))) {
            throw new IOException("APKSim baseline mismatch");
        }
        var old = ApksimInputs.recording(deps);
        if (!old.versioned()) throw new IOException("Expected APKSim recording version 1");
        for (String id : input.inventory()) ApksimInputs.testId(id);
        Set<String> required = flags.containsKey("required") ? ApksimInputs.ids(file(flags, "required")) : Set.of();
        if (!input.inventory().containsAll(required)) throw new IOException("Required test outside inventory");
        var head = AxiomCanonicalHasher.hashRepository(input.repo(), input.target());
        if (head.keySet().stream().noneMatch(k -> k.startsWith("H:"))) throw new IOException("No compiled classes at HEAD");
        var selection = ApksimBridge.select(ApksimBridge.goldenAtoms(input.golden()), head, old,
                changedFiles(file(flags, "diff-file")), input.inventory(), required);
        var fresh = flags.containsKey("fresh-deps") ? ApksimInputs.recording(file(flags, "fresh-deps"))
                : new ApksimInputs.Recording(true, List.of(), Map.of());
        if (!fresh.versioned()) throw new IOException("Expected fresh APKSim recording version 1");
        Set<String> reusable = new TreeSet<>(selection.skippedTests());
        reusable.removeAll(required);
        input.checkCoverage(fresh.tests().keySet(), reusable);
        if (!fresh.tests().isEmpty() || flags.containsKey("xml")) {
            ApksimVerifier.requirePassing(file(flags, "xml"), fresh.tests().keySet());
        }

        // Indexes are local to each recording. Rebuild one dictionary, dropping retired classes.
        Map<String, Integer> dictionary = new LinkedHashMap<>();
        Map<String, int[]> tests = new TreeMap<>();
        for (String id : input.inventory()) {
            var source = fresh.tests().containsKey(id) ? fresh : old;
            int[] indexes = source.tests().get(id).clone();
            for (int i = 0; i < indexes.length; i++) {
                String name = source.classes().get(indexes[i]);
                indexes[i] = dictionary.computeIfAbsent(name, ignored -> dictionary.size());
            }
            tests.put(id, indexes);
        }
        Path golden = stage.resolve("golden.axb");
        Path merged = stage.resolve("deps.json");
        AxiomBinaryStore.writeBinary(golden, new AxiomMain.GoldenStore(head, Map.of()));
        ApksimInputs.write(merged, Map.of("version", 1, "classes", dictionary.keySet(), "tests", tests));
        ApksimInputs.write(stage.resolve("baseline.json"),
                Baseline.of(golden, merged, input.revision(), input.target(), baseline.variant()));
    }

    public static ApksimSelection select(Map<String, String> flags) throws IOException {
        long start = System.nanoTime();
        Path repo = file(flags, "repo");
        Path golden = file(flags, "golden");
        Path deps = file(flags, "deps");
        Path baselineFile = optional(flags, "baseline");
        Path report = optional(flags, "report");
        Path out = optional(flags, "out");
        String revision = report == null ? null : require(flags, "target-revision");
        boolean planning = flags.containsKey("max-cases") || flags.containsKey("max-time-ms")
                || flags.containsKey("durations") || flags.containsKey("required");
        if (planning && report == null) throw new IOException("Planning requires --report and --target-revision");
        if (report != null && out != null && report.toAbsolutePath().normalize().equals(out.toAbsolutePath().normalize())) {
            throw new IOException("--out and --report must be different files");
        }
        Baseline baseline = null;
        if (baselineFile != null) {
            baseline = identity(flags, golden, deps);
            if (!baseline.equals(ApksimInputs.read(baselineFile, Baseline.class))) {
                throw new IOException("APKSim baseline mismatch. Check base revision, target, variant and both artifact digests.");
            }
        } else if (flags.containsKey("base-revision") || flags.containsKey("variant")) {
            throw new IOException("Checking a revision or variant requires --baseline");
        } else if (report != null) {
            baseline = Baseline.of(golden, deps, null, flags.get("target"), null);
        }
        var recording = ApksimInputs.recording(deps);
        if (baselineFile != null && !recording.versioned()) throw new IOException("Expected APKSim recording version 1");
        Set<String> inventory = flags.containsKey("inventory") ? ApksimInputs.ids(file(flags, "inventory")) : null;
        if (inventory != null && inventory.isEmpty()) throw new IOException("Empty --inventory. List the current full suite.");
        List<String> changes = enabled(flags, "strict-build-files")
                ? changedFiles(file(flags, "diff-file")) : List.of();
        Set<String> required = flags.containsKey("required") ? ApksimInputs.ids(file(flags, "required")) : Set.of();
        if (inventory != null && !inventory.containsAll(required)) {
            throw new IOException("Required test missing from current --inventory");
        }
        ApksimSelection sel = ApksimBridge.select(repo, golden, recording, flags.get("target"), changes, inventory, required);
        long ms = (System.nanoTime() - start) / 1_000_000;
        String status = baselineFile == null ? "UNVERIFIED" : "VALIDATED";
        String filter = sel.amInstrumentClassArg();
        if (report != null) {
            ApksimPlan plan = planning ? ApksimPlan.create(sel.selectedTests(), sel.skippedTests(), required,
                    limit(flags, "max-cases"), limit(flags, "max-time-ms"), optional(flags, "durations")) : null;
            if (plan != null && plan.tests().size() != sel.selectedTests().size()) {
                filter = ApksimBridge.formatFilter(plan.tests(), plan.notPlanned());
            }
            Set<String> unrecorded = new TreeSet<>();
            for (String id : sel.selectedTests()) {
                int[] indexes = recording.tests().get(id);
                if (indexes == null || indexes.length == 0) unrecorded.add(id);
            }
            ApksimInputs.write(report, new Report(1, status, baseline, revision, inventory != null, ms,
                    sel.changedClasses(), sel.fullSuiteFallback(), sel.fallbackReason(), sel.selectedTests(),
                    sel.skippedTests(), unrecorded, plan));
            if (plan != null) System.out.printf("[axiom-apksim] PLAN=%d budget=%s unknownDurations=%d%n",
                    plan.tests().size(), plan.budgetStatus(), plan.unknownDurations().size());
        }
        if (out != null) {
            if (out.getParent() != null) Files.createDirectories(out.getParent());
            Files.writeString(out, filter);
        }
        System.out.printf("[axiom-apksim] Selected in %d ms | baseline=%s | changedClasses=%d | impact=%d | skipped=%d%s%n",
                ms, status, sel.changedClasses().size(), sel.selectedTests().size(), sel.skippedTests().size(),
                sel.fullSuiteFallback() ? " | FALLBACK=" + sel.fallbackReason() : "");
        if (!filter.isEmpty()) System.out.println("  -e class " + filter);
        return sel;
    }
}
