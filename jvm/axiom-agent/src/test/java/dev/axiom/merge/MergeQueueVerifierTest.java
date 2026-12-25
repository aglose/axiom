package dev.axiom.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeQueueVerifierTest {

    private static AxiomMain.GoldenStore sampleGolden() {
        Map<String, String> atoms = Map.of(
                "M:com/app/Auth#login()V", "h1",
                "M:com/app/Billing#charge()V", "h2",
                "M:com/app/Shared#format()V", "h3");
        Map<String, AxiomMain.WitnessRecord> tests = Map.of(
                "AuthTest#t1", new AxiomMain.WitnessRecord("AuthTest#t1", true, true, 100, List.of("M:com/app/Auth#login()V", "M:com/app/Shared#format()V")),
                "BillingTest#t2", new AxiomMain.WitnessRecord("BillingTest#t2", true, true, 100, List.of("M:com/app/Billing#charge()V", "M:com/app/Shared#format()V")));
        return new AxiomMain.GoldenStore(atoms, tests);
    }

    @Test
    void disjointPrsInMergeGroupRequireZeroReruns() {
        var pr1 = new MergeQueueVerifier.PrAttestation("PR-101", "M0", Set.of("M:com/app/Auth#login()V"), Set.of("AuthTest#t1"), Set.of());
        var pr2 = new MergeQueueVerifier.PrAttestation("PR-102", "M0", Set.of("M:com/app/Billing#charge()V"), Set.of("BillingTest#t2"), Set.of());

        var res = MergeQueueVerifier.verifyBatch(sampleGolden(), Map.of("M0", Set.of()), List.of(pr1, pr2));
        assertTrue(res.disjoint(), "Disjoint PRs must require 0 re-runs in merge group");
        assertEquals(Set.of(), res.testsToRunInMergeGroup());
        assertEquals(Set.of("AuthTest#t1", "BillingTest#t2"), res.testsReusedFromPrProofs());
    }

    @Test
    void aChangedClassThatIsNeverRecordedRerunsEveryTest() {
        var pr1 = new MergeQueueVerifier.PrAttestation("PR-101", "M0", Set.of("H:org/slf4j/RateLog"), Set.of("AuthTest#t1"), Set.of());
        var pr2 = new MergeQueueVerifier.PrAttestation("PR-102", "M0", Set.of("M:com/app/Billing#charge()V"), Set.of("BillingTest#t2"), Set.of());
        var res = MergeQueueVerifier.verifyBatch(sampleGolden(), Map.of("M0", Set.of()), List.of(pr1, pr2));
        assertEquals(Set.of("AuthTest#t1", "BillingTest#t2"), res.testsToRunInMergeGroup());
        res = MergeQueueVerifier.verifyBatch(sampleGolden(), Map.of("M0", Set.of("M:org/slf4j/RateLog#level()V")), List.of(pr2));
        assertEquals(Set.of("AuthTest#t1", "BillingTest#t2"), res.testsToRunInMergeGroup());
    }

    @Test
    void semanticConflictAcrossTwoPrsTriggersExactOverlappingTest() {
        // PR-101 edits Auth#login; PR-102 edits Shared#format (which AuthTest#t1 ALSO calls!)
        var pr1 = new MergeQueueVerifier.PrAttestation("PR-101", "M0", Set.of("M:com/app/Auth#login()V"), Set.of("AuthTest#t1"), Set.of());
        var pr2 = new MergeQueueVerifier.PrAttestation("PR-102", "M0", Set.of("M:com/app/Shared#format()V"), Set.of("AuthTest#t1", "BillingTest#t2"), Set.of());

        var res = MergeQueueVerifier.verifyBatch(sampleGolden(), Map.of("M0", Set.of()), List.of(pr1, pr2));
        assertFalse(res.disjoint());
        assertEquals(Set.of("AuthTest#t1"), res.testsToRunInMergeGroup());
        assertEquals(Set.of("BillingTest#t2"), res.testsReusedFromPrProofs());
    }

    @Test
    void mainDriftOnIntersectingAtomTriggersRerunWhileDisjointDriftSkips() {
        // PR-101 was tested on M0; main moved M0 -> M1 changing Shared#format!
        var pr1 = new MergeQueueVerifier.PrAttestation("PR-101", "M0", Set.of("M:com/app/Auth#login()V"), Set.of("AuthTest#t1"), Set.of());

        var overlap = MergeQueueVerifier.verifyBatch(
                sampleGolden(),
                Map.of("M0", Set.of("M:com/app/Shared#format()V")),
                List.of(pr1));
        assertEquals(Set.of("AuthTest#t1"), overlap.testsToRunInMergeGroup());

        // Main drift on unrelated Billing#charge -> AuthTest#t1 is still provably green!
        var noOverlap = MergeQueueVerifier.verifyBatch(
                sampleGolden(),
                Map.of("M0", Set.of("M:com/app/Billing#charge()V")),
                List.of(pr1));
        assertTrue(noOverlap.disjoint());
        assertEquals(Set.of("AuthTest#t1"), noOverlap.testsReusedFromPrProofs());
    }

    @Test
    void attestationRoundTripsCleanly(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("pr101.axp");
        var orig = new MergeQueueVerifier.PrAttestation("PR-101", "abc123", Set.of("M:a#b()V"), Set.of("T#1", "T#p[a\tb\n50%]"), Set.of("T#new"));
        MergeQueueVerifier.writeAttestation(file, orig);
        var loaded = MergeQueueVerifier.readAttestation(file);
        // A record that does not say what its test ran must not pass for one that found nothing new
        var evidence = Map.of("T#1", new MergeQueueVerifier.Evidence("?", Set.of()),
                "T#p[a\tb\n50%]", new MergeQueueVerifier.Evidence("?", Set.of()));
        assertEquals(new MergeQueueVerifier.PrAttestation(orig.prId(), orig.baseCommit(), orig.deltaAtoms(), orig.passedTests(),
                orig.addedOrModifiedTests(), "unbound", "unbound", "unbound", "unbound", evidence, Map.of()), loaded);
    }
}
