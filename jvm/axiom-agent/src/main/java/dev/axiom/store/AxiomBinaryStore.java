package dev.axiom.store;

import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.AscendingMaps;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UTFDataFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Phase 4A Compact Binary Content-Addressed Golden Witness Store ({@code .axb}) &amp; Commit Delta Engine ({@code .axd}).
 *
 * <p>Replaces repeated ASCII atom strings in {@code .axg} with:
 * <ul>
 *   <li>Deduplicated Atom Dictionary ({@code u32 atomId -> (atomKey, 16-byte hash)})</li>
 *   <li>Deduplicated Test Dictionary ({@code u32 testId -> (testName, flags, durationUs)})</li>
 *   <li>Delta-varint-encoded Inverted Index ({@code atomId -> sorted testIds}) + GZIP stream</li>
 * </ul>
 * Achieves &gt;20x compression vs text {@code .axg} and sub-5ms BitSet union queries with zero external deps.
 */
public final class AxiomBinaryStore {

    private static final int MAGIC_STORE = 0x41584233; // "AXB3"
    private static final int MAGIC_DELTA = 0x41584434; // "AXD4" (dictionary + delta-varint encoded)

    private AxiomBinaryStore() {}

    private static void requireMagic(int magic, int expected, Path file) throws IOException {
        if (magic == expected) return;
        // AXB1–2 and AXD1–3
        if (magic == 0x41584231 || magic == 0x41584232 || magic == 0x41584431
                || magic == 0x41584432 || magic == 0x41584433) {
            throw new IOException(file + " was made by Axiom v0.12.x or older, which recorded less. Run a full"
                    + " capture and `axiomatic snapshot` with this version, and change the cache key if CI restores this file.");
        }
        throw new IOException(file + (expected == MAGIC_STORE ? " is not an .axb baseline" : " is not an .axd delta")
                + " this version can read. Check the path, or run a full capture and `axiomatic snapshot` with this version.");
    }

    /** Fast in-memory queryable binary store backed by dense integer IDs &amp; BitSets. */
    public static final class IndexedStore {
        public final String[] atomKeys;
        public final String[] atomHashes;
        public final Map<String, Integer> atomKeyToId;
        public final String[] testIds;
        public final boolean[] testPassed;
        public final boolean[] testSealed;
        public final long[] testDurationUs;
        public final int[][] invertedIndex; // atomId -> sorted testIdx[]
        public final boolean[] testHasNonTaskAtom;
        public final boolean atomsStrictlyAscending;
        private volatile java.util.SortedMap<String, String> hashedAtomView;

        IndexedStore(
                String[] atomKeys,
                String[] atomHashes,
                String[] testIds,
                boolean[] testPassed,
                boolean[] testSealed,
                long[] testDurationUs,
                int[][] invertedIndex,
                boolean[] testHasNonTaskAtom) {
            this.atomKeys = atomKeys;
            this.atomHashes = atomHashes;
            this.testIds = testIds;
            this.testPassed = testPassed;
            this.testSealed = testSealed;
            this.testDurationUs = testDurationUs;
            this.invertedIndex = invertedIndex;
            this.testHasNonTaskAtom = testHasNonTaskAtom;
            this.atomsStrictlyAscending = AscendingMaps.isStrictlyAscending(atomKeys, atomKeys.length);
            this.atomKeyToId = new LazyAtomIds(atomKeys);
        }

        /** Looks up {@code key}'s index in {@link #atomKeys}, or {@code -1} if absent. */
        public int findAtomId(String key) {
            if (atomsStrictlyAscending) {
                int idx = Arrays.binarySearch(atomKeys, key);
                return idx >= 0 ? idx : -1;
            }
            Integer id = atomKeyToId.get(key);
            return id == null ? -1 : id;
        }

        /**
         * Inclusive-exclusive index range in {@link #atomKeys} of keys starting with {@code prefix}.
         * Requires {@link #atomsStrictlyAscending}.
         */
        public int[] prefixRange(String prefix) {
            int last = prefix.length() - 1;
            if (last < 0 || prefix.charAt(last) == Character.MAX_VALUE) {
                return new int[] {0, atomKeys.length};
            }
            String after = prefix.substring(0, last) + (char) (prefix.charAt(last) + 1);
            int lo = lowerBound(atomKeys, 0, atomKeys.length, prefix);
            int hi = lowerBound(atomKeys, lo, atomKeys.length, after);
            return new int[] {lo, hi};
        }

