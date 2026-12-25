package dev.axiom.merge;

import static org.junit.jupiter.api.Assertions.*;
import dev.axiom.cli.AxiomMain;
import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrustedBatchTest {
    @Test void cliChecksHeadAndBaselineAndRejectsFailedCapture(@TempDir Path dir) throws Exception {
        String main = "1".repeat(40), head = "2".repeat(40);
        Path witness = Files.createDirectory(dir.resolve("capture")).resolve("rate.jsonl");
        Path golden = dir.resolve("base.axg"), proof = dir.resolve("pr.axp");
        String line = "{\"capture_v\":3,\"test\":\"Rate#t\",\"passed\":true,\"sealed\":true,\"atoms\":[\"H:Rate\"]}";
        Files.writeString(witness, line);
        AxiomMain.runSnapshot(dir, witness, golden, null);
        String[] args = {"attest", "--repo", dir.toString(), "--golden", golden.toString(), "--pr", "42",
                "--base-commit", main, "--head-commit", head, "--repo-id", "example/project", "--suite", "rates",
                "--witness-dir", witness.toString(), "--out", proof.toString()};
        assertEquals(0, AxiomMain.runCli(args));
        var record = MergeQueueVerifier.readAttestation(proof);
        assertEquals(head, record.headCommit());
        assertEquals(TrustedBatch.digest(golden), record.baseDigest());
        assertEquals("example/project", record.repoId());
        assertEquals("rates", record.suite());
        Files.writeString(witness, line.replace("true", "false"));
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
    }

    @Test void independentBasesAndCompleteProvenance(@TempDir Path dir) throws Exception {
        String main = "a".repeat(40), old = "b".repeat(40), head = "c".repeat(40), other = "d".repeat(40);
        Path a = dir.resolve("1.axp"), b = dir.resolve("2.axp"), golden = dir.resolve("base.axb");
        var store = new AxiomMain.GoldenStore(Map.of("H:A", "1", "H:B", "2"), Map.of(
                "A#t", new AxiomMain.WitnessRecord("A#t", true, true, 1, List.of("H:A")),
                "B#t", new AxiomMain.WitnessRecord("B#t", true, true, 1, List.of("H:B"))));
        AxiomBinaryStore.writeBinary(golden, store);
        String currentStore = TrustedBatch.digest(golden), previousStore = "e".repeat(64);
        var one = new MergeQueueVerifier.PrAttestation("1", main, Set.of("H:A"), Set.of("A#t"), Set.of(), head, "owner/project", "test", currentStore);
        var two = new MergeQueueVerifier.PrAttestation("2", old, Set.of("H:B"), Set.of("B#t"), Set.of(), other, "owner/project", "test", previousStore);
        MergeQueueVerifier.writeAttestation(a, one);
        MergeQueueVerifier.writeAttestation(b, two);
        var partial = MergeQueueVerifier.verifyBatch(store, Map.of(main, Set.of()), List.of(one, two));
        assertFalse(partial.disjoint());
        assertTrue(partial.testsReusedFromPrProofs().isEmpty());
        Path manifest = Files.createTempFile(Path.of(System.getenv().getOrDefault("RUNNER_TEMP", dir.toString())),
                "queue", ".tsv");
        try {
            String text = "AXIOM1\towner/project\ttest\t" + main + "\t" + TrustedBatch.digest(golden) + "\t2\n"
                    + "PR\t1\t" + main + "\t" + head + "\t" + TrustedBatch.digest(a) + "\t" + currentStore + "\n"
                    + "PR\t2\t" + old + "\t" + other + "\t" + TrustedBatch.digest(b) + "\t" + previousStore + "\n"
                    + "DRIFT\t" + main + "\t0\nDRIFT\t" + old + "\t1\tH:B\n";
            Files.writeString(manifest, text);
            String inputs = a + "," + b;
            var trusted = TrustedBatch.load(manifest, "owner/project", "test", main, golden, inputs);
            var result = MergeQueueVerifier.verifyBatch(store, trusted.drift(), trusted.prs());
            assertEquals(Set.of("A#t"), result.testsReusedFromPrProofs());
            assertEquals(Set.of("B#t"), result.testsToRunInMergeGroup());
            assertThrows(IOException.class, () -> TrustedBatch.load(manifest, "owner/project", "test", main, golden, b + "," + a));
            for (String bad : List.of(text.replace(head, other), text.replace(previousStore, currentStore), text.replace("project", "fork"),
                    text.replace("test", "integration"), text.replace("1\tH:B", "0"),
                    text.replace("1\tH:B", "2\tH:B"), text.substring(0, text.lastIndexOf("DRIFT")),
                    text.replace(TrustedBatch.digest(golden), "stale"))) {
                Files.writeString(manifest, bad);
                assertThrows(IOException.class, () -> TrustedBatch.load(manifest, "owner/project", "test", main, golden, inputs));
            }
        } finally {
            Files.deleteIfExists(manifest);
        }
    }
}
