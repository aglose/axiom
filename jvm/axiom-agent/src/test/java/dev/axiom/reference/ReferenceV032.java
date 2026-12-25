package dev.axiom.reference;

import dev.axiom.cli.AxiomMain.GoldenStore;
import dev.axiom.cli.AxiomMain.SelectionResult;
import dev.axiom.cli.AxiomMain.WitnessRecord;
import dev.axiom.cli.AxiomMain.WitnessSet;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.DynamicAtoms;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

/**
 * {@code snapshot}, {@code select}, the golden store readers and the witness reader as released
 * in v0.3.2: the reference that the optimized code must agree with, output for output. The
 * method bodies are verbatim, except that they call the accessors of {@code AxiomMain}'s records,
 * hash with {@link ReferenceHasherV032} and print nothing. Do not "improve" this class.
 */
public final class ReferenceV032 {

    private static final int MAGIC_STORE = 0x41584232; // "AXB2"

    private ReferenceV032() {}

    /** Serial hash of the repository; no list of source files, so {@code DynamicAtoms} walks the repository itself. */
    public static AxiomCanonicalHasher.HashStats hash(Path repo, String target) throws IOException {
        ReferenceHasherV032.HashStats stats = ReferenceHasherV032.hashRepositoryWithStats(repo, target);
        return new AxiomCanonicalHasher.HashStats(
                stats.classFileCount(), stats.xmlResourceCount(), stats.manifestAndAssetCount(), stats.atoms(), stats.serviceFiles());
    }