        /**
         * Compact naturally-sorted view of all non-empty hashed atoms in this store without
         * building a {@link TreeMap}. Requires {@link #atomsStrictlyAscending}.
         */
        public java.util.SortedMap<String, String> hashedAtomMap() {
            java.util.SortedMap<String, String> view = hashedAtomView;
            if (view != null) return view;
            int count = 0;
            for (int i = 0; i < atomKeys.length; i++) {
                if (!atomHashes[i].isEmpty()) count++;
            }
            int[] indices = null;
            if (count != atomKeys.length) {
                indices = new int[count];
                int n = 0;
                for (int i = 0; i < atomKeys.length; i++) {
                    if (!atomHashes[i].isEmpty()) indices[n++] = i;
                }
            }
            view = new SortedArrayAtomMap(atomKeys, atomHashes, indices, 0, count);
            hashedAtomView = view;
            return view;
        }

        /** Sub-millisecond BitSet union selection over changed canonical atom keys. */
        public Set<String> selectImpactedTests(Set<String> changedAtomKeys) {
            BitSet runBits = new BitSet(testIds.length);
            for (String key : changedAtomKeys) {
                Integer atomId = atomKeyToId.get(key);
                if (atomId != null) {
                    for (int tIdx : invertedIndex[atomId]) {
                        runBits.set(tIdx);
                    }
                }
            }
            for (int t = 0; t < testIds.length; t++) {
                if (!testPassed[t] || !testSealed[t]) {
                    runBits.set(t);
                }
            }
            Set<String> out = new TreeSet<>();
            for (int t = runBits.nextSetBit(0); t >= 0; t = runBits.nextSetBit(t + 1)) {
                out.add(testIds[t]);
            }
            return out;
        }

        public AxiomMain.GoldenStore toGoldenStore() {
            Map<String, String> atoms;
            if (AscendingMaps.isStrictlyAscending(atomKeys, atomKeys.length)) {
                // What writeBinary writes. The same map as below, built without a million comparisons.
                int[] hashed = new int[atomKeys.length];
                int n = 0;
                for (int i = 0; i < atomKeys.length; i++) {
                    if (!atomHashes[i].isEmpty()) hashed[n++] = i;
                }
                atoms = AscendingMaps.treeMap(n, i -> atomKeys[hashed[i]], i -> atomHashes[hashed[i]]);
            } else {
                atoms = new TreeMap<>();
                for (int i = 0; i < atomKeys.length; i++) {
                    if (!atomHashes[i].isEmpty()) {
                        atoms.put(atomKeys[i], atomHashes[i]);
                    }
                }
            }
            int[] atomsPerTest = new int[testIds.length];
            for (int[] postings : invertedIndex) {
                for (int t : postings) {
                    // a posting to a test that does not exist fails below, where it always did
                    if (t >= 0 && t < atomsPerTest.length) atomsPerTest[t]++;
                }
            }
            List<List<String>> testAtoms = new ArrayList<>(testIds.length);
            for (int t = 0; t < testIds.length; t++) testAtoms.add(new ArrayList<>(atomsPerTest[t]));
            for (int a = 0; a < invertedIndex.length; a++) {
                String key = atomKeys[a];
                for (int t : invertedIndex[a]) {
                    testAtoms.get(t).add(key);
                }
            }
            Map<String, AxiomMain.WitnessRecord> tests = new TreeMap<>();
            for (int t = 0; t < testIds.length; t++) {
                tests.put(testIds[t], new AxiomMain.WitnessRecord(
                        testIds[t], testPassed[t], testSealed[t], testDurationUs[t], testAtoms.get(t)));
            }
            return new AxiomMain.GoldenStore(atoms, tests);
        }
    }

    /** {@code atomKey -> atomId}, built when first asked for: selecting against a store does not need it. */
    private static final class LazyAtomIds extends AbstractMap<String, Integer> {
        private final String[] atomKeys;
        private Map<String, Integer> ids;

        LazyAtomIds(String[] atomKeys) {
            this.atomKeys = atomKeys;
        }

        private synchronized Map<String, Integer> ids() {
            if (ids == null) {
                Map<String, Integer> map = new HashMap<>(atomKeys.length * 2);
                for (int i = 0; i < atomKeys.length; i++) {
                    map.put(atomKeys[i], i);
                }
                ids = map;
            }
            return ids;
        }

