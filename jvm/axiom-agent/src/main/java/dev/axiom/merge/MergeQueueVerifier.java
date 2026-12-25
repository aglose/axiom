package dev.axiom.merge;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.DynamicAtoms;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Phase 4B Merge-Queue Speculative Disjointness Verifier.
 *
 * <p>Implements the mathematical cross-PR interference theorem for GitHub Merge Queue
 * ({@code merge_group}) and Uber-SubmitQueue-style speculative batching:
 * <ol>
 *   <li>Each PR uploads a compact unsigned {@link PrAttestation} recording its base commit, changed
 *       canonical atoms {@code Δ_i}, and the exact set of tests it verified passing.</li>
 *   <li>When {@code main} advances from {@code B_i -> M} or multiple PRs {@code [PR_1, ..., PR_k]}
 *       enter a speculative merge group, {@link #verifyBatch} computes the exact Cross-Interference
 *       Set:
 *       <ul>
 *         <li>Tests touched solely by {@code PR_i} whose witness is disjoint from
 *             {@code Δ(B_i -> M) ∪ ⋃_{j ≠ i} Δ_j} are <b>provably already verified -> SKIP</b>.</li>
 *         <li>Tests whose witness intersects <b>two or more deltas</b> (semantic conflict risk) or
 *             were never verified against an intersecting delta <b>MUST RUN in the merge group</b>.</li>
 *       </ul>
 *   </li>
 * </ol>
 */
public final class MergeQueueVerifier {

    private MergeQueueVerifier() {}

    /**
     * What a test ran on the PR, relative to its witness in the PR's base store.
     *
     * @param baseWitness {@link #witnessDigest} of the test in the base store, {@code "-"} if it has none there
     * @param extraAtoms atoms the test reached on the PR that the base witness lacks
     */
    public record Evidence(String baseWitness, Set<String> extraAtoms) {}

    /** Digest of a deleted atom, and of one that is not in the compiled classes. */
    public static final String NO_HASH = "-";

    /**
     * @param evidence for each passed test what it ran; null in tests that build a record by hand
     * @param deltaHashes the PR's digest of each changed atom of the compiled classes
     */
    public record PrAttestation(
            String prId,
            String baseCommit,
            Set<String> deltaAtoms,
            Set<String> passedTests,
            Set<String> addedOrModifiedTests,
            String headCommit, String repoId, String suite, String baseDigest,
            Map<String, Evidence> evidence, Map<String, String> deltaHashes) {
        public PrAttestation(String prId, String baseCommit, Set<String> deltaAtoms,
                Set<String> passedTests, Set<String> addedOrModifiedTests) {
            this(prId, baseCommit, deltaAtoms, passedTests, addedOrModifiedTests, "unbound", "unbound", "unbound", "unbound", null, Map.of());
        }
    }

    public record MergeCheckResult(
            boolean disjoint,
            Set<String> testsToRunInMergeGroup,
            Set<String> testsReusedFromPrProofs,
            Map<String, List<String>> conflictReasons) {}

    /** Writes a compact GZIP-compressed PR proof attestation ({@code .axp}) for CAS upload. */
    public static void writeAttestation(Path outFile, PrAttestation att) throws IOException {
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(outFile)), StandardCharsets.UTF_8))) {
            w.write("#AXIOM-ATTESTATION-V2\n");
            w.write("PR\t" + att.prId() + "\t" + att.baseCommit() + "\t" + att.headCommit()
                    + "\t" + att.repoId() + "\t" + att.suite() + "\t" + att.baseDigest() + "\n");
            for (String a : new TreeSet<>(att.deltaAtoms())) {
                w.write("D\t" + escape(a) + "\t" + att.deltaHashes().getOrDefault(a, NO_HASH) + "\n");
            }
            for (String t : new TreeSet<>(att.passedTests())) {
                Evidence e = att.evidence() == null ? null : att.evidence().get(t);
                // Without evidence nobody can tell what the test ran: "?" matches no witness
                w.write("P\t" + escape(t) + "\t" + (e == null ? "?" : e.baseWitness()) + "\n");
                if (e == null) continue;
                for (String a : new TreeSet<>(e.extraAtoms())) w.write("X\t" + escape(t) + "\t" + escape(a) + "\n");
            }
            for (String t : new TreeSet<>(att.addedOrModifiedTests())) {
                w.write("N\t" + escape(t) + "\n");
            }
        }
    }

    /** Ids and atoms can hold a display name, so also a tab or a line break. */
    static String escape(String s) {
        return s.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A").replace("\r", "%0D");
    }

    static String unescape(String s) {
        return s.indexOf('%') < 0 ? s
                : s.replace("%09", "\t").replace("%0A", "\n").replace("%0D", "\r").replace("%25", "%");
    }

    /** Identifies the atoms of a test in a golden store, {@code "-"} if the store does not have it. */
    public static String witnessDigest(AxiomMain.WitnessRecord record) {
        if (record == null) return NO_HASH;
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            for (String atom : new TreeSet<>(record.atoms())) hash.update((escape(atom) + "\n").getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash.digest(), 0, 16);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public static PrAttestation readAttestation(Path file) throws IOException {
        String[] pr;
        Set<String> delta = new TreeSet<>();
        Set<String> passed = new TreeSet<>();
        Set<String> modified = new TreeSet<>();
        Map<String, Evidence> evidence = new TreeMap<>();
        Map<String, String> deltaHashes = new HashMap<>();
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(file))) {
            raw.mark(2);
            int b0 = raw.read();
            int b1 = raw.read();
            raw.reset();
            InputStream in = (b0 == 0x1F && b1 == 0x8B) ? new GZIPInputStream(raw) : raw;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                if (!"#AXIOM-ATTESTATION-V2".equals(br.readLine())) throw new IOException("Stale attestation");
                String header = br.readLine();
                pr = header == null ? new String[0] : header.split("\t", -1);
                if (pr.length != 7 || !pr[0].equals("PR") || pr[1].isBlank() || pr[2].isBlank()
                        || pr[3].isBlank() || pr[4].isBlank() || pr[5].isBlank() || pr[6].isBlank()) throw new IOException("Malformed PR identity");
                for (String line; (line = br.readLine()) != null;) {
                    String[] p = line.split("\t", -1);
                    int fields = switch (p[0]) {
                        case "D", "P", "X" -> 3;
                        case "N" -> 2;
                        default -> throw new IOException("Unknown attestation row");
                    };
                    if (p.length != fields || p[1].isBlank() || p[fields - 1].isBlank()) {
                        throw new IOException("Malformed attestation row");
                    }
                    String key = unescape(p[1]);
                    boolean added = switch (p[0]) {
                        case "D" -> {
                            if (!p[2].equals(NO_HASH)) deltaHashes.put(key, p[2]);
                            yield delta.add(key);
                        }
                        case "P" -> passed.add(key) && evidence.put(key, new Evidence(p[2], new TreeSet<>())) == null;
                        case "N" -> modified.add(key);
                        default -> evidence.containsKey(key) && evidence.get(key).extraAtoms().add(unescape(p[2]));
                    };
                    if (!added) throw new IOException("Malformed attestation row");
                }
            }
        }
        return new PrAttestation(pr[1], pr[2], delta, passed, modified, pr[3], pr[4], pr[5], pr[6], evidence, deltaHashes);
    }

    /**
     * Evaluates a speculative merge group {@code [mainDriftAtoms, PR_1, PR_2, ..., PR_k]} against
     * the Golden Witness Store on {@code main}.
     *
     * @param golden           Golden Witness Store at current {@code main} head {@code M}
     * @param mainDriftByBase  Map from PR base commit {@code B_i} -> atoms changed on {@code main} between {@code B_i} and {@code M}
     * @param batch            Ordered PR attestations in the merge group
     */
    public static MergeCheckResult verifyBatch(
            AxiomMain.GoldenStore golden,
            Map<String, Set<String>> mainDriftByBase,
            List<PrAttestation> batch) {

        // Build inverted index: atom -> Set<testId>
        Map<String, Set<String>> inverted = new HashMap<>();
        for (AxiomMain.WitnessRecord rec : golden.tests().values()) {
            for (String atom : rec.atoms()) {
                inverted.computeIfAbsent(atom, k -> new HashSet<>()).add(rec.testId());
            }
        }

        // For each PR, compute its impacted tests from deltaAtoms
        Map<String, Set<String>> impactedByPr = new LinkedHashMap<>();
        Set<String> allBatchAtoms = new TreeSet<>();
        for (PrAttestation pr : batch) {
            allBatchAtoms.addAll(pr.deltaAtoms());
            Set<String> impacted = new TreeSet<>(pr.addedOrModifiedTests());
            for (String atom : pr.deltaAtoms()) {
                Set<String> hits = inverted.get(atom);
                if (hits != null) impacted.addAll(hits);
            }
            impactedByPr.put(pr.prId(), impacted);
        }

        // Track for every impacted test which PRs touched it
        Map<String, List<String>> testToTouchingPrs = new TreeMap<>();
        for (Map.Entry<String, Set<String>> e : impactedByPr.entrySet()) {
            for (String t : e.getValue()) {
                testToTouchingPrs.computeIfAbsent(t, k -> new ArrayList<>()).add(e.getKey());
            }
        }

        Set<String> mustRun = new TreeSet<>();
        Set<String> reused = new TreeSet<>();
        Map<String, List<String>> reasons = new TreeMap<>();

        for (var rec : golden.tests().values()) {
            if (!rec.passed() || !rec.sealed() || rec.atoms().isEmpty()) {
                mustRun.add(rec.testId());
                reasons.put(rec.testId(), new ArrayList<>(List.of("INCOMPLETE_BASELINE_WITNESS")));
            }
        }
        // A file or resource is an atom only once some test looks it up. A PR from before that cannot
        // have reported an edit to it.
        for (var rec : golden.tests().values()) {
            for (PrAttestation pr : batch) {
                Set<String> drift = mainDriftByBase.getOrDefault(pr.baseCommit(), Set.of());
                if (!drift.isEmpty() && rec.atoms().stream().anyMatch(a -> DynamicAtoms.isDynamic(a) && drift.contains(a))) {
                    mustRun.add(rec.testId());
                    reasons.computeIfAbsent(rec.testId(), k -> new ArrayList<>()).add("LOOKUP_NEWER_THAN_PR:" + pr.prId());
                }
            }
        }
        Set<String> seen = new HashSet<>();
        boolean incomplete = batch.isEmpty() || batch.stream().anyMatch(pr -> !seen.add(pr.prId())
                || mainDriftByBase.get(pr.baseCommit()) == null
                || mainDriftByBase.get(pr.baseCommit()).stream().anyMatch(a -> a == null || a.isBlank()
                        || AxiomClassTransformer.isNeverRecorded(a))
                // No witness names these classes, so every test may depend on them
                || pr.deltaAtoms().stream().anyMatch(AxiomClassTransformer::isNeverRecorded));
        if (incomplete) {
            mustRun.addAll(golden.tests().keySet());
            mustRun.addAll(testToTouchingPrs.keySet());
            for (String id : mustRun) reasons.put(id, List.of("INCOMPLETE_BATCH_OR_DRIFT"));
            return new MergeCheckResult(false, mustRun, Set.of(), reasons);
        }

        // 1. Direct atom-level collision between any two PRs in the batch (even if a brand-new test touches it!)
        Map<String, List<String>> atomToPrs = new HashMap<>();
        for (PrAttestation pr : batch) {
            for (String a : pr.deltaAtoms()) {
                atomToPrs.computeIfAbsent(a, k -> new ArrayList<>()).add(pr.prId());
            }
        }

        // Index PR attestations by ID
        Map<String, PrAttestation> prById = new HashMap<>();
        for (PrAttestation pr : batch) prById.put(pr.prId(), pr);

        for (Map.Entry<String, List<String>> entry : testToTouchingPrs.entrySet()) {
            String testId = entry.getKey();
            List<String> touchingPrs = entry.getValue();
            AxiomMain.WitnessRecord goldenRec = golden.tests().get(testId);

            // Case A: Touched by 2+ PRs in the merge group -> semantic conflict risk -> MUST RUN
            if (touchingPrs.size() > 1) {
                mustRun.add(testId);
                reasons.computeIfAbsent(testId, k -> new ArrayList<>())
                        .add("CROSS_PR_OVERLAP:" + String.join("+", touchingPrs));
                continue;
            }

            String solePrId = touchingPrs.get(0);
            PrAttestation pr = prById.get(solePrId);

            // Case B: Unsealed test or test was NOT verified passing on its PR -> MUST RUN
            if ((goldenRec != null && !goldenRec.sealed()) || !pr.passedTests().contains(testId)) {
                mustRun.add(testId);
                reasons.computeIfAbsent(testId, k -> new ArrayList<>())
                        .add("NOT_VERIFIED_ON_PR:" + solePrId);
                continue;
            }

            // A test whose baseline golden witness does NOT cover its new behavior at HEAD (brand-new
            // test, newly added task membership, modified unwitnessed test, or changed TASK: runtime
            // environment) can exercise helpers absent from goldenRec.atoms(), so another PR or main
            // drift could interfere with it.
            boolean taskEnvChangedForTest = false;
            if (goldenRec != null) {
                for (String a : goldenRec.atoms()) {
                    if ((a.startsWith("TASK:") || a.startsWith("TASK_RES:")) && pr.deltaAtoms().contains(a)) {
                        taskEnvChangedForTest = true;
                        break;
                    }
                }
            }
            // The extra atoms say what the PR's run reached beyond the base witness. They complete the
            // golden witness only if main still has that same witness.
            Evidence evidence = pr.evidence() == null ? null : pr.evidence().get(testId);
            boolean unknownWitness = pr.evidence() != null
                    && (evidence == null || !evidence.baseWitness().equals(witnessDigest(goldenRec)));
            boolean hasUncoveredNewBehavior = goldenRec == null || pr.addedOrModifiedTests().contains(testId)
                    || taskEnvChangedForTest || unknownWitness;
            Set<String> extraAtoms = evidence == null ? Set.of() : evidence.extraAtoms();

            // Case C: Check if main drifted (B_i -> M) on ANY atom in this test's witness!
            Set<String> drift = mainDriftByBase.get(pr.baseCommit());
            if (!drift.isEmpty()) {
                if (hasUncoveredNewBehavior) {
                    // New test, newly established task membership, or changed task env while main
                    // drifted -> conservatively run to prove safe on M!
                    mustRun.add(testId);
                    reasons.computeIfAbsent(testId, k -> new ArrayList<>())
                            .add("NEW_TEST_WITH_MAIN_DRIFT:" + pr.baseCommit());
                    continue;
                }
                List<String> driftHits = new ArrayList<>();
                for (String a : goldenRec.atoms()) {
                    if (drift.contains(a)) driftHits.add(a);
                }
                for (String a : extraAtoms) {
                    if (drift.contains(a)) driftHits.add(a);
                }
                if (!driftHits.isEmpty()) {
                    mustRun.add(testId);
                    reasons.computeIfAbsent(testId, k -> new ArrayList<>())
                            .add("MAIN_DRIFT_OVERLAP:" + driftHits.get(0));
                    continue;
                }
            }

            // Case D: A new test, newly established task membership, or changed task env in a
            // multi-PR batch could touch helpers mutated by another PR in the batch!
            if (hasUncoveredNewBehavior && batch.size() > 1) {
                mustRun.add(testId);
                reasons.computeIfAbsent(testId, k -> new ArrayList<>())
                        .add("NEW_TEST_IN_MULTI_PR_BATCH:" + solePrId);
                continue;
            }

            // Case E: The PR made the test reach code that another PR changes
            String hit = null;
            for (PrAttestation other : batch) {
                if (other == pr) continue;
                for (String a : extraAtoms) {
                    if (other.deltaAtoms().contains(a)) hit = other.prId() + ":" + a;
                }
            }
            if (hit != null) {
                mustRun.add(testId);
                reasons.computeIfAbsent(testId, k -> new ArrayList<>()).add("CROSS_PR_OVERLAP:" + solePrId + "+" + hit);
                continue;
            }

            // Provably disjoint from main drift AND all other PRs -> REUSE PR PROOF (0 re-runs!)
            if (!mustRun.contains(testId)) reused.add(testId);
        }

        // Also check any PR's delta colliding directly with another PR's delta on an atom with unindexed tests
        for (Map.Entry<String, List<String>> ae : atomToPrs.entrySet()) {
            if (ae.getValue().size() > 1) {
                Set<String> impacted = inverted.getOrDefault(ae.getKey(), Set.of());
                for (String t : impacted) {
                    reused.remove(t);
                    mustRun.add(t);
                    reasons.computeIfAbsent(t, k -> new ArrayList<>())
                            .add("SHARED_ATOM_MUTATION:" + ae.getKey());
                }
            }
        }

        return new MergeCheckResult(mustRun.isEmpty(), mustRun, reused, reasons);
    }
}