    public static void runSnapshot(Path repo, Path witnessDir, Path outFile, String target)
            throws IOException {
        AxiomCanonicalHasher.HashStats stats = hash(repo, target);
        Map<String, String> atoms = stats.atoms();
        WitnessSet witnessSet = readWitnesses(witnessDir, repo);
        Map<String, WitnessRecord> witnesses = witnessSet.records();
        // Files, resources and services that tests looked up: hashed now, re-hashed from the working tree by `select`
        atoms.putAll(DynamicAtoms.compute(repo, witnessSet.dynamicAtoms(), stats));

        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
            w.write("#AXIOM-GOLDEN-V1\n");
            for (Map.Entry<String, String> e : atoms.entrySet()) {
                w.write("A\t" + e.getKey() + "\t" + e.getValue() + "\n");
            }
            for (WitnessRecord rec : witnesses.values()) {
                w.write("T\t" + rec.testId() + "\t" + (rec.passed() ? "1" : "0")
                        + "\t" + (rec.sealed() ? "1" : "0") + "\t" + rec.durationUs() + "\t"
                        + String.join(",", rec.atoms()) + "\n");
            }
        }
    }

    public static SelectionResult computeSelection(Path repo, Path goldenFile, String target) throws IOException {
        GoldenStore golden = readGolden(goldenFile);
        AxiomCanonicalHasher.HashStats stats = hash(repo, target);
        Map<String, String> currentAtoms = stats.atoms();
        // FILE:/RES:/SVC: atoms exist only because a test looked that up; re-hash exactly those
        List<String> dynamicKeys = new ArrayList<>();
        for (String key : golden.atoms().keySet()) {
            if (DynamicAtoms.isDynamic(key)) dynamicKeys.add(key);
        }
        if (!dynamicKeys.isEmpty()) {
            currentAtoms.putAll(DynamicAtoms.compute(repo, dynamicKeys, stats));
        }

        int missingFromCurrent = 0;
        Set<String> changedAtoms = new TreeSet<>();
        for (Map.Entry<String, String> e : golden.atoms().entrySet()) {
            String cur = currentAtoms.get(e.getKey());
            if (cur == null) {
                missingFromCurrent++;
                changedAtoms.add(e.getKey());
            } else if (!cur.equals(e.getValue())) {
                changedAtoms.add(e.getKey());
            }
        }
        if (golden.atoms().size() >= 100 && missingFromCurrent > golden.atoms().size() / 2) {
            System.err.printf(
                    "[axiom] WARNING: %d / %d baseline atoms are missing under --repo %s (%d .class files hashed). "
                            + "Check that --repo matches the workspace root used for `snapshot` (including sibling composites) and that modules are compiled.%n",
                    missingFromCurrent, golden.atoms().size(), repo.toAbsolutePath(), stats.classFileCount());
        }
        for (String curKey : currentAtoms.keySet()) {
            if (!golden.atoms().containsKey(curKey)) {
                changedAtoms.add(curKey);
            }
        }

        // Build inverted index: atom -> tests
        Map<String, Set<String>> inverted = new HashMap<>();
        for (WitnessRecord rec : golden.tests().values()) {
            for (String atom : rec.atoms()) {
                inverted.computeIfAbsent(atom, k -> new HashSet<>()).add(rec.testId());
            }
        }

        Set<String> toRun = new TreeSet<>();
        Map<String, List<String>> reasons = new TreeMap<>();

        for (String changed : changedAtoms) {
            Set<String> impacted = inverted.get(changed);
            if (impacted != null) {
                for (String testId : impacted) {
                    toRun.add(testId);
                    reasons.computeIfAbsent(testId, k -> new ArrayList<>()).add(changed);
                }
            }
        }

        // Conservative soundness: any previously failed, unsealed, or zero-atom test MUST run.
        for (WitnessRecord rec : golden.tests().values()) {
            if (!rec.passed()) {
                toRun.add(rec.testId());
                reasons.computeIfAbsent(rec.testId(), k -> new ArrayList<>()).add("PREVIOUSLY_FAILED");
            } else if (!rec.sealed()) {
                toRun.add(rec.testId());
                reasons.computeIfAbsent(rec.testId(), k -> new ArrayList<>()).add("UNSEALED");
            } else if (rec.atoms().isEmpty()) {
                toRun.add(rec.testId());
                reasons.computeIfAbsent(rec.testId(), k -> new ArrayList<>()).add("EMPTY_WITNESS");
            }
        }

        // Soundness: newly added or renamed @Test methods present in HEAD but absent from
        // baseline golden.atoms() MUST always be scheduled to run.
        for (String curKey : currentAtoms.keySet()) {
            if (curKey.startsWith("TDECL:") && !golden.atoms().containsKey(curKey)) {
                String newTestId = curKey.substring("TDECL:".length());
                if (!golden.tests().containsKey(newTestId)) {
                    toRun.add(newTestId);
                    reasons.computeIfAbsent(newTestId, k -> new ArrayList<>()).add("NEW_TEST");
                }
            }
        }

        Set<String> toSkip = new TreeSet<>(golden.tests().keySet());
        toSkip.removeAll(toRun);
        return new SelectionResult(changedAtoms, toRun, toSkip, reasons, golden.tests().size());
    }

    public static GoldenStore readGolden(Path goldenFile) throws IOException {
        if (goldenFile.toString().endsWith(".axb")) {
            return readBinary(goldenFile);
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

    public static GoldenStore readBinary(Path inFile) throws IOException {
        try (DataInputStream dis = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(Files.newInputStream(inFile), 65536)))) {
            int magic = dis.readInt();
            if (magic != MAGIC_STORE) {
                throw new IOException("Invalid AXB magic header: 0x" + Integer.toHexString(magic));
            }
            int atomCount = dis.readInt();
            String[] atomKeys = new String[atomCount];
            String[] atomHashes = new String[atomCount];
            for (int i = 0; i < atomCount; i++) {
                atomKeys[i] = dis.readUTF();
                atomHashes[i] = dis.readUTF();
            }
            int testCount = dis.readInt();
            String[] testIds = new String[testCount];
            boolean[] testPassed = new boolean[testCount];
            boolean[] testSealed = new boolean[testCount];
            long[] testDurationUs = new long[testCount];
            for (int t = 0; t < testCount; t++) {
                testIds[t] = dis.readUTF();
                int flags = dis.readUnsignedByte();
                testPassed[t] = (flags & 1) != 0;
                testSealed[t] = (flags & 2) != 0;
                testDurationUs[t] = readVarLong(dis);
            }
            int[][] inverted = new int[atomCount][];
            int[] empty = new int[0];
            for (int a = 0; a < atomCount; a++) {
                int len = readVarInt(dis);
                if (len == 0) {
                    inverted[a] = empty;
                } else {
                    int[] arr = new int[len];
                    int prev = 0;
                    for (int j = 0; j < len; j++) {
                        prev += readVarInt(dis);
                        arr[j] = prev;
                    }
                    inverted[a] = arr;
                }
            }
            return toGoldenStore(atomKeys, atomHashes, testIds, testPassed, testSealed, testDurationUs, inverted);
        }
    }

    private static GoldenStore toGoldenStore(
            String[] atomKeys, String[] atomHashes, String[] testIds, boolean[] testPassed,
            boolean[] testSealed, long[] testDurationUs, int[][] invertedIndex) {
        Map<String, String> atoms = new TreeMap<>();
        for (int i = 0; i < atomKeys.length; i++) {
            if (!atomHashes[i].isEmpty()) {
                atoms.put(atomKeys[i], atomHashes[i]);
            }
        }
        List<List<String>> testAtoms = new ArrayList<>(testIds.length);
        for (int t = 0; t < testIds.length; t++) testAtoms.add(new ArrayList<>());
        for (int a = 0; a < invertedIndex.length; a++) {
            String key = atomKeys[a];
            for (int t : invertedIndex[a]) {
                testAtoms.get(t).add(key);
            }
        }
        Map<String, WitnessRecord> tests = new TreeMap<>();
        for (int t = 0; t < testIds.length; t++) {
            tests.put(testIds[t], new WitnessRecord(
                    testIds[t], testPassed[t], testSealed[t], testDurationUs[t], testAtoms.get(t)));
        }
        return new GoldenStore(atoms, tests);
    }

    private static int readVarInt(DataInputStream dis) throws IOException {
        int shift = 0;
        int result = 0;
        while (true) {
            int b = dis.readUnsignedByte();
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
    }

    private static long readVarLong(DataInputStream dis) throws IOException {
        int shift = 0;
        long result = 0;
        while (true) {
            int b = dis.readUnsignedByte();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
    }

    private static final class RawWitness {
        boolean passed = true;
        boolean hasEmptyExecution = false;
        long durationUs;
        final TreeSet<String> atoms = new TreeSet<>();
        final TreeSet<String> taints = new TreeSet<>();
        final TreeSet<String> lookups = new TreeSet<>();
    }

    public static WitnessSet readWitnesses(Path witnessDir, Path repo) throws IOException {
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
            for (Path f : files) {
                try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.isBlank()) continue;
                        String testId = extractJsonString(line, "\"test\":\"");
                        if (testId == null) continue;
                        RawWitness raw = raws.computeIfAbsent(testId, k -> new RawWitness());
                        raw.passed &= line.contains("\"passed\":true");
                        raw.durationUs = Math.max(raw.durationUs, extractJsonLong(line, "\"duration_us\":"));
                        List<String> lineAtoms = extractJsonStringArray(line, "\"atoms\":[");
                        List<String> lineLookups = extractJsonStringArray(line, "\"lookups\":[");
                        if (lineAtoms.isEmpty() && lineLookups.isEmpty()) {
                            raw.hasEmptyExecution = true;
                        }
                        raw.atoms.addAll(lineAtoms);
                        raw.taints.addAll(extractJsonStringArray(line, "\"taints\":["));
                        raw.lookups.addAll(lineLookups);
                        if (!line.contains("\"sealed\":true") && !line.contains("\"taints\":[\"")) {
                            raw.taints.add("UNSEALED_BY_RECORDER"); // witness from an agent that gives no reason
                        }
                    }
                }
            }
        }

        DynamicAtoms.RepoIndex index = repo != null ? new DynamicAtoms.RepoIndex(repo) : null;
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
            if (raw.hasEmptyExecution && !raw.atoms.isEmpty()) {
                reasons.add("EMPTY_WITNESS");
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
}
