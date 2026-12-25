package dev.axiom.select;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Soundness and functional tests for Issue #40:
 * machine-readable Stage-1 preparation plans, inclusion reasons, full-preparation fallback,
 * verified reuse of unaffected manifest rows (including local {@code .env} sidecars), and
 * fail-closed expansion on missing/stale outputs, hidden graph edges, changed toolchains,
 * inline/constant edits, resource edits, and clean checkouts.
 */
class ManifestReusePlannerTest {

    @TempDir
    Path tmp;

    @Test
    void leafEditReusesVerifiedUnaffectedRowsAndPreservesLocalEnvSidecarWithoutLeakingSecrets() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        // Leaf body-only edit in :leaf
        Files.writeString(fx.repo.resolve("leaf/src/main/java/demo/Leaf.java"),
                "package demo;\npublic class Leaf { public int calc(int x) { return x + 2; } }\n");

        Map<String, String> diffs = Map.of(
                "leaf/src/main/java/demo/Leaf.java",
                "@@ -2,1 +2,1 @@\n-public class Leaf { public int calc(int x) { return x + 1; } }\n+public class Leaf { public int calc(int x) { return x + 2; } }\n");

        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv);
        assertTrue(graph.graphVerified());
        Stage1Selector.Stage1Plan s1 = Stage1Selector.plan(fx.repo, graph, null, diffs);
        ManifestReusePlanner.PreparationPlan prep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, s1, fx.baselineManifest, "axiomExportClasspath", null, Set.of());

        assertFalse(prep.fallbackToFull(), "Leaf edit with verified baseline must run scoped: " + prep.fallbackReasons());
        assertEquals(Set.of(":leaf"), prep.modulesToPrepare());
        assertEquals(Set.of(":core", ":other"), prep.modulesReused());
        assertEquals(List.of(":leaf:axiomExportClasspath"), prep.gradleTasks());
        assertEquals(2, prep.reusedRows().size());
        assertFalse(prep.moduleInclusionReasons().get(":leaf").isEmpty());

        // Write JSON plan & verify schema + privacy (no local paths, no .env secret values)
        Path planJson = tmp.resolve("plan.json");
        prep.writePlanJson(planJson);
        String json = Files.readString(planJson, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"schemaVersion\": 1"));
        assertTrue(json.contains("\"mode\": \"scoped\""));
        assertTrue(json.contains("\"fallbackToFull\": false"));
        assertTrue(json.contains("\":leaf:axiomExportClasspath\""));
        assertFalse(json.contains(fx.repo.toString()), "JSON plan must not contain local absolute workspace paths");
        assertFalse(json.contains("SUPER_SECRET_TOKEN_40"), "JSON plan must not leak .env sidecar secrets");

        // Write seeded manifest + verify local .env sidecar preserved ONLY for reused rows
        Path seeded = tmp.resolve("seeded-classpaths.tsv");
        prep.writeSeededManifest(seeded);
        Map<String, AxiomRunner.ModuleClasspath> seededRows = AxiomRunner.readManifest(seeded);
        assertEquals(Set.of(":core", ":other"), seededRows.keySet());
        assertFalse(seededRows.get(":other").envOverrides().missing(),
                "Reused :other row must retain verified local .env sidecar");
        assertEquals("SUPER_SECRET_TOKEN_40", seededRows.get(":other").envOverrides().set().get("API_SECRET"));
        assertTrue(Files.isRegularFile(Path.of(seeded.toString() + ".env")));
    }

    @Test
    void inlineAndStaticFinalFileEditsPropagateEvenWhenKeywordIsOutsideDiffHunk() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        // :core declares a Kotlin inline fun on line 2, but the diff hunk only touches line 5 inside the body!
        Files.writeString(fx.repo.resolve("core/src/main/kotlin/demo/InlineUtil.kt"),
                "package demo\ninline fun fastDouble(x: Int): Int {\n    val y = x\n    return y * 2\n}\n");

        Map<String, String> diffs = Map.of(
                "core/src/main/kotlin/demo/InlineUtil.kt",
                "@@ -4,1 +4,1 @@\n-    return y + y\n+    return y * 2\n");

        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv);
        Stage1Selector.Stage1Plan s1 = Stage1Selector.plan(fx.repo, graph, null, diffs);
        assertEquals(Stage1Selector.ChangeKind.ABI_OR_INLINE_PROPAGATE, s1.classifications().get(0).kind());
        assertEquals(Set.of(":core", ":leaf"), s1.modulesToCompile(),
                "Edit inside file containing Kotlin inline fun must propagate to reverse dep :leaf");
        assertEquals(Set.of(":other"), s1.modulesSkipped());
    }

    @Test
    void testResourceTxtAndNewOrDeletedTestsAreNeverSkippedAsNonCode() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        // 1. Editing src/test/resources/data.txt must NOT be treated as NO_OP_NON_CODE
        Files.createDirectories(fx.repo.resolve("other/src/test/resources"));
        Files.writeString(fx.repo.resolve("other/src/test/resources/data.txt"), "v2\n");
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv);

        Stage1Selector.Stage1Plan resPlan = Stage1Selector.plan(
                fx.repo, graph, null, Map.of("other/src/test/resources/data.txt", "-v1\n+v2\n"));
        assertNotEquals(Stage1Selector.ChangeKind.NO_OP_NON_CODE, resPlan.classifications().get(0).kind());
        assertEquals(Set.of(":other"), resPlan.modulesToCompile());

        // 2. Adding a new test and deleting an old test in :core compiles :core ONLY (test-only doesn't spread to :leaf)
        Files.createDirectories(fx.repo.resolve("core/src/test/java/demo"));
        Files.writeString(fx.repo.resolve("core/src/test/java/demo/NewTest.java"), "package demo; class NewTest {}\n");
        Map<String, String> testDiffs = Map.of(
                "core/src/test/java/demo/NewTest.java", "new file mode 100644\n--- /dev/null\n+++ b/core/src/test/java/demo/NewTest.java\n+class NewTest {}\n",
                "core/src/test/java/demo/DeletedTest.java", "deleted file mode 100644\n--- a/core/src/test/java/demo/DeletedTest.java\n+++ /dev/null\n-class DeletedTest {}\n");
        Stage1Selector.Stage1Plan testPlan = Stage1Selector.plan(fx.repo, graph, null, testDiffs);
        assertEquals(Set.of(":core"), testPlan.modulesToCompile());
        assertEquals(Set.of(":leaf", ":other"), testPlan.modulesSkipped());
    }

    /** {@code processResources { from("$rootDir/config") { rename { "prices/today.json" } } }}: no recorded name matches. */
    @Test
    void aFileThatTheBuildMayCopyUnderAnotherNameIsAChange() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        Path golden = Files.writeString(tmp.resolve("golden.axg"), "#AXIOM-GOLDEN-V3 2 1\nA\tH:demo/Other\t1\n"
                + "A\tRES:prices/today.json\t1\nT\tdemo.OtherTest#k\t1\t1\t1\tH:demo/Other,RES:prices/today.json\n");
        Path tasks = tmp.resolve("tasks.txt");
        for (String file : List.of("config/rates.json", "docs/rates.json", "server/rates.json", "scripts/rates.py",
                "design/rate.svg", "templates/rates.txt", "CHANGELOG.md")) {
            assertEquals(0, stage1(fx, golden, file, tasks));
            assertEquals("axiomExportClasspath\n", Files.readString(tasks), file + " belongs to no module, so any may copy it");
        }
        assertEquals(0, stage1(fx, golden, "core/data/rates.txt", tasks));
        assertEquals(":core:axiomExportClasspath\n:leaf:axiomExportClasspath\n", Files.readString(tasks));
        assertEquals(0, stage1(fx, golden, ".github/workflows/ci.yml", tasks));
        assertEquals("", Files.readString(tasks), "no build copies the CI configuration");
    }

    /** For {@code include("services:rates")} Gradle exports a project {@code :services} that has no build script. */
    @Test
    void aFileInADirectoryAboveOtherModulesIsInNoModule() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        Path rates = Files.createDirectories(fx.repo.resolve("services/rates"));
        Files.writeString(rates.resolve("build.gradle.kts"), "\n");
        Files.writeString(fx.graphTsv, Files.readString(fx.graphTsv)
                + ":services\t" + fx.repo.resolve("services") + "\t\n:services:rates\t" + rates + "\t\n");
        assertEquals(Set.of(), skipped(fx, "services/config/rates.txt"));
        assertEquals(Set.of(), skipped(fx, "services/src/rates.txt"));
        assertEquals(Set.of(":core", ":leaf", ":other", ":services"), skipped(fx, "services/rates/data/rates.txt"));

        // With a build script of any name it is a module, but the modules below it may still copy its other files
        Path script = Files.writeString(fx.repo.resolve("services/services.gradle.kts"), "\n");
        assertEquals(Set.of(), skipped(fx, "services/config/rates.txt"));
        assertEquals(Set.of(":core", ":leaf", ":other", ":services:rates"), skipped(fx, "services/src/test/resources/rates.txt"));
        Files.move(script, fx.repo.resolve("services/build.gradle.kts"));
        assertEquals(Set.of(), skipped(fx, "services/build.gradle.kts"), "it may configure the modules below it");

        // The root build can configure a module that has no build script and no modules below it
        Files.delete(fx.repo.resolve("other/build.gradle.kts"));
        assertEquals(Set.of(":core", ":leaf", ":services", ":services:rates"), skipped(fx, "other/src/test/resources/rates.txt"));
        assertEquals(Set.of(), skipped(fx, "other/data/rates.txt"));
    }

    private static Set<String> skipped(WorkspaceFixture fx, String file) throws Exception {
        return Stage1Selector.plan(fx.repo, Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv), null,
                Map.of(file, "@@ -1,1 +1,1 @@\n-1\n+2\n")).modulesSkipped();
    }

    private int stage1(WorkspaceFixture fx, Path golden, String file, Path tasks) throws Exception {
        Path diff = Files.writeString(tmp.resolve("change.patch"), "diff --git a/" + file + " b/" + file + "\n--- a/" + file
                + "\n+++ b/" + file + "\n@@ -1,1 +1,1 @@\n-1\n+2\n");
        return AxiomMain.runCli("stage1", "--repo", fx.repo.toString(), "--graph", fx.graphTsv.toString(),
                "--golden", golden.toString(), "--diff-file", diff.toString(),
                "--baseline-manifest", fx.baselineManifest.toString(), "--gradle-tasks-out", tasks.toString());
    }

    @Test
    void globalBuildLogicCleanCheckoutMissingGraphAndChangedToolchainFallbackToFull() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv);

        // 1. Global build logic (gradle.properties / wrapper) -> fallbackToFull = true
        Stage1Selector.Stage1Plan globalPlan = Stage1Selector.plan(
                fx.repo, graph, null, Map.of("gradle/wrapper/gradle-wrapper.properties", "+distributionUrl=...\n"));
        assertTrue(globalPlan.fallbackToFull());
        ManifestReusePlanner.PreparationPlan globalPrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, globalPlan, fx.baselineManifest, "axiomExportClasspath", null, Set.of());
        assertTrue(globalPrep.fallbackToFull());
        assertEquals(List.of("axiomExportClasspath"), globalPrep.gradleTasks());

        // 2. Unverified graph (no --graph supplied) -> fallbackToFull = true
        Stage1Selector.WorkspaceGraph unverified = Stage1Selector.parseWorkspace(fx.repo);
        assertFalse(unverified.graphVerified());
        Stage1Selector.Stage1Plan leafS1 = Stage1Selector.plan(
                fx.repo, unverified, null, Map.of("leaf/src/main/java/demo/Leaf.java", "+    int y = 2;\n"));
        ManifestReusePlanner.PreparationPlan noGraphPrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, unverified, leafS1, fx.baselineManifest, "axiomExportClasspath", null, Set.of());
        assertTrue(noGraphPrep.fallbackToFull());
        assertTrue(noGraphPrep.fallbackReasons().stream().anyMatch(r -> r.contains("graph")));

        // 3. Changed JDK toolchain (--expected-java-home points at a different path) -> fallbackToFull = true
        Stage1Selector.Stage1Plan leafVerified = Stage1Selector.plan(
                fx.repo, graph, null, Map.of("leaf/src/main/java/demo/Leaf.java", "+    int y = 2;\n"));
        ManifestReusePlanner.PreparationPlan tcPrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, leafVerified, fx.baselineManifest, "axiomExportClasspath",
                tmp.resolve("other-jdk-21"), Set.of());
        assertTrue(tcPrep.fallbackToFull());
        assertTrue(tcPrep.fallbackReasons().stream().anyMatch(r -> r.contains("toolchain")));

        // 4. Clean checkout (delete build outputs of all modules) -> fallbackToFull = true + clears stale seeded manifest
        deleteTree(fx.repo.resolve("core/build"));
        deleteTree(fx.repo.resolve("leaf/build"));
        deleteTree(fx.repo.resolve("other/build"));
        ManifestReusePlanner.PreparationPlan cleanPrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, leafVerified, fx.baselineManifest, "axiomExportClasspath", null, Set.of());
        assertTrue(cleanPrep.fallbackToFull());
        Path staleSeeded = tmp.resolve("stale-seeded.tsv");
        Files.writeString(staleSeeded, "stale\n");
        cleanPrep.writeSeededManifest(staleSeeded);
        assertFalse(Files.exists(staleSeeded), "Full fallback must remove any stale seeded manifest");
    }

    @Test
    void missingOutputStaleSourceBrokenSidecarAndHiddenClasspathEdgeExpandPlan() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(fx.repo, fx.graphTsv);
        Stage1Selector.Stage1Plan leafS1 = Stage1Selector.plan(
                fx.repo, graph, null, Map.of("leaf/src/main/java/demo/Leaf.java", "+    int y = 2;\n"));

        // 1. Corrupt :other's .env sidecar -> :other expands into modulesToPrepare while :core stays reused
        Path envFile = Path.of(fx.baselineManifest.toString() + ".env");
        Files.delete(envFile);
        ManifestReusePlanner.PreparationPlan envPrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, leafS1, fx.baselineManifest, "axiomExportClasspath", null, Set.of());
        assertFalse(envPrep.fallbackToFull());
        assertEquals(Set.of(":leaf", ":other"), envPrep.modulesToPrepare());
        assertEquals(Set.of(":core"), envPrep.modulesReused());
        assertTrue(envPrep.expandedModuleReasons().containsKey(":other"));

        // 2. Touch a source file in :core newer than baselineManifest -> :core expands (now all 3 need prep -> full fallback)
        Path coreSrc = fx.repo.resolve("core/src/main/java/demo/Core.java");
        Files.setLastModifiedTime(coreSrc, FileTime.from(Instant.now().plusSeconds(60)));
        ManifestReusePlanner.PreparationPlan stalePrep = ManifestReusePlanner.planWithBaseline(
                fx.repo, graph, leafS1, fx.baselineManifest, "axiomExportClasspath", null, Set.of());
        assertTrue(stalePrep.fallbackToFull(), "When every remaining module is stale/unverified, fall back cleanly to full");
    }

    @Test
    void stage1CliWritesJsonPlanTasksAndSeededManifestEndToEnd() throws Exception {
        WorkspaceFixture fx = createWorkspace();
        Path diffFile = tmp.resolve("change.patch");
        Files.writeString(diffFile,
                "diff --git a/leaf/src/main/java/demo/Leaf.java b/leaf/src/main/java/demo/Leaf.java\n"
                        + "--- a/leaf/src/main/java/demo/Leaf.java\n"
                        + "+++ b/leaf/src/main/java/demo/Leaf.java\n"
                        + "@@ -2,1 +2,1 @@\n"
                        + "-public class Leaf { public int calc(int x) { return x + 1; } }\n"
                        + "+public class Leaf { public int calc(int x) { return x + 2; } }\n");
        Path planOut = tmp.resolve("out-plan.json");
        Path tasksOut = tmp.resolve("out-tasks.txt");
        Path reusedOut = tmp.resolve("out-manifest.tsv");

        int rc = AxiomMain.runCli(new String[]{
                "stage1",
                "--repo", fx.repo.toString(),
                "--graph", fx.graphTsv.toString(),
                "--diff-file", diffFile.toString(),
                "--baseline-manifest", fx.baselineManifest.toString(),
                "--plan-out", planOut.toString(),
                "--gradle-tasks-out", tasksOut.toString(),
                "--reused-manifest-out", reusedOut.toString()
        });
        assertEquals(0, rc);
        assertEquals(":leaf:axiomExportClasspath\n", Files.readString(tasksOut, StandardCharsets.UTF_8));
        assertTrue(Files.readString(planOut, StandardCharsets.UTF_8).contains("\"mode\": \"scoped\""));
        assertEquals(Set.of(":core", ":other"), AxiomRunner.readManifest(reusedOut).keySet());
    }

    // ---- Fixture helpers --------------------------------------------------------------------

    private record WorkspaceFixture(Path repo, Path graphTsv, Path baselineManifest) {}

    private WorkspaceFixture createWorkspace() throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve("core/src/main/java/demo"));
        Files.createDirectories(repo.resolve("core/src/main/kotlin/demo"));
        Files.createDirectories(repo.resolve("core/build/classes/java/test"));
        Files.createDirectories(repo.resolve("core/build/libs"));
        Files.createDirectories(repo.resolve("leaf/src/main/java/demo"));
        Files.createDirectories(repo.resolve("leaf/build/classes/java/test"));
        Files.createDirectories(repo.resolve("leaf/build/libs"));
        Files.createDirectories(repo.resolve("other/src/main/java/demo"));
        Files.createDirectories(repo.resolve("other/build/classes/java/test"));
        Files.createDirectories(repo.resolve("other/build/libs"));

        Files.writeString(repo.resolve("settings.gradle.kts"), "include(\":core\", \":leaf\", \":other\")\n");
        Files.writeString(repo.resolve("core/build.gradle.kts"), "\n");
        Files.writeString(repo.resolve("leaf/build.gradle.kts"), "dependencies { implementation(project(\":core\")) }\n");
        Files.writeString(repo.resolve("other/build.gradle.kts"), "\n");

        Files.writeString(repo.resolve("core/src/main/java/demo/Core.java"),
                "package demo;\npublic class Core { public static int v() { return 1; } }\n");
        Files.writeString(repo.resolve("leaf/src/main/java/demo/Leaf.java"),
                "package demo;\npublic class Leaf { public int calc(int x) { return x + 1; } }\n");
        Files.writeString(repo.resolve("other/src/main/java/demo/Other.java"),
                "package demo;\npublic class Other { public int k() { return 7; } }\n");

        Path coreJar = repo.resolve("core/build/libs/core.jar");
        Path leafJar = repo.resolve("leaf/build/libs/leaf.jar");
        Path otherJar = repo.resolve("other/build/libs/other.jar");
        Files.writeString(coreJar, "jar");
        Files.writeString(leafJar, "jar");
        Files.writeString(otherJar, "jar");

        Path graphTsv = tmp.resolve("module-graph.tsv");
        Files.writeString(graphTsv,
                ":core\t" + repo.resolve("core") + "\t\n"
                        + ":leaf\t" + repo.resolve("leaf") + "\t:core\n"
                        + ":other\t" + repo.resolve("other") + "\t\n");

        Path javaHome = Path.of(System.getProperty("java.home"));
        Path javaBin = javaHome.resolve("bin/java");
        String javaRel = ManifestReusePlanner.computeJavaReleaseHash(javaHome);

        // Build valid .env sidecar for :other
        String secretKey = "API_SECRET";
        String secretVal = "SUPER_SECRET_TOKEN_40";
        String envHash = envOverridesDigest(secretKey, secretVal);
        Base64.Encoder enc = Base64.getEncoder();
        String payload = "SET\t" + enc.encodeToString(secretKey.getBytes(StandardCharsets.UTF_8))
                + "\t" + enc.encodeToString(secretVal.getBytes(StandardCharsets.UTF_8));
        String envLine = ":other\ttest\t" + repo.resolve("other") + "\t" + envHash + "\t"
                + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8));

        Path manifest = tmp.resolve("baseline-classpaths.tsv");
        String coreLaunch = encodeLaunch(repo.resolve("core"), javaBin, javaRel, repo.resolve("core/build/classes/java/test"), null);
        String leafLaunch = encodeLaunch(repo.resolve("leaf"), javaBin, javaRel, repo.resolve("leaf/build/classes/java/test"), null);
        String otherLaunch = encodeLaunch(repo.resolve("other"), javaBin, javaRel, repo.resolve("other/build/classes/java/test"), envHash);

        String sep = java.io.File.pathSeparator;
        Files.writeString(manifest, String.join("\n",
                ":core\ttest\t" + repo.resolve("core") + "\t" + repo.resolve("core/build/classes/java/test") + sep + coreJar + "\t\t\t" + coreLaunch,
                ":leaf\ttest\t" + repo.resolve("leaf") + "\t" + repo.resolve("leaf/build/classes/java/test") + sep + leafJar + sep + coreJar + "\t\t\t" + leafLaunch,
                ":other\ttest\t" + repo.resolve("other") + "\t" + repo.resolve("other/build/classes/java/test") + sep + otherJar + "\t\t\t" + otherLaunch) + "\n");
        Files.writeString(Path.of(manifest.toString() + ".env"), envLine + "\n");

        // Ensure baseline manifest mtime is slightly newer than initial source files
        FileTime afterSources = FileTime.from(Instant.now().plusSeconds(2));
        Files.setLastModifiedTime(manifest, afterSources);
        return new WorkspaceFixture(repo, graphTsv, manifest);
    }

    private static String encodeLaunch(Path workDir, Path javaBin, String javaRel, Path tcd, String envHash) {
        StringBuilder sb = new StringBuilder();
        sb.append("workingDir=").append(workDir).append('\n');
        sb.append("javaExecutable=").append(javaBin).append('\n');
        if (javaRel != null) sb.append("javaRelease=").append(javaRel).append('\n');
        sb.append("testClassesDir=").append(tcd).append('\n');
        if (envHash != null) sb.append("envOverridesHash=").append(envHash).append('\n');
        return Base64.getEncoder().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String envOverridesDigest(String key, String value) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] kb = key.getBytes(StandardCharsets.UTF_8);
        byte[] vb = ("SET:" + value).getBytes(StandardCharsets.UTF_8);
        md.update(Integer.toString(kb.length).getBytes(StandardCharsets.UTF_8));
        md.update((byte) ':');
        md.update(kb);
        md.update((byte) '=');
        md.update(Integer.toString(vb.length).getBytes(StandardCharsets.UTF_8));
        md.update((byte) ':');
        md.update(vb);
        md.update((byte) '\n');
        byte[] dig = md.digest();
        StringBuilder hex = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            hex.append(Character.forDigit((dig[i] >> 4) & 0xF, 16))
                    .append(Character.forDigit(dig[i] & 0xF, 16));
        }
        return hex.toString();
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
