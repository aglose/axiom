package dev.axiom.reference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.cli.AxiomMain.GoldenStore;
import dev.axiom.cli.AxiomMain.SelectionResult;
import dev.axiom.cli.AxiomMain.WitnessRecord;
import dev.axiom.hash.AscendingMaps;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.DynamicAtoms;
import dev.axiom.store.AtomDiff;
import dev.axiom.store.AxiomBinaryStore;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ForkJoinPool;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code select} and {@code snapshot} hash in parallel, read the store with their own reader and
 * compare atoms side by side. None of that may change one output. Every test here runs the
 * current code and the serial code of v0.3.2 ({@link ReferenceV032}, {@link ReferenceHasherV032})
 * on the same input and expects the same result, in the same order.
 */
class SelectSpeedEquivalenceTest {

    // ---- one class file -------------------------------------------------------------------

    @Test
    void aClassFileHashesToTheSameAtomsAsInV032() throws Exception {
        int compared = 0;
        for (long seed = 0; seed < 40; seed++) {
            for (String name : SyntheticRepo.CLASS_NAMES) {
                for (int variant = 0; variant < 4; variant++) {
                    compared += sameAtoms(SyntheticRepo.mainClass(name, seed, variant), name + " seed " + seed);
                }
            }
            compared += sameAtoms(SyntheticRepo.testClass("com/demo/Some" + seed + "Test", seed, 5, seed % 2 == 0), "test " + seed);
        }
        assertTrue(compared > 1500, "only " + compared + " classes compared");
    }

