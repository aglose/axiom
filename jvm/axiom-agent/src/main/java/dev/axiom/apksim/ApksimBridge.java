package dev.axiom.apksim;

import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.store.AtomDiff;
import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Pillar 4 Bridge between Axiom's canonical bytecode/resource diff engine and {@code apksim}'s
 * {@code deps.json.gz} UI test dependency recordings.
 *
 * <p>Eliminates whole-file and comment-only false positives in {@code apksim --affected-by}:
 * <ul>
 *   <li>Comment, formatting, and line-number edits produce 0 semantically changed bytecode atoms
 *       → selects 0 UI tests.</li>
 *   <li>Edits to one class inside a multi-class Kotlin file only select UI tests reaching that
 *       specific semantically changed JVM class (not every class compiled from that file).</li>
 *   <li>Newly added {@code @Test} declarations ({@code TDECL:}) are automatically scheduled.</li>
 *   <li>Manifest/raw-asset ({@code ENV:robolectric}) or unmapped XML resource edits conservatively
 *       fall back to all recorded UI tests so false negatives stay at 0.</li>
 * </ul>
 */
public final class ApksimBridge {

    private ApksimBridge() {}

    public record ApksimDeps(
            List<String> classes,
            Map<String, Set<String>> testToClasses) {}

    public record ApksimSelection(
            Set<String> changedClasses,
            Set<String> selectedTests,
            Set<String> skippedTests,
            boolean fullSuiteFallback,
            String fallbackReason,
            String amInstrumentClassArg) {}

    /** Parses an {@code apksim} {@code deps.json.gz} (or plain {@code .json}) dependency recording. */
    public static ApksimDeps readDeps(Path depsFile) throws IOException {
        return ApksimInputs.recording(depsFile).expand();
    }

    /**
     * Computes exact impacted {@code apksim} UI tests by intersecting {@code deps.json.gz} with
     * Axiom's canonical bytecode &amp; resource diff between {@code goldenStore} and compiled HEAD.
     */
    public static ApksimSelection select(
            Path repoRoot,
            Path goldenFile,
            Path apksimDepsFile,
            String target) throws IOException {
        return select(repoRoot, goldenFile, apksimDepsFile, target, false, List.of());
    }

    public static ApksimSelection select(
            Path repoRoot,
            Path goldenFile,
            Path apksimDepsFile,
            String target,
            boolean strictBuildFiles,
            List<String> changedFiles) throws IOException {
        return select(repoRoot, goldenFile, ApksimInputs.recording(apksimDepsFile), target,
                strictBuildFiles ? changedFiles : List.of(), null, Set.of());
    }

