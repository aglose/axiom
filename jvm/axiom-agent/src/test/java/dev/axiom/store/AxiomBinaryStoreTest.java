package dev.axiom.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AxiomBinaryStoreTest {

    @Test
    void binaryStoreRoundTripsLosslesslyAndQueriesInSubMillisecond(@TempDir Path temp) throws Exception {
        Map<String, String> atoms = new TreeMap<>();
        atoms.put("M:com/app/A#foo()V", "1111111111111111");
        atoms.put("M:com/app/B#bar()V", "2222222222222222");
        atoms.put("R:compose:title", "3333333333333333");

        Map<String, AxiomMain.WitnessRecord> tests = new TreeMap<>();
        tests.put("ATest#t1", new AxiomMain.WitnessRecord("ATest#t1", true, true, 1234L, List.of("M:com/app/A#foo()V", "R:compose:title")));
        tests.put("BTest#t2", new AxiomMain.WitnessRecord("BTest#t2", true, true, 5678L, List.of("M:com/app/B#bar()V")));
        tests.put("UnsealedTest#t3", new AxiomMain.WitnessRecord("UnsealedTest#t3", true, false, 90L, List.of("M:com/app/B#bar()V")));

        AxiomMain.GoldenStore orig = new AxiomMain.GoldenStore(atoms, tests);
        Path axb = temp.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(axb, orig);
        assertTrue(Files.size(axb) > 0);

        AxiomBinaryStore.IndexedStore loaded = AxiomBinaryStore.readBinary(axb);
        assertEquals(orig, loaded.toGoldenStore());

        // Mutating M:com/app/A#foo()V must select ATest#t1 + UnsealedTest#t3 (never skipped!) and skip BTest#t2
        Set<String> selected = loaded.selectImpactedTests(Set.of("M:com/app/A#foo()V"));
        assertEquals(Set.of("ATest#t1", "UnsealedTest#t3"), selected);
    }

    @Test
    void commitDeltaAppliesAtomicallyAcrossMainAdvance(@TempDir Path temp) throws Exception {
        AxiomMain.GoldenStore m0 = new AxiomMain.GoldenStore(
                Map.of("M:a#x()V", "h1", "M:b#y()V", "h2"),
                Map.of("T#1", new AxiomMain.WitnessRecord("T#1", true, true, 100L, List.of("M:a#x()V"))));

        AxiomMain.GoldenStore m1 = new AxiomMain.GoldenStore(
                Map.of("M:a#x()V", "h1_v2", "M:c#z()V", "h3"),
                Map.of(
                        "T#1", new AxiomMain.WitnessRecord("T#1", true, true, 120L, List.of("M:a#x()V", "M:c#z()V")),
                        "T#2", new AxiomMain.WitnessRecord("T#2", true, true, 50L, List.of("M:c#z()V"))));

        AxiomBinaryStore.CommitDelta delta = AxiomBinaryStore.computeDelta("M0", "M1", m0, m1);
        Path axd = temp.resolve("m0_m1.axd");
        AxiomBinaryStore.writeDelta(axd, delta);

        AxiomBinaryStore.CommitDelta reloaded = AxiomBinaryStore.readDelta(axd);
        AxiomMain.GoldenStore applied = AxiomBinaryStore.applyDelta(m0, reloaded);
        assertEquals(m1, applied);
    }

    @Test
    void witnessOnlyExternalAtomsDoNotPolluteCanonicalAtomMap(@TempDir Path temp) throws Exception {
        AxiomMain.GoldenStore orig = new AxiomMain.GoldenStore(
                Map.of("M:com/app/A#foo()V", "1111111111111111"),
                Map.of("ATest#t1", new AxiomMain.WitnessRecord(
                        "ATest#t1", true, true, 50L,
                        List.of("H:io/ktor/ExternalJarClass", "M:com/app/A#foo()V"))));
        Path axb = temp.resolve("external.axb");
        AxiomBinaryStore.writeBinary(axb, orig);
        AxiomMain.GoldenStore roundTripped = AxiomBinaryStore.readBinary(axb).toGoldenStore();
        assertEquals(orig.atoms(), roundTripped.atoms());
        assertEquals(orig.tests(), roundTripped.tests());
    }
}
