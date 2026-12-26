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
        String line = "{\"capture_v\":5,\"test\":\"Rate#t\",\"passed\":true,\"sealed\":true,\"atoms\":[\"H:Rate\"]}";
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
        var one = new MergeQueueVerifier.PrAttestation("1", main, Set.of("H:A"), Set.of("A#t"), Set.of(), head, "owner/project", "test", currentStore,
                Map.of("A#t", evidence(store, "A#t")), Map.of());
        var two = new MergeQueueVerifier.PrAttestation("2", old, Set.of("H:B"), Set.of("B#t"), Set.of(), other, "owner/project", "test", previousStore,
                Map.of("B#t", evidence(store, "B#t")), Map.of());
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

    private static MergeQueueVerifier.Evidence evidence(AxiomMain.GoldenStore store, String id) {
        return new MergeQueueVerifier.Evidence(MergeQueueVerifier.witnessDigest(store.tests().get(id)), Set.of());
    }

    // An id can be a display name with a tab. It must survive the line-based files.
    private static final String RATE = "RateTest#price[a\tb%]", PLAIN = "PlainTest#t";
    private static final String REPO = "owner/project", MAIN = "a".repeat(40);

    private static void compile(Path repo, String rate, String discount) throws Exception {
        Path src = Files.createDirectories(repo.resolve("src")), out = Files.createDirectories(repo.resolve("app/build/classes/java/main"));
        Files.writeString(src.resolve("RateTable.java"), "class RateTable { static int price() { return " + rate + "; } }");
        Files.writeString(src.resolve("Discounts.java"), "class Discounts { static final int CAP = 5; static int apply() { return " + discount + "; } }");
        Files.writeString(src.resolve("Plain.java"), "class Plain { static int one() { return 1; } }");
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", out.toString(),
                src.resolve("RateTable.java").toString(), src.resolve("Discounts.java").toString(), src.resolve("Plain.java").toString()));
    }

    private static Path witnesses(Path dir, String... rateAtoms) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("w.jsonl"), line(RATE.replace("\t", "\\t"), rateAtoms) + line(PLAIN, "M:Plain#one()I"));
        return dir;
    }

    private static String line(String id, String... atoms) {
        return "{\"capture_v\":5,\"test\":\"" + id + "\",\"passed\":true,\"sealed\":true,\"atoms\":[\"" + String.join("\",\"", atoms) + "\"]}\n";
    }

    /** A binary store: the text one is somebody else's format. */
    private static Path store(Path repo, Path witness, Path out) throws Exception {
        var raw = AxiomMain.readWitnesses(witness, repo).records();
        AxiomBinaryStore.writeBinary(out, new AxiomMain.GoldenStore(
                new TreeMap<>(dev.axiom.hash.AxiomCanonicalHasher.hashRepositoryWithStats(repo, null).atoms()), raw));
        return out;
    }

    private static Path attest(Path repo, Path golden, Path witness, String pr, String base, String head) throws Exception {
        Path out = witness.resolveSibling(pr + ".axp");
        assertEquals(0, AxiomMain.runCli("attest", "--repo", repo.toString(), "--golden", golden.toString(), "--pr", pr,
                "--base-commit", base, "--head-commit", head, "--repo-id", REPO, "--suite", "rates",
                "--witness-dir", witness.toString(), "--out", out.toString()));
        return out;
    }

    /** The batch written and read back as a workflow does, then the ids whose PR result still counts. */
    private static Set<String> reused(Path golden, Path merged, String files, String heads, String bases) throws Exception {
        Path batch = Files.createTempFile(Path.of(System.getenv().getOrDefault("RUNNER_TEMP", golden.getParent().toString())), "queue", ".tsv");
        Path out = golden.resolveSibling("reused");
        try {
            String[] identity = {"--golden", golden.toString(), "--main-commit", MAIN, "--attestations", files, "--repo-id", REPO, "--suite", "rates"};
            var write = new ArrayList<>(List.of("merge-batch", "--heads", heads, "--base-stores", bases, "--out", batch.toString()));
            write.addAll(List.of(identity));
            assertEquals(0, AxiomMain.runCli(write.toArray(String[]::new)));
            var check = new ArrayList<>(List.of("merge-check", "--trusted-batch", batch.toString()));
            check.addAll(List.of(identity));
            var trusted = TrustedBatch.load(batch, REPO, "rates", MAIN, golden, files);
            var res = MergeQueueVerifier.verifyBatch(AxiomMain.readGolden(golden), trusted.drift(), trusted.prs());
            assertFalse(res.testsToRunInMergeGroup().contains(PLAIN));
            check.addAll(List.of("--repo", merged.toString(), "--reused-out", out.toString()));
            assertEquals(0, AxiomMain.runCli(check.toArray(String[]::new)));
            Set<String> kept = new TreeSet<>(Files.readAllLines(out));
            assertTrue(res.testsReusedFromPrProofs().containsAll(kept));
            return kept;
        } finally {
            Files.deleteIfExists(batch);
        }
    }

    @Test void aTestThatReachesNewCodeOnItsPrRunsAgainWhenThatCodeChanges(@TempDir Path dir) throws Exception {
        String price = "M:RateTable#price()I", apply = "M:Discounts#apply()I";
        String h1 = "1".repeat(40), h2 = "2".repeat(40), old = "b".repeat(40);
        Path repo = dir.resolve("repo");
        compile(repo, "10", "5");
        Path base = store(repo, witnesses(dir.resolve("w0"), price), dir.resolve("base.axb"));
        // PR 1 makes price() call Discounts.apply(). PR 2 breaks apply(). Each passes alone.
        compile(repo, "Discounts.apply()", "5");
        Path pr1 = attest(repo, base, witnesses(dir.resolve("w1"), price, apply), "1", MAIN, h1);
        assertEquals(Set.of(RATE), reused(base, repo, pr1.toString(), h1, ""), "alone on the same main, its result counts");
        compile(repo, "10", "-1");
        Path pr2 = attest(repo, base, witnesses(dir.resolve("w2"), price), "2", MAIN, h2);
        compile(repo, "Discounts.apply()", "-1");
        assertEquals(Set.of(), reused(base, repo, pr1 + "," + pr2, h1 + "," + h2, ""));

        // The same conflict with a change that is already on main
        compile(repo, "10", "-1");
        Path moved = store(repo, witnesses(dir.resolve("w3"), price), dir.resolve("moved.axb"));
        Path late = attestOnOldBase(dir, repo, base, old, h1);
        compile(repo, "Discounts.apply()", "-1");
        assertEquals(Set.of(), reused(moved, repo, late.toString(), h1, base.toString()));
        // Main moved but its code did not: the same atoms in another file
        compile(repo, "10", "5");
        Path same = dir.resolve("same.axb");
        var golden = AxiomMain.readGolden(base);
        var tests = new TreeMap<>(golden.tests());
        tests.computeIfPresent(PLAIN, (id, t) -> new AxiomMain.WitnessRecord(id, true, true, t.durationUs() + 1, t.atoms()));
        AxiomBinaryStore.writeBinary(same, new AxiomMain.GoldenStore(golden.atoms(), tests));
        compile(repo, "Discounts.apply()", "5");
        assertEquals(Set.of(RATE), reused(same, repo, late.toString(), h1, base.toString()));

        var stale = assertThrows(IOException.class, () -> reused(base, repo, pr1.toString(), h2, ""));
        assertTrue(stale.getMessage().contains("the merge group has " + h2), stale.getMessage());
        assertThrows(IOException.class, () -> reused(moved, repo, late.toString(), h1, ""));
    }

    private static Path attestOnOldBase(Path dir, Path repo, Path base, String old, String head) throws Exception {
        compile(repo, "Discounts.apply()", "5");
        return attest(repo, base, witnesses(dir.resolve("w4"), "M:RateTable#price()I", "M:Discounts#apply()I"), "3", old, head);
    }

    @Test void aConstantCopiedIntoTheOtherPrsCallerIsSeenInTheCompiledMerge(@TempDir Path dir) throws Exception {
        String price = "M:RateTable#price()I", h1 = "1".repeat(40);
        Path repo = dir.resolve("repo");
        compile(repo, "10", "5");
        Path base = store(repo, witnesses(dir.resolve("w0"), price), dir.resolve("base.axb"));
        compile(repo, "Discounts.CAP", "5");
        Path pr1 = attest(repo, base, witnesses(dir.resolve("w1"), price), "1", MAIN, h1);
        assertEquals(Set.of(RATE), reused(base, repo, pr1.toString(), h1, ""));
        // What another PR's CAP = 7 makes of price() once both are compiled together
        compile(repo, "7", "5");
        assertEquals(Set.of(), reused(base, repo, pr1.toString(), h1, ""));
    }
}
