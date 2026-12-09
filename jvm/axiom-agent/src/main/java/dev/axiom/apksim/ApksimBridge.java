package dev.axiom.apksim;

import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.AxiomCanonicalHasher;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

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
        String json;
        try (InputStream raw = Files.newInputStream(depsFile)) {
            InputStream in = depsFile.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> classes = extractJsonStringArray(json, "\"classes\":");
        Map<String, Set<String>> testToClasses = new TreeMap<>();

        int testsPos = json.indexOf("\"tests\":");
        if (testsPos >= 0) {
            int objStart = json.indexOf('{', testsPos);
            if (objStart >= 0) {
                int idx = objStart + 1;
                while (idx < json.length()) {
                    idx = skipWsAndCommas(json, idx);
                    if (idx >= json.length() || json.charAt(idx) == '}') break;
                    if (json.charAt(idx) != '"') {
                        idx++;
                        continue;
                    }
                    int[] next = new int[1];
                    String testId = readQuotedString(json, idx, next);
                    idx = next[0];
                    int arrStart = json.indexOf('[', idx);
                    if (arrStart < 0) break;
                    int arrEnd = json.indexOf(']', arrStart);
                    if (arrEnd < 0) break;
                    String arrBody = json.substring(arrStart + 1, arrEnd).trim();
                    Set<String> reached = new TreeSet<>();
                    if (!arrBody.isEmpty()) {
                        for (String tok : arrBody.split(",")) {
                            String t = tok.trim();
                            if (!t.isEmpty()) {
                                int ci = Integer.parseInt(t);
                                if (ci >= 0 && ci < classes.size()) {
                                    reached.add(classes.get(ci));
                                }
                            }
                        }
                    }
                    testToClasses.put(testId, reached);
                    idx = arrEnd + 1;
                }
            }
        }
        return new ApksimDeps(classes, testToClasses);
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
        AxiomMain.GoldenStore golden = AxiomMain.readGolden(goldenFile);
        Map<String, String> currentAtoms = AxiomCanonicalHasher.hashRepository(repoRoot, target);
        ApksimDeps deps = readDeps(apksimDepsFile);
        if (strictBuildFiles && changedFiles != null) {
            for (String f : changedFiles) {
                if (f.endsWith(".gradle") || f.endsWith(".gradle.kts")
                        || f.endsWith("libs.versions.toml") || f.endsWith("gradle.properties")) {
                    Set<String> all = new TreeSet<>(deps.testToClasses().keySet());
                    return new ApksimSelection(
                            Set.of(), all, Set.of(), true,
                            "BUILD_FILE_CHANGE:" + f,
                            formatAmInstrumentClassArg(all, deps.testToClasses().keySet()));
                }
            }
        }
        return selectFromAtoms(golden.atoms(), currentAtoms, deps);
    }

    public static ApksimSelection selectFromAtoms(
            Map<String, String> baseAtoms,
            Map<String, String> headAtoms,
            ApksimDeps deps) {
        Set<String> changedAtoms = new TreeSet<>();
        for (Map.Entry<String, String> e : baseAtoms.entrySet()) {
            String cur = headAtoms.get(e.getKey());
            if (cur == null || !cur.equals(e.getValue())) {
                changedAtoms.add(e.getKey());
            }
        }
        for (String k : headAtoms.keySet()) {
            if (!baseAtoms.containsKey(k)) {
                changedAtoms.add(k);
            }
        }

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
                if (!deps.testToClasses().containsKey(tid)) {
                    newTests.add(tid);
                }
            }
        }

        Set<String> selected = new TreeSet<>(newTests);
        if (fallbackReason != null) {
            selected.addAll(deps.testToClasses().keySet());
            return new ApksimSelection(
                    changedClasses,
                    selected,
                    Set.of(),
                    true,
                    fallbackReason,
                    formatAmInstrumentClassArg(selected, deps.testToClasses().keySet()));
        }

        for (Map.Entry<String, Set<String>> e : deps.testToClasses().entrySet()) {
            if (e.getValue().isEmpty()) {
                // Crashed or unrecorded test -> conservatively always run
                selected.add(e.getKey());
                continue;
            }
            for (String cls : changedClasses) {
                if (e.getValue().contains(cls)) {
                    selected.add(e.getKey());
                    break;
                }
            }
        }

        Set<String> skipped = new TreeSet<>(deps.testToClasses().keySet());
        skipped.removeAll(selected);
        return new ApksimSelection(
                changedClasses,
                selected,
                skipped,
                false,
                "",
                formatAmInstrumentClassArg(selected, deps.testToClasses().keySet()));
    }

    /**
     * Formats selected tests for {@code am instrument -e class ...} / {@code apksim instrument.py},
     * collapsing to whole class names whenever every test method in a class is selected.
     */
    public static String formatAmInstrumentClassArg(Set<String> selectedTests, Set<String> allKnownTests) {
        Map<String, Set<String>> knownByClass = new LinkedHashMap<>();
        for (String t : allKnownTests) {
            int h = t.indexOf('#');
            if (h > 0) knownByClass.computeIfAbsent(t.substring(0, h), k -> new TreeSet<>()).add(t);
        }
        Map<String, Set<String>> selByClass = new TreeMap<>();
        for (String t : selectedTests) {
            int h = t.indexOf('#');
            if (h > 0) selByClass.computeIfAbsent(t.substring(0, h), k -> new TreeSet<>()).add(t);
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : selByClass.entrySet()) {
            Set<String> allInCls = knownByClass.get(e.getKey());
            if (allInCls != null && !allInCls.isEmpty() && e.getValue().containsAll(allInCls) && e.getValue().size() > 1) {
                parts.add(e.getKey());
            } else {
                parts.addAll(e.getValue());
            }
        }
        return String.join(",", parts);
    }

    private static List<String> extractJsonStringArray(String json, String key) {
        List<String> out = new ArrayList<>();
        int pos = json.indexOf(key);
        if (pos < 0) return out;
        int idx = json.indexOf('[', pos);
        if (idx < 0) return out;
        idx++;
        while (idx < json.length()) {
            idx = skipWsAndCommas(json, idx);
            if (idx >= json.length() || json.charAt(idx) == ']') break;
            if (json.charAt(idx) == '"') {
                int[] next = new int[1];
                out.add(readQuotedString(json, idx, next));
                idx = next[0];
            } else {
                idx++;
            }
        }
        return out;
    }

    private static int skipWsAndCommas(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == ',') i++;
            else break;
        }
        return i;
    }

    private static String readQuotedString(String s, int startQuote, int[] nextOut) {
        StringBuilder sb = new StringBuilder();
        int i = startQuote + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '\\' && i < s.length()) {
                sb.append(s.charAt(i++));
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        nextOut[0] = i;
        return sb.toString();
    }
}