    @Test
    void realClassFilesHashToTheSameAtomsAsInV032() throws Exception {
        int compared = 0;
        for (String name : List.of(
                "java/lang/String", "java/util/HashMap", "java/util/concurrent/ConcurrentHashMap", "java/util/regex/Pattern",
                "java/nio/file/Files", "java/lang/invoke/MethodHandles$Lookup", "java/util/stream/Collectors", "java/math/BigInteger",
                "java/util/Formatter", "java/lang/Character", "java/time/LocalDate", "java/util/Locale")) {
            try (InputStream in = ClassLoader.getSystemResourceAsStream(name + ".class")) {
                if (in != null) compared += sameAtoms(in.readAllBytes(), name);
            }
        }
        // compiled by javac and kotlinc, with everything real builds put into a class file
        for (Class<?> anchor : List.of(org.junit.jupiter.api.Assertions.class, org.junit.Assert.class, org.objectweb.asm.ClassReader.class, AxiomMain.class)) {
            Path location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isDirectory(location)) {
                try (var files = Files.walk(location)) {
                    for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                        compared += sameAtoms(Files.readAllBytes(file), file.toString());
                    }
                }
            } else {
                try (JarFile jar = new JarFile(location.toFile())) {
                    for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements(); ) {
                        JarEntry entry = entries.nextElement();
                        if (!entry.getName().endsWith(".class")) continue;
                        try (InputStream in = jar.getInputStream(entry)) {
                            compared += sameAtoms(in.readAllBytes(), entry.getName());
                        }
                    }
                }
            }
        }
        assertTrue(compared > 300, "only " + compared + " classes compared");
    }

    /**
     * @return 1 if compared; 0 if v0.3.2 itself hashes this class differently each time (an array in a method
     *     annotation), or if it counts source positions that later versions leave out (see SourcePositionTest)
     */
    private static int sameAtoms(byte[] bytecode, String what) {
        String text = new String(bytecode, StandardCharsets.ISO_8859_1);
        if (text.contains("SourceDebugExtension;") || text.contains("DebugMetadata;")) return 0;
        // Later versions also hash these two attributes (see CaptureBoundariesTest)
        if (text.contains("RuntimeVisibleParameterAnnotations") || text.contains("AnnotationDefault")) return 0;
        Map<String, String> expected = new LinkedHashMap<>();
        Throwable expectedFailure = null;
        try {
            ReferenceHasherV032.hashClassBytes(bytecode, expected);
        } catch (Throwable t) {
            expectedFailure = t;
        }
        Map<String, String> again = new LinkedHashMap<>();
        try {
            ReferenceHasherV032.hashClassBytes(bytecode, again);
        } catch (Throwable ignored) {
            // compared below
        }
        if (!expected.equals(again)) return 0;
        Map<String, String> actual = new LinkedHashMap<>();
        Throwable actualFailure = null;
        try {
            AxiomCanonicalHasher.hashClassBytes(bytecode, actual);
        } catch (Throwable t) {
            actualFailure = t;
        }
        assertEquals(new ArrayList<>(expected.entrySet()), new ArrayList<>(actual.entrySet()), what);
        assertEquals(expectedFailure == null ? null : expectedFailure.getClass(), actualFailure == null ? null : actualFailure.getClass(), what);
        return 1;
    }

    @Test
    void hashOfBytesIsTheSameAsInV032() {
        Random r = new Random(5);
        for (int length : new int[] {0, 1, 55, 56, 63, 64, 65, 1000, 70_000}) {
            byte[] data = new byte[length];
            r.nextBytes(data);
            assertEquals(ReferenceHasherV032.sha256Hex16(data), AxiomCanonicalHasher.sha256Hex16(data));
        }
    }

    // ---- a repository ---------------------------------------------------------------------

    @Test
    void aRepositoryHashedInParallelGivesWhatTheSerialHashGave(@TempDir Path temp) throws Exception {
        for (long seed = 1; seed <= 3; seed++) {
            SyntheticRepo repo = SyntheticRepo.create(temp.resolve("s" + seed), seed);
            for (String target : new String[] {null, "android", "Desktop", "ios", "debug", "main"}) {
                ReferenceHasherV032.HashStats expected = ReferenceHasherV032.hashRepositoryWithStats(repo.root, target);
                assertEquals("ios".equals(target), expected.classFileCount() == 0, "class files hashed for " + target);
                for (int run = 0; run < 4; run++) {
                    sameHash(expected, AxiomCanonicalHasher.hashRepositoryWithStats(repo.root, target), "seed " + seed + " target " + target);
                }
                // called from a pool of one, of two, of many threads: the result does not depend on who helps
                for (int threads : new int[] {1, 2, 7}) {
                    ForkJoinPool pool = new ForkJoinPool(threads);
                    try {
                        sameHash(expected, pool.submit(() -> AxiomCanonicalHasher.hashRepositoryWithStats(repo.root, target)).get(),
                                "seed " + seed + " target " + target + " threads " + threads);
                    } finally {
                        pool.shutdownNow();
                    }
                }
                try (AxiomCanonicalHasher.PendingHash pending = AxiomCanonicalHasher.startHashingRepository(repo.root, target)) {
                    sameHash(expected, pending.await(), "started early, seed " + seed + " target " + target);
                }
            }
            assertEquals(entries(ReferenceHasherV032.hashRepository(repo.root)), entries(AxiomCanonicalHasher.hashRepository(repo.root)));
        }
    }

    private static void sameHash(ReferenceHasherV032.HashStats expected, AxiomCanonicalHasher.HashStats actual, String what) {
        assertEquals(entries(expected.atoms()), entries(actual.atoms()), what);
        assertEquals(expected.classFileCount(), actual.classFileCount(), what);
        assertEquals(expected.xmlResourceCount(), actual.xmlResourceCount(), what);
        assertEquals(expected.manifestAndAssetCount(), actual.manifestAndAssetCount(), what);
        assertEquals(expected.serviceFiles(), actual.serviceFiles(), what);
    }

    @Test
    void allVariantsContributeToDuplicateAtomHash(@TempDir Path temp) throws Exception {
        // The same class three times with different bodies: every variant contributes to the
        // aggregate hash so editing an earlier-sorting variant (e.g. fdroid or debug) is never
        // masked by an unchanged later-sorting variant (e.g. gplay or release).
        Path root = temp.resolve("repo");
        String name = "com/demo/Twice";
        Path debugFile = root.resolve("a/build/tmp/kotlin-classes/debug/" + name + ".class");
        SyntheticRepo.write(root.resolve("a/build/tmp/kotlin-classes/release/" + name + ".class"), SyntheticRepo.mainClass(name, 1, 1));
        SyntheticRepo.write(debugFile, SyntheticRepo.mainClass(name, 1, 0));
        SyntheticRepo.write(root.resolve("b/build/classes/java/main/" + name + ".class"), SyntheticRepo.mainClass(name, 1, 2));
        Map<String, String> before = AxiomCanonicalHasher.hashRepository(root);
        assertEquals(entries(ReferenceHasherV032.hashRepository(root)), entries(before));

        // Mutating the earliest-sorting variant MUST change the merged atom hash
        SyntheticRepo.write(debugFile, SyntheticRepo.mainClass(name, 1, 3));
        Map<String, String> after = AxiomCanonicalHasher.hashRepository(root);
        assertEquals(entries(ReferenceHasherV032.hashRepository(root)), entries(after));
        assertNotEquals(before, after, "mutating a non-winning variant must change its atom hash");
    }

    @Test
    void lookedUpFilesAreFoundWhetherTheHashWalkOrASeparateWalkListedThem(@TempDir Path temp) throws Exception {
        SyntheticRepo repo = SyntheticRepo.create(temp, 11);
        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(repo.root, null);
        AxiomCanonicalHasher.HashStats serial = ReferenceV032.hash(repo.root, null);
        assertTrue(stats.sourceFiles() != null && serial.sourceFiles() == null);
        Set<String> keys = AxiomMain.readWitnesses(repo.witnessDir, repo.root).dynamicAtoms();
        assertTrue(keys.stream().anyMatch(k -> k.startsWith("FILE:")) && keys.stream().anyMatch(k -> k.startsWith("RES:"))
                && keys.stream().anyMatch(k -> k.startsWith("SVC:")), "no lookups in " + keys);
        Map<String, String> expected = DynamicAtoms.compute(repo.root, keys, serial);
        assertEquals(entries(expected), entries(DynamicAtoms.compute(repo.root, keys, stats)));
        assertEquals(entries(expected), entries(DynamicAtoms.compute(new DynamicAtoms.RepoIndex(repo.root), keys, stats)));
        assertEquals(entries(expected), entries(DynamicAtoms.compute(new DynamicAtoms.RepoIndex(repo.root, stats), keys, stats)));
        // another root than the one that was hashed: the list of the walk does not apply
        Path module = repo.root.resolve(SyntheticRepo.MODULES[0]);
        assertEquals(entries(DynamicAtoms.compute(module, keys, serial)), entries(DynamicAtoms.compute(module, keys, stats)));
    }

    // ---- witnesses, snapshot, select -------------------------------------------------------

    @Test
    void witnessesReadInParallelAreTheWitnessesReadOneFileAtATime(@TempDir Path temp) throws Exception {
        for (long seed = 20; seed < 26; seed++) {
            SyntheticRepo repo = SyntheticRepo.create(temp.resolve("s" + seed), seed);
            for (int run = 0; run < 3; run++) {
                sameWitnessSet(ReferenceV032.readWitnesses(repo.witnessDir, repo.root),
                        AxiomMain.readWitnesses(repo.witnessDir, repo.root));
                sameWitnessSet(ReferenceV032.readWitnesses(repo.witnessDir, null),
                        AxiomMain.readWitnesses(repo.witnessDir, null));
            }
        }
    }

    private static void sameWitnessSet(AxiomMain.WitnessSet expected, AxiomMain.WitnessSet actual) {
        assertEquals(expected.records(), actual.records());
        assertEquals(expected.unsealedTests(), actual.unsealedTests());
        assertEquals(expected.dynamicAtoms(), actual.dynamicAtoms());
        assertEquals(expected.testsWithTrackedLookups(), actual.testsWithTrackedLookups());
    }

    @Test
    void snapshotAndSelectDecideAsInV032(@TempDir Path temp) throws Exception {
        for (long seed = 30; seed < 33; seed++) {
            SyntheticRepo repo = SyntheticRepo.create(temp.resolve("s" + seed), seed);
            Path out = temp.resolve("out" + seed);
            for (String target : new String[] {null, "android"}) {
                Path expectedGolden = out.resolve("expected-" + target + ".axg");
                Path golden = out.resolve("golden-" + target + ".axg");
                ReferenceV032.runSnapshot(repo.root, repo.witnessDir, expectedGolden, target);
                // Since v0.4.0 a store says it is V2 (atoms percent-encoded; none of these has a
                // comma) and witnesses get the code their methods create: compared without both
                AxiomMain.runSnapshot(repo.root, repo.witnessDir, golden, target, null, false);
                assertEquals(withoutHeader(expectedGolden), withoutHeader(golden), "snapshot, target " + target);
                assertEquals(String.valueOf(ReferenceV032.readGolden(golden)), String.valueOf(AxiomMain.readGolden(golden)));
                Path full = out.resolve("full-" + target + ".axg");
                AxiomMain.runSnapshot(repo.root, repo.witnessDir, full, target);
                var without = AxiomMain.readGolden(golden);
                var with = AxiomMain.readGolden(full);
                assertEquals(without.atoms(), with.atoms());
                assertEquals(without.tests().keySet(), with.tests().keySet());
                for (var t : without.tests().values()) {
                    assertTrue(with.tests().get(t.testId()).atoms().containsAll(t.atoms()), t.testId());
                }

                Path binary = out.resolve("golden-" + target + ".axb");
                AxiomBinaryStore.writeBinary(binary, AxiomMain.readGolden(golden));
                assertEquals(String.valueOf(ReferenceV032.readGolden(binary)), String.valueOf(AxiomMain.readGolden(binary)));
                assertEquals(ReferenceV032.readGolden(binary), AxiomBinaryStore.readBinary(binary).toGoldenStore());
            }
            Path golden = out.resolve("golden-null.axg");
            Path binary = out.resolve("golden-null.axb");
            String pkg = "com/demo/m1";
            String classes = "core/model/build/tmp/kotlin-classes/";

            int ran = sameSelection(repo.root, golden, binary, "nothing changed").toRun().size();

            // a method body, as a pull request changes it
            Path foo = repo.root.resolve(classes + "debug/" + pkg + "/FooBar.class");
            byte[] fooBefore = Files.readAllBytes(foo);
            Files.write(foo, SyntheticRepo.mainClass(pkg + "/FooBar", seed + 3, 1));
            SelectionResult changed = sameSelection(repo.root, golden, binary, "changed class");
            assertTrue(changed.changedAtoms().stream().anyMatch(a -> a.startsWith("M:" + pkg + "/FooBar#")), "the change was not seen");
            assertTrue(changed.toRun().size() >= ran);

            // a class that is gone, together with the change above
            Path deep = repo.root.resolve(classes + "debug/" + pkg + "/a/Deep.class");
            byte[] deepBefore = Files.readAllBytes(deep);
            Files.delete(deep);
            Files.deleteIfExists(repo.root.resolve(classes + "release/" + pkg + "/a/Deep.class"));
            Files.deleteIfExists(repo.root.resolve("core/model/build/classes/kotlin/desktop/main/" + pkg + "/a/Deep.class"));
            Files.deleteIfExists(repo.root.resolve("core/model/build/classes/java/main/" + pkg + "/a/Deep.class"));
            SelectionResult deleted = sameSelection(repo.root, golden, binary, "deleted class");
            assertTrue(deleted.changedAtoms().contains("H:" + pkg + "/a/Deep"), "the deletion was not seen");
            Files.write(foo, fooBefore);
            Files.write(deep, deepBefore);

            // a new test class, and a new test method in a class that has witnesses
            Path newTest = repo.root.resolve(classes + "debugUnitTest/" + pkg + "/BrandNewTest.class");
            SyntheticRepo.write(newTest, SyntheticRepo.testClassWithNewTest(pkg + "/BrandNewTest", seed, 3));
            Path some = repo.root.resolve(classes + "debugUnitTest/" + pkg + "/Some0Test.class");
            byte[] someBefore = Files.readAllBytes(some);
            Files.write(some, SyntheticRepo.testClass(pkg + "/Some0Test", seed, 6, false));
            SelectionResult added = sameSelection(repo.root, golden, binary, "new tests");
            assertEquals(List.of("NEW_TEST"), added.reasons().get("com.demo.m1.BrandNewTest#brandNew0"));
            assertTrue(added.reasons().getOrDefault("com.demo.m1.Some0Test#test4", List.of()).contains("NEW_TEST"));
            Files.delete(newTest);
            Files.write(some, someBefore);

            // a resource value, a manifest, a looked-up file and a service file
            Path strings = repo.root.resolve("app/src/main/res/values/strings.xml");
            String stringsBefore = Files.readString(strings);
            Files.writeString(strings, stringsBefore.replace("Title 0", "Another title"));
            assertTrue(sameSelection(repo.root, golden, binary, "resource").changedAtoms().contains("R:android:string:title_0"));
            Files.writeString(strings, stringsBefore);

            Files.writeString(repo.root.resolve("app/src/main/AndroidManifest.xml"), "<manifest package=\"com.demo.changed\"/>\n");
            sameSelection(repo.root, golden, binary, "manifest");
            for (String module : SyntheticRepo.MODULES) {
                int m = Arrays.asList(SyntheticRepo.MODULES).indexOf(module);
                Files.writeString(repo.root.resolve(module + "/src/test/resources/fixtures/m" + m + "/data.json"), "{\"fixture\":\"changed\"}\n");
                Files.writeString(repo.root.resolve(module + "/build/resources/test/fixtures/m" + m + "/data.json"), "{\"fixture\":\"changed\"}\n");
                Files.writeString(repo.root.resolve(module + "/build/resources/main/META-INF/services/com.demo.spi.Plugin"), "com.demo.m" + m + ".Foo\n");
                Files.writeString(repo.root.resolve(module + "/src/main/resources/META-INF/services/com.demo.spi.Plugin"), "com.demo.m" + m + ".Foo\n");
            }
            sameSelection(repo.root, golden, binary, "looked-up files");

            // against another target, and against a directory that has nothing of the baseline
            for (String target : new String[] {"android", "desktop"}) {
                assertEquals(String.valueOf(v032(ReferenceV032.computeSelection(repo.root, golden, target))),
                        String.valueOf(v032(AxiomMain.computeSelection(repo.root, golden, target))), target);
                assertEquals(String.valueOf(v032(ReferenceV032.computeSelection(repo.root, binary, target))),
                        String.valueOf(v032(AxiomMain.computeSelection(repo.root, binary, target))), target);
            }
            Path elsewhere = Files.createDirectories(temp.resolve("elsewhere" + seed));
            sameSelection(elsewhere, golden, binary, "empty repo");
        }
    }

    /** The selection of the current code, after checking that v0.3.2 selects the same from the text and from the binary store. */
    private static SelectionResult sameSelection(Path repo, Path golden, Path binary, String what) throws IOException {
        SelectionResult expected = ReferenceV032.computeSelection(repo, golden, null);
        SelectionResult actual = null;
        for (int run = 0; run < 3; run++) {
            actual = AxiomMain.computeSelection(repo, golden, null);
            assertEquals(v032(expected), v032(actual), what);
            assertEquals(String.valueOf(v032(expected)), String.valueOf(v032(actual)), what + " (order)");
            SelectionResult fromBinary = AxiomMain.computeSelection(repo, binary, null);
            assertEquals(String.valueOf(v032(ReferenceV032.computeSelection(repo, binary, null))), String.valueOf(v032(fromBinary)), what + " (.axb)");
        }
        return actual;
    }

    /** The fields v0.3.2 computed; classesGoneAtHead came later and only feeds select --manifest's checks. */
    private static SelectionResult v032(SelectionResult r) {
        Set<String> changed = new java.util.TreeSet<>(r.changedAtoms());
        changed.removeIf(SelectSpeedEquivalenceTest::isPackagedFileAtom);
        return new SelectionResult(changed, r.toRun(), r.toSkip(), r.reasons(), r.totalTests());
    }

    @Test
    void aTextGoldenThatNamesAnAtomTwiceOrATestTwiceIsRejected(@TempDir Path temp) throws Exception {
        SyntheticRepo repo = SyntheticRepo.create(temp, 41);
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo.root, repo.witnessDir, golden, null);
        List<String> lines = new ArrayList<>(Files.readAllLines(golden));
        List<String> atomLines = lines.stream().filter(l -> l.startsWith("A\t")).toList();
        List<String> testLines = lines.stream().filter(l -> l.startsWith("T\t")).toList();
        // hand-edited or concatenated stores: a stale hash first, the same test twice, an atom nobody hashes
        lines.add(1, atomLines.get(3).substring(0, atomLines.get(3).lastIndexOf('\t') + 1) + "0000000000000000");
        lines.add(atomLines.get(5).substring(0, atomLines.get(5).lastIndexOf('\t') + 1) + "ffffffffffffffff");
        lines.add(testLines.get(0).replace("\t1\t1\t", "\t1\t0\t"));
        lines.add("A\tM:gone/Away#m()V\t1234123412341234");
        lines.add("T\tgone.AwayTest#t\t1\t1\t5\tM:gone/Away#m()V,M:gone/Away#m()V,H:never/Hashed");
        lines.add("T\tshort line");
        lines.add("");
        Files.write(golden, lines);
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> AxiomMain.computeSelection(repo.root, golden, null));
    }

    // ---- the binary store -----------------------------------------------------------------

    @Test
    void aStoreIsReadAsDataInputStreamReadIt(@TempDir Path temp) throws Exception {
        Random r = new Random(77);
        Map<String, String> atoms = new TreeMap<>();
        List<String> keys = new ArrayList<>();
        String[] alphabets = {"abcXYZ019/$#()", "äöüß߿\u0080", "中文￿ࠀ", "😀𐏿", "\u0000\u0001\u007f"};
        for (int i = 0; i < 30_000; i++) {
            StringBuilder key = new StringBuilder("M:com/app/").append(i).append('/');
            String alphabet = alphabets[i % 7 < 4 ? 0 : r.nextInt(alphabets.length)];
            int length = r.nextInt(60);
            for (int c = 0; c < length; c++) key.append(alphabet.charAt(r.nextInt(alphabet.length())));
            if (i % 5_000 == 0) key.append("y".repeat(40_000)); // longer than any buffer refill is likely to leave room for
            keys.add(key.toString());
            atoms.put(key.toString(), i % 9 == 0 ? "" : Long.toHexString(r.nextLong()));
        }
        Map<String, WitnessRecord> tests = new TreeMap<>();
        for (int t = 0; t < 400; t++) {
            TreeSet<String> used = new TreeSet<>();
            int count = t % 11 == 0 ? 0 : r.nextInt(300);
            for (int a = 0; a < count; a++) used.add(keys.get(r.nextInt(keys.size())));
            if (t % 3 == 0) used.add("H:external/Only" + (t % 5));
            String id = "com.app.T" + t + (t % 4 == 0 ? "é" : "") + "#test";
            tests.put(id, new WitnessRecord(id, t % 7 != 0, t % 5 != 0, t == 3 ? Long.MAX_VALUE : r.nextInt(1 << 30) * (long) r.nextInt(1000), new ArrayList<>(used)));
        }
        Path axb = temp.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(axb, new GoldenStore(atoms, tests));
        GoldenStore expected = ReferenceV032.readBinary(axb);
        assertEquals(String.valueOf(expected), String.valueOf(AxiomBinaryStore.readGoldenStore(axb)));
        assertEquals(String.valueOf(expected), String.valueOf(AxiomBinaryStore.readBinary(axb).toGoldenStore()));
        assertEquals(String.valueOf(expected), String.valueOf(AxiomMain.readGolden(axb)));
        AxiomBinaryStore.IndexedStore indexed = AxiomBinaryStore.readBinary(axb);
        assertEquals(indexed.atomKeys.length, indexed.atomKeyToId.size());
        for (int i = 0; i < indexed.atomKeys.length; i += 97) assertEquals(i, indexed.atomKeyToId.get(indexed.atomKeys[i]));
        assertEquals(null, indexed.atomKeyToId.get("no such atom"));
    }

    @Test
    void aStoreThatAnotherWriterWroteIsReadAsBefore(@TempDir Path temp) throws Exception {
        // not what writeBinary writes: keys out of order, a key twice, postings to tests in any order
        String[][] atoms = {{"M:z/Last#m()V", "aa"}, {"H:a/First", "bb"}, {"M:z/Last#m()V", "cc"}, {"H:m/Middle", ""}, {"H:a/First", ""}, {"F:b#x", "dd"}};
        int[][] postings = {{0, 2}, {1}, {}, {0, 1, 2}, {2}, {0}};
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(0x41584233);
            out.writeInt(atoms.length);
            for (String[] atom : atoms) {
                out.writeUTF(atom[0]);
                out.writeUTF(atom[1]);
            }
            out.writeInt(3);
            for (String id : new String[] {"z.T#b", "a.T#a", "z.T#b"}) {
                out.writeUTF(id);
                out.writeByte(id.startsWith("a") ? 3 : 1);
                out.writeByte(0x85);
                out.writeByte(0x01);
            }
            for (int[] list : postings) {
                out.writeByte(list.length);
                int previous = 0;
                for (int t : list) {
                    out.writeByte(t - previous);
                    previous = t;
                }
            }
        }
        Path axb = temp.resolve("other.axb");
        Files.write(axb, bytes.toByteArray());
        assertEquals(String.valueOf(ReferenceV032.readBinary(axb)), String.valueOf(AxiomBinaryStore.readGoldenStore(axb)));
        assertEquals(String.valueOf(ReferenceV032.readBinary(axb)), String.valueOf(AxiomBinaryStore.readBinary(axb).toGoldenStore()));

        // cut off anywhere, or damaged: the same kind of failure, or the same store
        byte[] whole = gunzip(bytes.toByteArray());
        Random r = new Random(3);
        for (int i = 0; i < 400; i++) {
            byte[] damaged = i < whole.length ? Arrays.copyOf(whole, i) : whole.clone();
            if (i >= whole.length) damaged[4 + r.nextInt(whole.length - 4)] = (byte) r.nextInt(256);
            ByteArrayOutputStream packed = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(packed)) {
                gz.write(damaged);
            }
            Path file = temp.resolve("damaged.axb");
            Files.write(file, packed.toByteArray());
            // AXB3 also validates the trailer and posting bounds. Any damage we accept must still
            // have exactly the same interpretation as the reference reader.
            String actual = outcome(() -> AxiomBinaryStore.readGoldenStore(file));
            if (!actual.startsWith("java.io.IOException: Invalid AXB posting")
                    && !actual.startsWith("java.io.IOException: Trailing AXB data")) {
                assertEquals(outcome(() -> ReferenceV032.readBinary(file)), actual, "damage " + i);
            }
        }
    }

    private static byte[] gunzip(byte[] packed) throws IOException {
        try (InputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(packed))) {
            return in.readAllBytes();
        }
    }

    private interface Reading {
        Object read() throws Exception;
    }

    /** What was read, or which kind of failure. A damaged length can ask for more memory than there is, in both readers. */
    private static String outcome(Reading reading) {
        try {
            return String.valueOf(reading.read());
        } catch (Exception | OutOfMemoryError e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    // ---- comparing two sets of atoms -------------------------------------------------------

    @Test
    void atomsComparedSideBySideAreTheAtomsFoundByLookup() {
        Random r = new Random(9);
        for (int size : new int[] {0, 1, 50, 5_000, 90_000}) {
            for (int round = 0; round < 3; round++) {
                Map<String, String> golden = new TreeMap<>();
                Map<String, String> current = new TreeMap<>();
                for (int i = 0; i < size; i++) {
                    String key = (i % 3 == 0 ? "H:" : "M:") + "com/app/C" + r.nextInt(size * 4) + (i % 10 == 0 ? "$Inner" : "") + "#m";
                    String hash = Integer.toHexString(r.nextInt());
                    int kind = round == 0 ? 0 : r.nextInt(round == 1 ? 1000 : 4);
                    if (kind != 1) golden.put(key, hash);
                    if (kind != 2) current.put(key, kind == 3 ? hash + "x" : hash);
                }
                if (round == 2 && size > 0) current.clear(); // nothing of the baseline is there
                for (Map<String, String> goldenAs : List.of(golden, new HashMap<>(golden))) {
                    for (Map<String, String> currentAs : List.of(current, new HashMap<>(current), new TreeMap<>(current).descendingMap())) {
                        int missing = 0;
                        Set<String> expected = new TreeSet<>();
                        for (Map.Entry<String, String> e : goldenAs.entrySet()) {
                            String cur = currentAs.get(e.getKey());
                            if (cur == null) {
                                missing++;
                                expected.add(e.getKey());
                            } else if (!cur.equals(e.getValue())) {
                                expected.add(e.getKey());
                            }
                        }
                        for (String key : currentAs.keySet()) {
                            if (!goldenAs.containsKey(key)) expected.add(key);
                        }
                        AtomDiff.Changed actual = AtomDiff.between(goldenAs, currentAs);
                        assertEquals(new ArrayList<>(expected), new ArrayList<>(actual.atoms()), "size " + size + " round " + round);
                        assertEquals(missing, actual.missingFromCurrent());
                    }
                }
            }
        }
    }

    @Test
    void aMapBuiltFromAscendingKeysIsTheMapBuiltByPuts() {
        Random r = new Random(4);
        for (int size : new int[] {0, 1, 2, 3, 1000, 65_537}) {
            TreeMap<String, String> expected = new TreeMap<>();
            while (expected.size() < size) expected.put("K:" + Long.toString(r.nextLong(), 36), "v" + expected.size());
            String[] keys = expected.keySet().toArray(new String[0]);
            String[] values = expected.values().toArray(new String[0]);
            assertTrue(AscendingMaps.isStrictlyAscending(keys, keys.length));
            TreeMap<String, String> actual = AscendingMaps.treeMap(size, i -> keys[i], i -> values[i]);
            assertEquals(entries(expected), entries(actual));
            assertEquals(expected, actual);
            for (int i = 0; i < size; i += Math.max(1, size / 50)) {
                assertEquals(values[i], actual.get(keys[i]));
                assertEquals(expected.headMap(keys[i]).size(), actual.headMap(keys[i]).size());
            }
            // and it is an ordinary map afterwards
            actual.put("A", "first");
            actual.put("zzz", "last");
            if (size > 0) actual.remove(keys[size / 2]);
            expected.put("A", "first");
            expected.put("zzz", "last");
            if (size > 0) expected.remove(keys[size / 2]);
            assertEquals(entries(expected), entries(actual));
        }
        assertTrue(!AscendingMaps.isStrictlyAscending(new String[] {"a", "a"}, 2));
        assertTrue(!AscendingMaps.isStrictlyAscending(new String[] {"b", "a"}, 2));
        assertTrue(AscendingMaps.isStrictlyAscending(new String[] {"b", "a"}, 1));
    }

    @Test
    void keysWithAPrefixAreTheKeysThatStartWithIt() {
        Map<String, String> sorted = new TreeMap<>();
        for (String key : List.of("TDECK:x", "TDECL", "TDECL:", "TDECL:a.B#c", "TDECL:￿", "TDECL;", "TDECM:x", "H:a", "￿z", "")) {
            sorted.put(key, "v");
        }
        for (Map<String, String> map : List.of(sorted, new HashMap<>(sorted), new TreeMap<>(sorted).descendingMap(), new TreeMap<String, String>())) {
            for (String prefix : List.of("TDECL:", "TDECL", "H:", "", "none", "￿")) {
                Collection<String> expected = map.keySet().stream().filter(k -> k.startsWith(prefix)).toList();
                assertEquals(expected, new ArrayList<>(AscendingMaps.keysWithPrefix(map, prefix)), prefix);
            }
        }
    }

    private static List<Map.Entry<String, String>> entries(Map<String, String> map) {
        return map.entrySet().stream().filter(e -> !isPackagedFileAtom(e.getKey()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    private static String withoutHeader(Path golden) throws java.io.IOException {
        String text = Files.readString(golden);
        text = text.startsWith("#") ? text.substring(text.indexOf('\n') + 1) : text;
        return text.lines().filter(l -> !l.startsWith("A\t") || !isPackagedFileAtom(l.substring(2)))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    /** Later than v0.3.2: what an installed app carries beside its code, read only by tests that run one. */
    private static boolean isPackagedFileAtom(String key) {
        return key.startsWith("ENV:android") || key.startsWith("R:compose-file:");
    }
}
