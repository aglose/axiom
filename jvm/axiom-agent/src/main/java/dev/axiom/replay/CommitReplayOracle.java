package dev.axiom.replay;

import dev.axiom.cli.AxiomMain;
import dev.axiom.select.Stage1Selector;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 4A Automated Historical Git-Commit Replay Engine.
 *
 * <p>Replays the last {@code N} real commits on a Git repository against Axiom's Stage-1
 * pre-compile selector &amp; Golden Witness Store to empirically measure real-world module skip
 * rates, no-op commit rates, body-only vs ABI/inline escalation distribution, and selection latency.
 */
public final class CommitReplayOracle {

    private CommitReplayOracle() {}

    public record CommitStats(
            String sha,
            String subject,
            int filesChanged,
            int modulesCompiled,
            int totalModules,
            int candidateTests,
            String primaryKind) {}

    public record ReplayReport(
            int commitsReplayed,
            int zeroCompileCommits,
            int singleModuleCommits,
            double avgModuleSkipPct,
            double avgCodeCommitTestSkipPct,
            int codeCommitsAnalyzed,
            long elapsedMs,
            List<CommitStats> commits) {}

    public static ReplayReport replayStage1History(
            Path repoRoot,
            AxiomMain.GoldenStore golden,
            int commitCount) throws Exception {
        return replayStage1History(repoRoot, golden, commitCount, null);
    }

    public static ReplayReport replayStage1History(
            Path repoRoot,
            AxiomMain.GoldenStore golden,
            int commitCount,
            Path exportedGraphFile) throws Exception {
        long t0 = System.nanoTime();
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(repoRoot, exportedGraphFile);
        int totalModules = Math.max(1, graph.modules().size());

        String gitPrefix = "";
        try {
            gitPrefix = execGit(repoRoot, "rev-parse", "--show-prefix").trim();
        } catch (Throwable ignored) {
        }

        String logOut = execGit(repoRoot, "log", "--first-parent", "-n", String.valueOf(commitCount), "--format=%H\t%s");
        List<CommitStats> stats = new ArrayList<>();
        int zeroCompile = 0;
        int singleModule = 0;
        double sumSkipPct = 0.0;

        int totalTests = golden == null ? 0 : golden.tests().size();
        java.util.Set<String> alwaysRunUnsealed = new java.util.HashSet<>();
        if (golden != null) {
            for (AxiomMain.WitnessRecord r : golden.tests().values()) {
                if (!r.passed() || !r.sealed() || r.atoms().isEmpty()) {
                    alwaysRunUnsealed.add(r.testId());
                }
            }
        }
        double sumTestSkipPct = 0.0;
        int codeCommits = 0;

        for (String line : logOut.split("\n")) {
            if (line.isBlank()) continue;
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String sha = line.substring(0, tab).trim();
            String subject = line.substring(tab + 1).trim();

            String rawDiff = execGit(repoRoot, "diff-tree", "-p", "-m", "--first-parent", "--no-commit-id", "--root", "-M", sha);
            Map<String, String> diffs = splitUnifiedDiff(rawDiff);
            if (!gitPrefix.isEmpty()) {
                Map<String, String> stripped = new LinkedHashMap<>();
                for (Map.Entry<String, String> de : diffs.entrySet()) {
                    String k = de.getKey();
                    if (k.startsWith(gitPrefix)) {
                        stripped.put(k.substring(gitPrefix.length()), de.getValue());
                    } else {
                        stripped.put(k, de.getValue());
                    }
                }
                diffs = stripped;
            }
            Stage1Selector.Stage1Plan plan = Stage1Selector.plan(repoRoot, graph, golden, diffs);

            int compiled = plan.modulesToCompile().size();
            if (compiled == 0) zeroCompile++;
            if (compiled <= 1) singleModule++;
            double skipPct = 100.0 * (totalModules - compiled) / totalModules;
            sumSkipPct += skipPct;

            String primaryKind = plan.classifications().isEmpty()
                    ? "EMPTY"
                    : plan.classifications().stream()
                            .map(c -> c.kind().name())
                            .max(String::compareTo)
                            .orElse("UNKNOWN");

            int candTests;
            if ("BUILD_CONFIG_GLOBAL".equals(primaryKind)) {
                candTests = totalTests;
            } else if (totalTests > 0) {
                java.util.Set<String> combined = new java.util.HashSet<>(plan.candidateTests());
                combined.addAll(alwaysRunUnsealed);
                candTests = combined.size();
            } else {
                candTests = plan.candidateTests().size();
            }
            if (totalTests > 0 && compiled > 0 && !"BUILD_CONFIG_GLOBAL".equals(primaryKind)) {
                codeCommits++;
                sumTestSkipPct += 100.0 * (totalTests - candTests) / totalTests;
            }

            stats.add(new CommitStats(
                    sha.substring(0, Math.min(8, sha.length())),
                    subject,
                    diffs.size(),
                    compiled,
                    totalModules,
                    candTests,
                    primaryKind));
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        double avgSkip = stats.isEmpty() ? 0.0 : sumSkipPct / stats.size();
        double avgCodeTestSkip = codeCommits == 0 ? 0.0 : sumTestSkipPct / codeCommits;
        return new ReplayReport(stats.size(), zeroCompile, singleModule, avgSkip, avgCodeTestSkip, codeCommits, elapsedMs, stats);
    }

    public static Map<String, String> splitUnifiedDiff(String raw) {
        Map<String, String> diffs = new LinkedHashMap<>();
        String curFile = null;
        StringBuilder curBuf = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.startsWith("diff --git ")) {
                if (curFile != null) diffs.put(curFile, curBuf.toString());
                curBuf.setLength(0);
                String[] parts = line.split(" ");
                curFile = parts.length >= 4 && parts[3].startsWith("b/") ? parts[3].substring(2) : null;
            } else {
                curBuf.append(line).append('\n');
            }
        }
        if (curFile != null) diffs.put(curFile, curBuf.toString());
        return diffs;
    }

    private static String execGit(Path repoRoot, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoRoot.toAbsolutePath().toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] bytes = p.getInputStream().readAllBytes();
        p.waitFor();
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