    static Map<String, String> goldenAtoms(Path goldenFile) throws IOException {
        Map<String, String> atoms;
        if (goldenFile.toString().endsWith(".axb")) {
            atoms = AxiomBinaryStore.readAtomHashes(goldenFile);
        } else {
            atoms = new HashMap<>();
            try (var in = Files.newBufferedReader(goldenFile)) {
                String header = in.readLine();
                if (header == null || !header.matches("#AXIOM-GOLDEN-V[12]( .*)?")) {
                    throw new IOException("Invalid AXG header in " + goldenFile);
                }
                java.util.Set<String> seenMeta = null;
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (line.startsWith("T\t") && line.split("\t", 6).length == 6) continue;
                    int sep = line.indexOf('\t', 2);
                    if (!line.startsWith("A\t") || sep <= 2 || sep == line.length() - 1) {
                        throw new IOException("Invalid AXG row in " + goldenFile);
                    }
                    String key = line.substring(2, sep);
                    if (dev.axiom.hash.TaskEnvironments.isTaskMetadataAtom(key)) {
                        if (seenMeta == null) seenMeta = new java.util.HashSet<>();
                        if (!seenMeta.add(key)) throw new IOException("Invalid AXG row in " + goldenFile);
                        continue;
                    }
                    if (atoms.put(key, line.substring(sep + 1)) != null) {
                        throw new IOException("Invalid AXG row in " + goldenFile);
                    }
                }
            }
        }
        if (atoms.keySet().stream().noneMatch(k -> k.startsWith("H:") || k.startsWith("M:"))) {
            throw new IOException("No bytecode in " + goldenFile + ". Rebuild the baseline after compilation.");
        }
        return atoms;
    }

    static ApksimSelection select(Path repoRoot, Path goldenFile, ApksimInputs.Recording deps, String target,
                                  List<String> changedFiles, Set<String> inventory, Set<String> required) throws IOException {
        return select(goldenAtoms(goldenFile), AxiomCanonicalHasher.hashRepository(repoRoot, target),
                deps, changedFiles, inventory, required);
    }

    static ApksimSelection select(Map<String, String> base, Map<String, String> head,
            ApksimInputs.Recording deps, List<String> changedFiles, Set<String> inventory, Set<String> required) throws IOException {
        String fallback = null;
        if (changedFiles != null) {
            for (String f : changedFiles) {
                if (f.endsWith(".gradle") || f.endsWith(".gradle.kts")
                        || f.endsWith("libs.versions.toml") || f.endsWith("gradle.properties")) {
                    fallback = "BUILD_FILE_CHANGE:" + f;
                    break;
                }
            }
        }
        if (fallback == null && head.keySet().stream().noneMatch(k -> k.startsWith("H:"))) {
            throw new IOException("No compiled classes at HEAD. Compile the requested target first.");
        }
        Set<String> known = deps.tests().keySet();
        if (inventory == null && !known.containsAll(required)) {
            // A smoke list can also reveal an unrecorded ID when no full inventory is available.
            known = new HashSet<>(known);
            known.addAll(required);
        }
        return compute(base, head, known, inventory, fallback, deps::affectedBy);
    }

    public static ApksimSelection selectFromAtoms(
            Map<String, String> baseAtoms, Map<String, String> headAtoms, ApksimDeps deps) {
        return compute(baseAtoms, headAtoms, deps.testToClasses().keySet(), null, null, changed -> id -> {
            Set<String> reached = deps.testToClasses().get(id);
            return reached == null || reached.isEmpty() || !java.util.Collections.disjoint(reached, changed);
        });
    }

    private static ApksimSelection compute(
            Map<String, String> baseAtoms, Map<String, String> headAtoms, Set<String> recorded,
            Set<String> inventory, String forcedFallback, Function<Set<String>, Predicate<String>> matcher) {
        Set<String> changedAtoms = AtomDiff.between(baseAtoms, headAtoms).atoms();

        // Check conservative fallback triggers (AndroidManifest / binary assets / XML resources)
        String fallbackReason = null;
        Set<String> changedClasses = new TreeSet<>();
        Set<String> newTests = new TreeSet<>();

        for (String atom : changedAtoms) {
            if (atom.startsWith("ENV:")) {
                fallbackReason = "ENV_CHANGE:" + atom;
            } else if (atom.startsWith("R:")) {
                // Only fall back if no class-level mapping covers this resource change
                if (fallbackReason == null) {
                    fallbackReason = "RESOURCE_CHANGE:" + atom;
                }
            } else if (atom.startsWith("M:") || atom.startsWith("F:")) {
                int hash = atom.indexOf('#');
                if (hash > 2) changedClasses.add(atom.substring(2, hash));
            } else if (atom.startsWith("H:")) {
                changedClasses.add(atom.substring(2));
            } else if (atom.startsWith("TDECL:") && !baseAtoms.containsKey(atom)) {
                String tid = atom.substring("TDECL:".length());
                if (inventory == null && !recorded.contains(tid)) {
                    newTests.add(tid);
                }
            }
        }

        if (forcedFallback != null) fallbackReason = forcedFallback;
        // A current inventory supersedes deleted recordings and unrelated JVM test declarations.
        Set<String> suite = inventory != null ? inventory : recorded;
        Set<String> selected = new TreeSet<>(newTests);
        Set<String> skipped = new TreeSet<>();
        Predicate<String> affected = fallbackReason == null ? matcher.apply(changedClasses) : id -> true;
        for (String id : suite) {
            if (affected.test(id)) selected.add(id);
            else skipped.add(id);
        }
        return new ApksimSelection(changedClasses, selected, skipped, fallbackReason != null,
                fallbackReason == null ? "" : fallbackReason, formatFilter(selected, skipped));
    }

    /**
     * Formats selected tests for {@code am instrument -e class ...} / {@code apksim instrument.py},
     * collapsing to whole class names whenever every test method in a class is selected.
     */
    public static String formatAmInstrumentClassArg(Set<String> selectedTests, Set<String> allKnownTests) {
        Set<String> skipped = new HashSet<>(allKnownTests);
        skipped.removeAll(selectedTests);
        return formatFilter(selectedTests, skipped);
    }

    static String formatFilter(Set<String> selectedTests, Set<String> skipped) {
        if (selectedTests.isEmpty()) return "";
        Set<String> partial = new HashSet<>();
        for (String id : skipped) partial.add(id.substring(0, id.indexOf('#')));
        Map<String, List<String>> byClass = new TreeMap<>();
        for (String id : selectedTests) {
            byClass.computeIfAbsent(id.substring(0, id.indexOf('#')), k -> new ArrayList<>()).add(id);
        }
        List<String> parts = new ArrayList<>();
        byClass.forEach((cls, ids) -> {
            if (ids.size() > 1 && !partial.contains(cls)) parts.add(cls);
            else {
                ids.sort(null);
                for (String id : ids) parts.add(id.replace("\\", "\\\\").replace(",", "\\,"));
            }
        });
        return String.join(",", parts);
    }
}