        @Override
        public Integer get(Object key) {
            return ids().get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return ids().containsKey(key);
        }

        @Override
        public int size() {
            return ids().size();
        }

        @Override
        public Set<Map.Entry<String, Integer>> entrySet() {
            return java.util.Collections.unmodifiableMap(ids()).entrySet();
        }
    }

    public record CommitDelta(
            String commitSha,
            String parentSha,
            String baseFingerprint,
            Set<String> removedTests,
            Map<String, String> upsertedAtoms,
            Set<String> removedAtoms,
            Map<String, AxiomMain.WitnessRecord> updatedTests) {}

    /** Writes a {@link AxiomMain.GoldenStore} into compact binary {@code .axb} format. */
    public static void writeBinary(Path outFile, AxiomMain.GoldenStore store) throws IOException {
        if (outFile.getParent() != null) Files.createDirectories(outFile.getParent());

        // Ensure every atom referenced by any test is in the dictionary (even external/dynamic atoms)
        TreeMap<String, String> allAtoms = new TreeMap<>(store.atoms());
        for (AxiomMain.WitnessRecord rec : store.tests().values()) {
            for (String a : rec.atoms()) {
                allAtoms.putIfAbsent(a, "");
            }
        }

        List<String> atomKeys = new ArrayList<>(allAtoms.keySet());
        Map<String, Integer> atomToId = new HashMap<>(atomKeys.size() * 2);
        for (int i = 0; i < atomKeys.size(); i++) atomToId.put(atomKeys.get(i), i);

        List<AxiomMain.WitnessRecord> tests = new ArrayList<>(store.tests().values());
        @SuppressWarnings("unchecked")
        List<Integer>[] inverted = new List[atomKeys.size()];
        for (int t = 0; t < tests.size(); t++) {
            for (String a : tests.get(t).atoms()) {
                Integer aId = atomToId.get(a);
                if (aId != null) {
                    if (inverted[aId] == null) inverted[aId] = new ArrayList<>(4);
                    inverted[aId].add(t);
                }
            }
        }

        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(outFile), 65536)))) {
            dos.writeInt(MAGIC_STORE);
            dos.writeInt(atomKeys.size());
            for (String k : atomKeys) {
                dos.writeUTF(k);
                dos.writeUTF(allAtoms.get(k));
            }
            dos.writeInt(tests.size());
            for (AxiomMain.WitnessRecord r : tests) {
                dos.writeUTF(r.testId());
                int flags = (r.passed() ? 1 : 0) | (r.sealed() ? 2 : 0);
                dos.writeByte(flags);
                writeVarLong(dos, r.durationUs());
            }
            // Write delta-varint-encoded inverted posting lists
            for (int a = 0; a < atomKeys.size(); a++) {
                List<Integer> list = inverted[a];
                if (list == null || list.isEmpty()) {
                    writeVarInt(dos, 0);
                } else {
                    writeVarInt(dos, list.size());
                    int prev = 0;
                    for (int tIdx : list) {
                        writeVarInt(dos, tIdx - prev);
                        prev = tIdx;
                    }
                }
            }
        }
    }

    /** Reads a compact binary {@code .axb} store directly into an {@link IndexedStore} without materializing {@code atomKeyToId}. */
    public static IndexedStore readIndexed(Path inFile) throws IOException {
        return read(inFile);
    }

    /** Reads a compact binary {@code .axb} store directly into an {@link IndexedStore}. */
    public static IndexedStore readBinary(Path inFile) throws IOException {
        IndexedStore store = read(inFile);
        store.atomKeyToId.size(); // ready for queries when this returns, as it always was
        return store;
    }

    /** The {@link AxiomMain.GoldenStore} of a {@code .axb} file: {@code readBinary(inFile).toGoldenStore()} without the query index. */
    public static AxiomMain.GoldenStore readGoldenStore(Path inFile) throws IOException {
        return read(inFile).toGoldenStore();
    }

    /** APKSim needs only the dictionary. Validate the remaining stream without retaining witnesses. */
    public static Map<String, String> readAtomHashes(Path file) throws IOException {
        try (InputStream gzip = new GZIPInputStream(Files.newInputStream(file), 65536)) {
            StoreInput in = new StoreInput(gzip);
            requireMagic(in.readInt(), MAGIC_STORE, file);
            int atoms = in.readInt();
            if (atoms < 0) throw new IOException("Invalid AXB atom count");
            Map<String, String> hashes = new HashMap<>();
            java.util.Set<String> seenMeta = null;
            for (int i = 0; i < atoms; i++) {
                String key = in.readUTF();
                String hash = in.readUTF();
                if (dev.axiom.hash.TaskEnvironments.isTaskMetadataAtom(key)) {
                    if (seenMeta == null) seenMeta = new java.util.HashSet<>();
                    if (!hash.isEmpty() && !seenMeta.add(key)) throw new IOException("Duplicate AXB atom " + key);
                    continue;
                }
                // A witness can reference an external atom with no hash.
                if (!hash.isEmpty() && hashes.put(key, hash) != null) throw new IOException("Duplicate AXB atom " + key);
            }
            int tests = in.readInt();
            if (tests < 0) throw new IOException("Invalid AXB test count");
            for (int i = 0; i < tests; i++) {
                in.skipUTF();
                in.readUnsignedByte();
                readVarLong(in);
            }
            for (int i = 0; i < atoms; i++) {
                int size = readVarInt(in);
                if (size < 0) throw new IOException("Invalid AXB posting count");
                long test = 0;
                for (int j = 0; j < size; j++) {
                    int delta = readVarInt(in);
                    test += delta;
                    if (delta < 0 || test >= tests) throw new IOException("Invalid AXB test index");
                }
            }
            // A final read also checks the gzip trailer.
            if (in.pos != in.limit || gzip.read() != -1) throw new IOException("Trailing AXB data in " + file);
            return hashes;
        }
    }

    /**
     * The tests of a store and how long each took, in the order the store has them.
     *
     * @param durationsUs microseconds, one per test id
     */
    public record TestTable(String[] testIds, long[] durationsUs) {}

    /**
     * The test table of a {@code .axb} file and nothing else. Atom keys and hashes are stepped
     * over without becoming strings, and the posting lists, which come last, are not read at
     * all: a reader that only asks which tests exist and how long they take holds nothing of
     * the rest, which is nearly all of a store.
     */
    public static TestTable readTestTable(Path inFile) throws IOException {
        try (InputStream gzip = new GZIPInputStream(Files.newInputStream(inFile), 65536)) {
            StoreInput dis = new StoreInput(gzip);
            int magic = dis.readInt();
            requireMagic(magic, MAGIC_STORE, inFile);
            int atomCount = dis.readInt();
            for (int i = 0; i < atomCount; i++) {
                dis.skipUTF();
                dis.skipUTF();
            }
            int testCount = dis.readInt();
            String[] testIds = new String[testCount];
            long[] durationsUs = new long[testCount];
            for (int t = 0; t < testCount; t++) {
                testIds[t] = dis.readUTF();
                dis.readUnsignedByte(); // passed and sealed
                durationsUs[t] = readVarLong(dis);
            }
            return new TestTable(testIds, durationsUs);
        }
    }

    private static IndexedStore read(Path inFile) throws IOException {
        try (InputStream gzip = new GZIPInputStream(Files.newInputStream(inFile), 65536)) {
            StoreInput dis = new StoreInput(gzip);
            int magic = dis.readInt();
            requireMagic(magic, MAGIC_STORE, inFile);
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
            boolean[] testHasNonTaskAtom = new boolean[testCount];
            int[] empty = new int[0];
            for (int a = 0; a < atomCount; a++) {
                int len = readVarInt(dis);
                if (len == 0) {
                    inverted[a] = empty;
                } else {
                    int[] arr = new int[len];
                    int prev = 0;
                    boolean nonTask = !dev.axiom.hash.TaskEnvironments.isTaskEnvironmentAtom(atomKeys[a]);
                    for (int j = 0; j < len; j++) {
                        prev += readVarInt(dis);
                        if (prev < 0 || prev >= testCount || (j != 0 && prev < arr[j - 1])) {
                            throw new IOException("Invalid AXB posting in " + inFile);
                        }
                        arr[j] = prev;
                        if (nonTask && prev >= 0 && prev < testCount) {
                            testHasNonTaskAtom[prev] = true;
                        }
                    }
                    inverted[a] = arr;
                }
            }
            if (dis.pos != dis.limit || gzip.read() != -1) throw new IOException("Trailing AXB data in " + inFile);
            return new IndexedStore(
                    atomKeys, atomHashes, testIds, testPassed, testSealed, testDurationUs, inverted, testHasNonTaskAtom);
        }
    }

    /** Computes a minimal atomic {@link CommitDelta} between two {@link AxiomMain.GoldenStore} snapshots. */
    public static CommitDelta computeDelta(
            String parentSha,
            String commitSha,
            AxiomMain.GoldenStore before,
            AxiomMain.GoldenStore after) {
        Map<String, String> upserted = new TreeMap<>();
        Set<String> removed = new TreeSet<>();
        for (Map.Entry<String, String> e : after.atoms().entrySet()) {
            if (!e.getValue().equals(before.atoms().get(e.getKey()))) {
                upserted.put(e.getKey(), e.getValue());
            }
        }
        for (String k : before.atoms().keySet()) {
            if (!after.atoms().containsKey(k)) {
                removed.add(k);
            }
        }
        Map<String, AxiomMain.WitnessRecord> updatedTests = new TreeMap<>();
        for (Map.Entry<String, AxiomMain.WitnessRecord> e : after.tests().entrySet()) {
            AxiomMain.WitnessRecord prev = before.tests().get(e.getKey());
            AxiomMain.WitnessRecord cur = e.getValue();
            // Ignore durationUs timing jitter — only emit a test delta if semantic witness changed!
            if (prev == null
                    || prev.passed() != cur.passed()
                    || prev.sealed() != cur.sealed()
                    || !prev.atoms().equals(cur.atoms())) {
                updatedTests.put(e.getKey(), cur);
            }
        }
        Set<String> deleted = new TreeSet<>(before.tests().keySet());
        deleted.removeAll(after.tests().keySet());
        return new CommitDelta(commitSha, parentSha, fingerprint(before), deleted, upserted, removed, updatedTests);
    }

    // Text and packed stores can enumerate atoms in different orders. Ignore timing jitter, as
    // computeDelta does, but bind every selection input to the exact logical parent.
    private static String fingerprint(AxiomMain.GoldenStore store) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var out = new DataOutputStream(new java.security.DigestOutputStream(
                    java.io.OutputStream.nullOutputStream(), digest))) {
                out.writeInt(store.atoms().size());
                for (var e : new TreeMap<>(store.atoms()).entrySet()) {
                    out.writeUTF(e.getKey());
                    out.writeUTF(e.getValue());
                }
                for (var t : new TreeMap<>(store.tests()).values()) {
                    out.writeUTF(t.testId());
                    out.writeBoolean(t.passed());
                    out.writeBoolean(t.sealed());
                    out.writeInt(t.atoms().size());
                    for (String atom : t.atoms().stream().sorted().toList()) out.writeUTF(atom);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Applies a {@link CommitDelta} atomically onto a base store to advance {@code main}'s Golden Store. */
    public static AxiomMain.GoldenStore applyDelta(AxiomMain.GoldenStore base, CommitDelta delta) {
        if (!fingerprint(base).equals(delta.baseFingerprint())) {
            throw new IllegalArgumentException("Delta belongs to a different baseline");
        }
        Map<String, String> atoms = new TreeMap<>(base.atoms());
        for (String r : delta.removedAtoms()) atoms.remove(r);
        atoms.putAll(delta.upsertedAtoms());

        Map<String, AxiomMain.WitnessRecord> tests = new TreeMap<>(base.tests());
        delta.removedTests().forEach(tests::remove);
        tests.putAll(delta.updatedTests());
        return new AxiomMain.GoldenStore(atoms, tests);
    }

    public static void writeDelta(Path outFile, CommitDelta delta) throws IOException {
        if (outFile.getParent() != null) Files.createDirectories(outFile.getParent());
        // Build deduplicated local atom dictionary for updated tests (eliminates 100MB+ repeated strings)
        TreeSet<String> dictSet = new TreeSet<>();
        for (AxiomMain.WitnessRecord rec : delta.updatedTests().values()) {
            dictSet.addAll(rec.atoms());
        }
        List<String> dict = new ArrayList<>(dictSet);
        Map<String, Integer> atomToId = new HashMap<>(dict.size() * 2);
        for (int i = 0; i < dict.size(); i++) atomToId.put(dict.get(i), i);

        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(outFile), 65536)))) {
            dos.writeInt(MAGIC_DELTA);
            dos.writeUTF(delta.commitSha());
            dos.writeUTF(delta.parentSha());
            dos.writeUTF(delta.baseFingerprint());
            dos.writeInt(delta.removedTests().size());
            for (String id : delta.removedTests()) dos.writeUTF(id);
            dos.writeInt(delta.upsertedAtoms().size());
            for (Map.Entry<String, String> e : delta.upsertedAtoms().entrySet()) {
                dos.writeUTF(e.getKey());
                dos.writeUTF(e.getValue());
            }
            dos.writeInt(delta.removedAtoms().size());
            for (String r : delta.removedAtoms()) dos.writeUTF(r);
            dos.writeInt(dict.size());
            for (String a : dict) dos.writeUTF(a);
            dos.writeInt(delta.updatedTests().size());
            for (AxiomMain.WitnessRecord rec : delta.updatedTests().values()) {
                dos.writeUTF(rec.testId());
                dos.writeByte((rec.passed() ? 1 : 0) | (rec.sealed() ? 2 : 0));
                writeVarLong(dos, rec.durationUs());
                int[] ids = new int[rec.atoms().size()];
                int n = 0;
                for (String a : rec.atoms()) {
                    Integer id = atomToId.get(a);
                    if (id != null) ids[n++] = id;
                }
                java.util.Arrays.sort(ids, 0, n);
                writeVarInt(dos, n);
                int prev = 0;
                for (int i = 0; i < n; i++) {
                    writeVarInt(dos, ids[i] - prev);
                    prev = ids[i];
                }
            }
        }
    }

    public static CommitDelta readDelta(Path inFile) throws IOException {
        try (DataInputStream dis = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(Files.newInputStream(inFile), 65536)))) {
            int magic = dis.readInt();
            requireMagic(magic, MAGIC_DELTA, inFile);
            String commitSha = dis.readUTF();
            String parentSha = dis.readUTF();
            String fingerprint = dis.readUTF();
            int deletedCount = dis.readInt();
            Set<String> deleted = new TreeSet<>();
            for (int i = 0; i < deletedCount; i++) deleted.add(dis.readUTF());
            int upCount = dis.readInt();
            Map<String, String> upserted = new TreeMap<>();
            for (int i = 0; i < upCount; i++) upserted.put(dis.readUTF(), dis.readUTF());
            int remCount = dis.readInt();
            Set<String> removed = new TreeSet<>();
            for (int i = 0; i < remCount; i++) removed.add(dis.readUTF());

            String[] dict = new String[dis.readInt()];
            for (int i = 0; i < dict.length; i++) dict[i] = dis.readUTF();

            int testCount = dis.readInt();
            Map<String, AxiomMain.WitnessRecord> tests = new TreeMap<>();
            for (int i = 0; i < testCount; i++) {
                String id = dis.readUTF();
                int flags = dis.readUnsignedByte();
                long dur = readVarLong(dis);
                int aCount = readVarInt(dis);
                List<String> atoms = new ArrayList<>(aCount);
                int prev = 0;
                for (int j = 0; j < aCount; j++) {
                    prev += readVarInt(dis);
                    atoms.add(dict[prev]);
                }
                tests.put(id, new AxiomMain.WitnessRecord(id, (flags & 1) != 0, (flags & 2) != 0, dur, atoms));
            }
            if (dis.read() != -1 || deleted.size() != deletedCount || upserted.size() != upCount
                    || removed.size() != remCount || tests.size() != testCount) {
                throw new IOException("Invalid AXD contents in " + inFile);
            }
            return new CommitDelta(commitSha, parentSha, fingerprint, deleted, upserted, removed, tests);
        }
    }

    private static void writeVarInt(DataOutputStream dos, int v) throws IOException {
        int val = v;
        while ((val & ~0x7F) != 0) {
            dos.writeByte((val & 0x7F) | 0x80);
            val >>>= 7;
        }
        dos.writeByte(val);
    }

    /**
     * Reads what {@link DataInputStream} reads ({@code readInt}, {@code readUnsignedByte},
     * {@code readUTF}), from one large buffer and without a lock per byte: a store has millions
     * of strings and variable-length integers.
     */
    private static final class StoreInput {
        private final InputStream in;
        private final byte[] buf = new byte[1 << 18]; // longer than the longest string (2 + 65535 bytes)
        private int pos;
        private int limit;
        private char[] chars = new char[256];

        StoreInput(InputStream in) {
            this.in = in;
        }

        /** Makes {@code n} bytes available at {@code pos}, or fails as {@code DataInputStream.readFully} does. */
        private void require(int n) throws IOException {
            if (limit - pos >= n) return;
            System.arraycopy(buf, pos, buf, 0, limit - pos);
            limit -= pos;
            pos = 0;
            while (limit < n) {
                int read = in.read(buf, limit, buf.length - limit);
                if (read < 0) throw new EOFException();
                limit += read;
            }
        }

        int readUnsignedByte() throws IOException {
            if (pos == limit) require(1);
            return buf[pos++] & 0xFF;
        }

        int readInt() throws IOException {
            require(4);
            byte[] b = buf;
            int p = pos;
            pos = p + 4;
            return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
        }

        String readUTF() throws IOException {
            require(2);
            int utflen = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            require(utflen);
            int start = pos;
            int end = start + utflen;
            pos = end;
            byte[] b = buf;
            int i = start;
            while (i < end && b[i] >= 0) i++;
            if (i == end) {
                // Nothing but ASCII, as in every atom key and hash: one char per byte
                return new String(b, start, utflen, StandardCharsets.ISO_8859_1);
            }
            return decodeModifiedUtf8(b, start, utflen);
        }

        /** Steps over what {@link #readUTF} would read. */
        void skipUTF() throws IOException {
            require(2);
            int utflen = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            require(utflen);
            pos += utflen;
        }

        /** The decoding loop of {@code DataInputStream.readUTF}, with its failures. */
        private String decodeModifiedUtf8(byte[] bytearr, int start, int utflen) throws UTFDataFormatException {
            if (chars.length < utflen) chars = new char[utflen * 2];
            char[] chararr = chars;
            int count = 0;
            int n = 0;
            while (count < utflen) {
                int c = bytearr[start + count] & 0xff;
                int char2;
                int char3;
                switch (c >> 4) {
                    case 0, 1, 2, 3, 4, 5, 6, 7 -> {
                        // 0xxxxxxx
                        count++;
                        chararr[n++] = (char) c;
                    }
                    case 12, 13 -> {
                        // 110x xxxx   10xx xxxx
                        count += 2;
                        if (count > utflen) {
                            throw new UTFDataFormatException("malformed input: partial character at end");
                        }
                        char2 = bytearr[start + count - 1];
                        if ((char2 & 0xC0) != 0x80) {
                            throw new UTFDataFormatException("malformed input around byte " + count);
                        }
                        chararr[n++] = (char) (((c & 0x1F) << 6) | (char2 & 0x3F));
                    }
                    case 14 -> {
                        // 1110 xxxx  10xx xxxx  10xx xxxx
                        count += 3;
                        if (count > utflen) {
                            throw new UTFDataFormatException("malformed input: partial character at end");
                        }
                        char2 = bytearr[start + count - 2];
                        char3 = bytearr[start + count - 1];
                        if (((char2 & 0xC0) != 0x80) || ((char3 & 0xC0) != 0x80)) {
                            throw new UTFDataFormatException("malformed input around byte " + (count - 1));
                        }
                        chararr[n++] = (char) (((c & 0x0F) << 12) | ((char2 & 0x3F) << 6) | (char3 & 0x3F));
                    }
                    default ->
                        // 10xx xxxx,  1111 xxxx
                        throw new UTFDataFormatException("malformed input around byte " + count);
                }
            }
            return new String(chararr, 0, n);
        }
    }

    private static int readVarInt(StoreInput dis) throws IOException {
        int shift = 0;
        int result = 0;
        while (true) {
            int b = dis.readUnsignedByte();
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
    }

    private static long readVarLong(StoreInput dis) throws IOException {
        int shift = 0;
        long result = 0;
        while (true) {
            int b = dis.readUnsignedByte();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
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

    private static void writeVarLong(DataOutputStream dos, long v) throws IOException {
        long val = v;
        while ((val & ~0x7FL) != 0L) {
            dos.writeByte(((int) val & 0x7F) | 0x80);
            val >>>= 7;
        }
        dos.writeByte((int) val);
    }

    private static int lowerBound(String[] keys, int lo, int hi, String target) {
        int l = lo;
        int r = hi;
        while (l < r) {
            int mid = (l + r) >>> 1;
            if (keys[mid].compareTo(target) < 0) {
                l = mid + 1;
            } else {
                r = mid;
            }
        }
        return l;
    }

    /**
     * Read-only naturally-sorted {@link java.util.SortedMap} backed by flat ascending key/value
     * arrays (with optional indirection when some dictionary keys have empty hashes). Avoids
     * allocating a million-node {@link TreeMap} while keeping {@code O(log N)} lookups and
     * {@code subMap} views for {@link AtomDiff}, {@link AscendingMaps}, and metadata decoding.
     */
    private static final class SortedArrayAtomMap extends AbstractMap<String, String>
            implements java.util.SortedMap<String, String> {
        private final String[] keys;
        private final String[] values;
        private final int[] indices; // null when every entry in keys[] is included directly
        private final int from;
        private final int to;

        SortedArrayAtomMap(String[] keys, String[] values, int[] indices, int from, int to) {
            this.keys = keys;
            this.values = values;
            this.indices = indices;
            this.from = from;
            this.to = to;
        }

        private String keyAt(int pos) {
            return keys[indices == null ? pos : indices[pos]];
        }

        private String valueAt(int pos) {
            return values[indices == null ? pos : indices[pos]];
        }

        private int lowerBoundPos(String target) {
            int l = from;
            int r = to;
            while (l < r) {
                int mid = (l + r) >>> 1;
                if (keyAt(mid).compareTo(target) < 0) {
                    l = mid + 1;
                } else {
                    r = mid;
                }
            }
            return l;
        }

        @Override
        public int size() {
            return to - from;
        }

        @Override
        public boolean isEmpty() {
            return to <= from;
        }

        @Override
        public String get(Object key) {
            if (!(key instanceof String k)) return null;
            int pos = lowerBoundPos(k);
            return pos < to && keyAt(pos).equals(k) ? valueAt(pos) : null;
        }

        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof String k)) return false;
            int pos = lowerBoundPos(k);
            return pos < to && keyAt(pos).equals(k);
        }

        @Override
        public java.util.Comparator<? super String> comparator() {
            return null;
        }

        @Override
        public String firstKey() {
            if (isEmpty()) throw new java.util.NoSuchElementException();
            return keyAt(from);
        }

        @Override
        public String lastKey() {
            if (isEmpty()) throw new java.util.NoSuchElementException();
            return keyAt(to - 1);
        }

        @Override
        public java.util.SortedMap<String, String> subMap(String fromKey, String toKey) {
            if (fromKey.compareTo(toKey) > 0) {
                throw new IllegalArgumentException("fromKey > toKey");
            }
            int lo = lowerBoundPos(fromKey);
            int hi = lowerBoundPos(toKey);
            return new SortedArrayAtomMap(keys, values, indices, lo, Math.max(lo, hi));
        }

        @Override
        public java.util.SortedMap<String, String> headMap(String toKey) {
            int hi = lowerBoundPos(toKey);
            return new SortedArrayAtomMap(keys, values, indices, from, hi);
        }

        @Override
        public java.util.SortedMap<String, String> tailMap(String fromKey) {
            int lo = lowerBoundPos(fromKey);
            return new SortedArrayAtomMap(keys, values, indices, lo, to);
        }

        @Override
        public Set<String> keySet() {
            return new java.util.AbstractSet<>() {
                @Override public int size() { return to - from; }
                @Override public boolean contains(Object o) { return containsKey(o); }
                @Override public java.util.Iterator<String> iterator() {
                    return new java.util.Iterator<>() {
                        private int pos = from;
                        @Override public boolean hasNext() { return pos < to; }
                        @Override public String next() {
                            if (pos >= to) throw new java.util.NoSuchElementException();
                            return keyAt(pos++);
                        }
                    };
                }
            };
        }

        @Override
        public Set<Map.Entry<String, String>> entrySet() {
            return new java.util.AbstractSet<>() {
                @Override public int size() { return to - from; }
                @Override public java.util.Iterator<Map.Entry<String, String>> iterator() {
                    return new java.util.Iterator<>() {
                        private int pos = from;
                        @Override public boolean hasNext() { return pos < to; }
                        @Override public Map.Entry<String, String> next() {
                            if (pos >= to) throw new java.util.NoSuchElementException();
                            int p = pos++;
                            return new AbstractMap.SimpleImmutableEntry<>(keyAt(p), valueAt(p));
                        }
                    };
                }
            };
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
}
