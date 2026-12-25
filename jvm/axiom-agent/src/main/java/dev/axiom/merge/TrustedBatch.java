package dev.axiom.merge;

import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.TaskEnvironments;
import dev.axiom.store.AtomDiff;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** The protected workflow supplies an independent inventory. The .axp files themselves are unsigned. */
public record TrustedBatch(List<MergeQueueVerifier.PrAttestation> prs, Map<String, Set<String>> drift) {
    private static void check(boolean ok) throws IOException {
        if (!ok) throw new IOException("Incomplete or mismatched trusted batch. Run the full merge suite.");
    }

    public static String digest(Path path) throws IOException {
        try (var stream = Files.newInputStream(path)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int n; (n = stream.read(buffer)) >= 0;) hash.update(buffer, 0, n);
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean revision(String s) {
        return s.matches("[0-9a-f]{40}([0-9a-f]{24})?");
    }

    public static TrustedBatch load(Path manifest, String repo, String suite, String main, Path golden,
                                    String files) throws IOException {
        check(!repo.isBlank() && !suite.isBlank() && revision(main) && !Files.isSymbolicLink(manifest));
        String workspace = System.getenv("GITHUB_WORKSPACE");
        if ("true".equals(System.getenv("GITHUB_ACTIONS"))) {
            String temp = System.getenv("RUNNER_TEMP");
            check(temp != null && workspace != null && manifest.toRealPath().startsWith(Path.of(temp).toRealPath())
                    && !manifest.toRealPath().startsWith(Path.of(workspace).toRealPath()));
        }
        String mainDigest = digest(golden);
        Map<String, String> baselineByCommit = new HashMap<>();
        baselineByCommit.put(main, mainDigest);
        String[] paths = files.split(",", -1);
        var lines = Files.readAllLines(manifest);
        check(lines.size() > paths.length && lines.get(0).equals(String.join("\t",
                "AXIOM1", repo, suite, main, mainDigest, Integer.toString(paths.length))));
        List<MergeQueueVerifier.PrAttestation> batch = new ArrayList<>();
        Set<String> ids = new HashSet<>(), bases = new HashSet<>();
        for (int i = 0; i < paths.length; i++) {
            String[] row = lines.get(i + 1).split("\t", -1);
            check(row.length == 6 && row[0].equals("PR") && ids.add(row[1]) && revision(row[2])
                    && revision(row[3]) && !paths[i].isBlank() && row[5].matches("[a-f0-9]{64}"));
            check(row[5].equals(baselineByCommit.computeIfAbsent(row[2], ignored -> row[5])));
            Path file = Path.of(paths[i].trim());
            check(!Files.isSymbolicLink(file) && row[4].equals(digest(file)));
            var pr = MergeQueueVerifier.readAttestation(file);
            check(row[1].equals(pr.prId()) && row[2].equals(pr.baseCommit()) && row[3].equals(pr.headCommit()));
            check(repo.equals(pr.repoId()) && suite.equals(pr.suite()) && row[5].equals(pr.baseDigest()));
            batch.add(pr);
            bases.add(pr.baseCommit());
        }
        Map<String, Set<String>> drift = new HashMap<>();
        for (String line : lines.subList(paths.length + 1, lines.size())) {
            String[] row = line.split("\t", -1);
            if (row.length == 2 && row[0].equals("SAME")) {
                // merge-batch compared the two stores and found no difference
                check(bases.remove(row[1]));
                drift.put(row[1], Set.of());
                continue;
            }
            check(row.length >= 3 && row[0].equals("DRIFT") && bases.remove(row[1])
                    && row[2].equals(Integer.toString(row.length - 3)));
            // Somebody who writes this file by hand must not leave out the drift between two different stores
            check((row.length == 3) == mainDigest.equals(baselineByCommit.get(row[1])));
            Set<String> atoms = new HashSet<>();
            for (int i = 3; i < row.length; i++) {
                check(row[i].matches("[A-Z][A-Z0-9_]*:.+") && atoms.add(MergeQueueVerifier.unescape(row[i])));
            }
            drift.put(row[1], Set.copyOf(atoms));
        }
        check(bases.isEmpty());
        return new TrustedBatch(List.copyOf(batch), Map.copyOf(drift));
    }

    /**
     * Writes the batch file {@link #load} reads. {@code heads} are the PR heads in the merge group, in the
     * order of {@code files}. They come from the queue: a record of an older push must not count for the PR.
     */
    public static void write(Path out, String repo, String suite, String main, Path golden, String files,
                             String heads, String baseStores) throws IOException {
        String[] paths = files.split(",", -1);
        String[] headCommits = heads.split(",", -1);
        if (paths.length != headCommits.length) {
            throw new IOException("Got " + paths.length + " attestation(s) but " + headCommits.length
                    + " head commit(s). List every pull request of the merge group in both, in the same order.");
        }
        String mainDigest = digest(golden);
        Map<String, Path> storeByDigest = new HashMap<>();
        for (String store : baseStores.split(",")) {
            if (!store.isBlank()) storeByDigest.put(digest(Path.of(store.trim())), Path.of(store.trim()));
        }
        var text = new StringBuilder(String.join("\t", "AXIOM1", repo, suite, main, mainDigest,
                Integer.toString(paths.length))).append('\n');
        Map<String, String> storeOfBase = new TreeMap<>();
        for (int i = 0; i < paths.length; i++) {
            Path file = Path.of(paths[i].trim());
            var pr = MergeQueueVerifier.readAttestation(file);
            String head = headCommits[i].trim();
            if (!head.equals(pr.headCommit())) {
                throw new IOException(file + " is from commit " + pr.headCommit() + " of PR " + pr.prId()
                        + ", but the merge group has " + head + ". Run axiom attest on that commit.");
            }
            if (!repo.equals(pr.repoId()) || !suite.equals(pr.suite())) {
                throw new IOException(file + " is for suite " + pr.suite() + " of " + pr.repoId() + ", not "
                        + suite + " of " + repo + ".");
            }
            String other = storeOfBase.putIfAbsent(pr.baseCommit(), pr.baseDigest());
            if (other != null && !other.equals(pr.baseDigest())) {
                throw new IOException("Two pull requests used different baselines for commit " + pr.baseCommit() + ".");
            }
            text.append(String.join("\t", "PR", pr.prId(), pr.baseCommit(), head, digest(file), pr.baseDigest())).append('\n');
        }
        Map<String, String> mainAtoms = null;
        for (var base : storeOfBase.entrySet()) {
            if (base.getValue().equals(mainDigest)) {
                text.append("DRIFT\t").append(base.getKey()).append("\t0\n");
                continue;
            }
            Path store = storeByDigest.get(base.getValue());
            if (store == null) {
                throw new IOException("Pass the baseline of commit " + base.getKey() + " in --base-stores: the exact file with"
                        + " SHA-256 " + base.getValue() + " that axiom attest read.");
            }
            if (mainAtoms == null) mainAtoms = new TreeMap<>(AxiomMain.readGolden(golden).atoms());
            var atoms = new TreeSet<>(AtomDiff.between(new TreeMap<>(AxiomMain.readGolden(store).atoms()), mainAtoms).atoms());
            atoms.removeIf(TaskEnvironments::isTaskMetadataAtom);
            if (atoms.isEmpty()) {
                text.append("SAME\t").append(base.getKey()).append('\n');
                continue;
            }
            text.append("DRIFT\t").append(base.getKey()).append('\t').append(atoms.size());
            for (String atom : atoms) text.append('\t').append(MergeQueueVerifier.escape(atom));
            text.append('\n');
        }
        if (out.toAbsolutePath().getParent() != null) Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, text);
        load(out, repo, suite, main, golden, files);
    }
}
