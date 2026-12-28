package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.select.Stage1Selector;
import dev.axiom.store.AxiomBinaryStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Soundness, precision, and portability tests for per-task runtime environment fingerprinting
 * ({@code TASK:} atoms), generated {@code resValue} XML hashing, and {@code pluginManagement}
 * included-build detection.
 */
class TaskEnvironmentsTest {

    @TempDir
    Path tmp;

    @Test
    void promotionRequiresEachFlavorAndRetainsSkippedTaskBindings() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/FlavorTest", "t1");
        Path other = writeClass(repo, "other/build/classes/kotlin/test", "com/ex/OtherTest", "t1");
        Path manifest = tmp.resolve("manifest");
        writeManifest(manifest, List.of(
                row(":app", "testFree", repo.resolve("app"), List.of(classes), List.of(classes)),
                row(":app", "testPaid", repo.resolve("app"), List.of(classes), List.of(classes)),
                row(":other", "test", repo.resolve("other"), List.of(other), List.of(other))));
        Path witnesses = Files.createDirectory(tmp.resolve("witness"));
        String free = """
                {"capture_v":5,"test":"com.ex.FlavorTest#t1","task_dir":"%s","task_name":"testFree","passed":true,"sealed":true,"atoms":["H:com/ex/FlavorTest"]}
                """.formatted(repo.resolve("app"));
        String both = free + free.replace("testFree", "testPaid");
        Path file = Files.writeString(witnesses.resolve("all.jsonl"),
                both + witness("com.ex.OtherTest#t1", List.of("H:com/ex/OtherTest")));
        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnesses, golden, "android", null, true, manifest);
        Path out = tmp.resolve("next");
        String[] args = {"promote", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(), "--target", "android", "--witness-dir", witnesses.toString(),
                "--inventory", Files.writeString(tmp.resolve("ids"), "com.ex.FlavorTest#t1\ncom.ex.OtherTest#t1").toString(),
                "--results-revision", Files.writeString(tmp.resolve("revision"), "head").toString(),
                "--target-revision", "head", "--out", out.toString(), "--build-status",
                Files.writeString(tmp.resolve("status"), "axiom-build-status 1\noutcome=success\nfinishedAtMs=" + System.currentTimeMillis()).toString()};
        Files.delete(file);
        writeFlavorCapture(witnesses, repo.resolve("app"), "testFree", free);
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        writeFlavorCapture(witnesses, repo.resolve("app"), "testPaid", free.replace("testFree", "testPaid"));
        assertEquals(0, AxiomMain.runCli(args));
        assertTrue(AxiomMain.computeSelection(repo, out.resolve("golden.axb"), "android",
                AxiomRunner.readManifest(manifest)).toRun().isEmpty());
    }

    private static void writeFlavorCapture(Path witnesses, Path module, String task, String json) throws IOException {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        java.util.function.Function<String, String> encode = value ->
                encoder.encodeToString(value.getBytes(StandardCharsets.UTF_8));
        Path file = Files.writeString(witnesses.resolve(task + ".jsonl"), json);
        Files.writeString(Path.of(file + ".expected"), "EXPECTED\t" + encode.apply(module + "\n" + task));
        Files.writeString(Path.of(file + ".gradle"), "AXIOM1\t" + encode.apply(module.toString()) + "\t"
                + encode.apply(task) + "\nSUCCESS\t" + encode.apply("com.ex.FlavorTest#t1") + "\nEND\t1\n");
    }

    @Test
    void removingRJarFromOneModuleSelectsOnlyThatModuleNotUnaffectedOnes() throws Exception {
        // Exact shape of the Element X round-3 miss (a1f73b0f61a1):
        // androidResources.enable turned off for :appnav (which has tests, no res/), removing R.jar
        // from :appnav's test classpath while :ui-strings and :other keep theirs.
        Path repo = tmp.resolve("repo");
        Path appnavClasses = writeClass(repo, "appnav/build/classes/kotlin/test", "com/ex/AppnavTest", "t1");
        Path otherClasses = writeClass(repo, "other/build/classes/kotlin/test", "com/ex/OtherTest", "t1");
        Path appnavRJar = writeJar(
                repo.resolve("appnav/build/intermediates/compile_and_runtime_r_class_jar/debugUnitTest/generateDebugUnitTestStubRFile/R.jar"),
                Map.of("com/ex/strings/R$string.class", new byte[] {1, 2, 3}));
        Path otherRJar = writeJar(
                repo.resolve("other/build/intermediates/compile_and_runtime_r_class_jar/debugUnitTest/generateDebugUnitTestStubRFile/R.jar"),
                Map.of("com/ex/strings/R$string.class", new byte[] {1, 2, 3}));
        Path extJar = writeJar(tmp.resolve("cache/dep-1.0.jar"), Map.of("dep/Lib.class", new byte[] {9, 9}));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":appnav", "testDebugUnitTest", repo.resolve("appnav"), List.of(appnavClasses, appnavRJar, extJar), List.of(appnavClasses)),
                row(":other", "testDebugUnitTest", repo.resolve("other"), List.of(otherClasses, otherRJar, extJar), List.of(otherClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("all.jsonl"),
                witness("com.ex.AppnavTest#t1", List.of("H:com/ex/AppnavTest", "M:com/ex/AppnavTest#t1()V", "R:android:string:left_room"))
                        + witness("com.ex.OtherTest#t1", List.of("H:com/ex/OtherTest", "M:com/ex/OtherTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        Path goldenBin = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomBinaryStore.writeBinary(goldenBin, AxiomMain.readGolden(golden));

        // Unchanged PR: both tests skipped (for both .axg and packed .axb)
        AxiomMain.SelectionResult clean = AxiomMain.computeSelection(
                repo, goldenBin, "android", AxiomRunner.readManifest(manifest));
        assertTrue(clean.toRun().isEmpty(), "unchanged build must select nothing: " + clean.toRun());
        assertEquals(Set.of("com.ex.AppnavTest#t1", "com.ex.OtherTest#t1"), clean.toSkip());

        // Mutant removes R.jar from :appnav's test classpath only
        Path prManifest = tmp.resolve("pr-classpaths.tsv");
        writeManifest(prManifest, List.of(
                row(":appnav", "testDebugUnitTest", repo.resolve("appnav"), List.of(appnavClasses, extJar), List.of(appnavClasses)),
                row(":other", "testDebugUnitTest", repo.resolve("other"), List.of(otherClasses, otherRJar, extJar), List.of(otherClasses))));

        AxiomMain.SelectionResult res = AxiomMain.computeSelection(
                repo, goldenBin, "android", AxiomRunner.readManifest(prManifest));
        assertEquals(Set.of("com.ex.AppnavTest#t1"), res.toRun());
        assertEquals(Set.of("com.ex.OtherTest#t1"), res.toSkip());
        assertTrue(res.reasons().get("com.ex.AppnavTest#t1").contains("TASK:appnav:testDebugUnitTest"));
    }

    @Test
    void rJarSchemaChangeSelectsWhileStringValueEditStaysSurgical() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/ResTest", "t1");
        Path rJar = writeJar(
                repo.resolve("app/build/intermediates/compile_and_runtime_r_class_jar/debugUnitTest/R.jar"),
                Map.of(
                        "com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("title", 1)),
                        "com/ex/dep/R$string.class", rClassBytes("com/ex/dep/R$string", Map.of("dep_title", 2))));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, rJar), List.of(classes))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.ResTest#t1", List.of("H:com/ex/ResTest", "M:com/ex/ResTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // 1. Renumbering field IDs inside existing R$string.class (as happens when editing string
        //    values) must NOT change TASK: — fine-grained R:android:* handles string values.
        writeJar(rJar, Map.of(
                "com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("title", 999)),
                "com/ex/dep/R$string.class", rClassBytes("com/ex/dep/R$string", Map.of("dep_title", 888))));
        AxiomMain.SelectionResult afterValueChange = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(afterValueChange.toRun().isEmpty(),
                "renumbering existing R$string.class must not trigger TASK: invalidation");

        // 2. Removing a dependency's R$string.class from R.jar (e.g. dependency disabled resources
        //    or changed namespace) MUST invalidate TASK:.
        writeJar(rJar, Map.of("com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("title", 999))));
        AxiomMain.SelectionResult afterSchemaChange = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.ResTest#t1"), afterSchemaChange.toRun());
    }

    @Test
    void removingSingleFieldFromExistingRClassInvalidatesTaskWhileValueEditStaysSurgical() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/RFieldTest", "t1");
        Path rJar = repo.resolve("app/build/intermediates/compile_and_runtime_r_class_jar/debugUnitTest/R.jar");
        writeJar(rJar, Map.of("com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("a", 1, "b", 2))));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, rJar), List.of(classes))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.RFieldTest#t1", List.of("H:com/ex/RFieldTest", "M:com/ex/RFieldTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Renumbering int IDs of the same fields does NOT change R schema
        writeJar(rJar, Map.of("com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("a", 101, "b", 102))));
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun().isEmpty());

        // Removing a single field from the existing R$string class MUST invalidate TASK:
        writeJar(rJar, Map.of("com/ex/R$string.class", rClassBytes("com/ex/R$string", Map.of("a", 101))));
        assertEquals(Set.of("com.ex.RFieldTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun());
    }

    @Test
    void externalDependencyDropUpgradeReorderAndTransformTimestampStability() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/DepTest", "t1");
        Path jarA = writeJarWithTime(tmp.resolve("cache1/transforms/aaa/transformed/android.jar"),
                Map.of("android/os/Build.class", new byte[] {1, 2, 3}), 1_000_000L);
        Path jarB = writeJar(tmp.resolve("cache1/transforms/bbb/transformed/ui-test-manifest.jar"),
                Map.of("androidx/compose/ui/test/Manifest.class", new byte[] {7, 8}));

        Path manifest = tmp.resolve("golden-cp.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, jarA, jarB), List.of(classes))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.DepTest#t1", List.of("H:com/ex/DepTest", "M:com/ex/DepTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // 1. Re-transformed android.jar at a NEW transform-cache path with a DIFFERENT zip timestamp
        //    but identical entry bytes (as happened on 7cd0bf2e3f24): ZERO spurious selection!
        Path jarARetransformed = writeJarWithTime(tmp.resolve("cache2/transforms/zzz/transformed/android.jar"),
                Map.of("android/os/Build.class", new byte[] {1, 2, 3}), 9_999_999L);
        Path manifestRetransformed = tmp.resolve("retransformed-cp.tsv");
        writeManifest(manifestRetransformed, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, jarARetransformed, jarB), List.of(classes))));
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifestRetransformed))
                .toRun().isEmpty(), "identical re-transformed jar with new path & timestamp must not invalidate");

        // 2. Dropping a dependency (like 4ea94ef50daa dropping compose-ui-test-manifest) MUST select!
        Path manifestDropped = tmp.resolve("dropped-cp.tsv");
        writeManifest(manifestDropped, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, jarARetransformed), List.of(classes))));
        assertEquals(Set.of("com.ex.DepTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifestDropped)).toRun());

        // 3. Reordering classpath entries (shadowing) MUST select!
        Path manifestReordered = tmp.resolve("reordered-cp.tsv");
        writeManifest(manifestReordered, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, jarB, jarARetransformed), List.of(classes))));
        assertEquals(Set.of("com.ex.DepTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifestReordered)).toRun());

        // 4. Changing transformed android.jar bytes (e.g. flipping isReturnDefaultValues) MUST select!
        Path jarAModified = writeJar(tmp.resolve("cache2/transforms/yyy/transformed/android.jar"),
                Map.of("android/os/Build.class", new byte[] {1, 2, 99}));
        Path manifestModified = tmp.resolve("modified-cp.tsv");
        writeManifest(manifestModified, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, jarAModified, jarB), List.of(classes))));
        assertEquals(Set.of("com.ex.DepTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifestModified)).toRun());
    }

    @Test
    void launchConfigAndUnitTestConfigChangesSelectWhileCrossMachineCheckoutStaysPortable() throws Exception {
        // Golden captured on runner A
        Path repoA = tmp.resolve("runner-a/repo");
        Path classesA = writeClass(repoA, "app/build/classes/kotlin/test", "com/ex/CfgTest", "t1");
        Path utCfgA = repoA.resolve("app/build/intermediates/unit_test_config_directory/debugUnitTest/out");
        Files.createDirectories(utCfgA.resolve("com/android/tools"));
        Path mergedManifestA = repoA.resolve("app/build/intermediates/packaged_manifests/debugUnitTest/AndroidManifest.xml");
        Files.createDirectories(mergedManifestA.getParent());
        Files.writeString(mergedManifestA, "<manifest package=\"com.ex\"><uses-sdk android:minSdkVersion=\"24\"/></manifest>");
        Files.writeString(utCfgA.resolve("com/android/tools/test_config.properties"),
                "#Generated\nandroid_custom_package=com.ex\nandroid_merged_manifest=build/intermediates/packaged_manifests/debugUnitTest/AndroidManifest.xml\n");
        Path jdkA = createFakeJdk(tmp.resolve("jdks-a/temurin-21"), "21.0.6", "Eclipse Adoptium");
        Path agentJarA = writeJar(tmp.resolve("agents-a/mockito-agent.jar"), Map.of("agent/Premain.class", new byte[] {42}));

        AxiomRunner.Launch launchA = new AxiomRunner.Launch(
                repoA.resolve("app"),
                jdkA.toString(),
                List.of("-ea", "-javaagent:" + agentJarA + "=opt=" + repoA + "/app"),
                List.of(classesA),
                0L,
                repoA.resolve("app/build/tmp/test"),
                List.of("**/screenshot/**"),
                Map.of(),
                "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework");
        Path manifestA = tmp.resolve("manifest-a.tsv");
        writeManifest(manifestA, List.of(
                row(":app", "testDebugUnitTest", repoA.resolve("app"), List.of(classesA, utCfgA),
                        Map.of("app.root", repoA + "/app", "flag", "on"), "2g", launchA)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.CfgTest#t1", List.of("H:com/ex/CfgTest", "M:com/ex/CfgTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repoA, witnessDir, golden, "android", null, true, manifestA);

        // PR built on runner B with different repo checkout path, different JDK install path (same version),
        // and different agent jar path (same bytes): MUST NOT spuriously invalidate!
        Path repoB = tmp.resolve("runner-b/checkout");
        Path classesB = writeClass(repoB, "app/build/classes/kotlin/test", "com/ex/CfgTest", "t1");
        Path utCfgB = repoB.resolve("app/build/intermediates/unit_test_config_directory/debugUnitTest/out");
        Files.createDirectories(utCfgB.resolve("com/android/tools"));
        Path mergedManifestB = repoB.resolve("app/build/intermediates/packaged_manifests/debugUnitTest/AndroidManifest.xml");
        Files.createDirectories(mergedManifestB.getParent());
        Files.writeString(mergedManifestB, "<manifest package=\"com.ex\"><uses-sdk android:minSdkVersion=\"24\"/></manifest>");
        Files.writeString(utCfgB.resolve("com/android/tools/test_config.properties"),
                "#Generated at different timestamp\nandroid_custom_package=com.ex\nandroid_merged_manifest=build/intermediates/packaged_manifests/debugUnitTest/AndroidManifest.xml\n");
        Path jdkB = createFakeJdk(tmp.resolve("jdks-b/other-path-21"), "21.0.6", "Eclipse Adoptium");
        Path agentJarB = writeJar(tmp.resolve("agents-b/mockito-agent.jar"), Map.of("agent/Premain.class", new byte[] {42}));

        AxiomRunner.Launch launchB = new AxiomRunner.Launch(
                repoB.resolve("app"),
                jdkB.toString(),
                List.of("-ea", "-javaagent:" + agentJarB + "=opt=" + repoB + "/app"),
                List.of(classesB),
                0L,
                repoB.resolve("app/build/tmp/test"),
                List.of("**/screenshot/**"),
                Map.of(),
                "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework");
        Path manifestB = tmp.resolve("manifest-b.tsv");
        writeManifest(manifestB, List.of(
                row(":app", "testDebugUnitTest", repoB.resolve("app"), List.of(classesB, utCfgB),
                        Map.of("app.root", repoB + "/app", "flag", "on"), "2g", launchB)));

        assertTrue(AxiomMain.computeSelection(repoB, golden, "android", AxiomRunner.readManifest(manifestB)).toRun().isEmpty(),
                "portable cross-runner checkout with identical config must select nothing");

        // Now mutate each launch / config dimension one by one and verify every one selects the test:
        // 1. System property value changed
        writeManifest(manifestB, List.of(
                row(":app", "testDebugUnitTest", repoB.resolve("app"), List.of(classesB, utCfgB),
                        Map.of("app.root", repoB + "/app", "flag", "off"), "2g", launchB)));
        assertEquals(Set.of("com.ex.CfgTest#t1"),
                AxiomMain.computeSelection(repoB, golden, "android", AxiomRunner.readManifest(manifestB)).toRun());

        // 2. JDK version upgraded (21.0.6 -> 21.0.7)
        Path jdkB2 = createFakeJdk(tmp.resolve("jdks-b/jdk-21.0.7"), "21.0.7", "Eclipse Adoptium");
        AxiomRunner.Launch launchJdk = new AxiomRunner.Launch(
                launchB.workingDir(), jdkB2.toString(), launchB.jvmArgs(), launchB.testClassesDirs(),
                launchB.forkEvery(), launchB.tmpDir(), launchB.excludes(), launchB.otherTaskExcludes(), launchB.testFramework());
        writeManifest(manifestB, List.of(
                row(":app", "testDebugUnitTest", repoB.resolve("app"), List.of(classesB, utCfgB),
                        Map.of("app.root", repoB + "/app", "flag", "on"), "2g", launchJdk)));
        assertEquals(Set.of("com.ex.CfgTest#t1"),
                AxiomMain.computeSelection(repoB, golden, "android", AxiomRunner.readManifest(manifestB)).toRun());

        // 3. Test framework switched (JUnitPlatform -> JUnit4)
        AxiomRunner.Launch launchFw = new AxiomRunner.Launch(
                launchB.workingDir(), launchB.javaExecutable(), launchB.jvmArgs(), launchB.testClassesDirs(),
                launchB.forkEvery(), launchB.tmpDir(), launchB.excludes(), launchB.otherTaskExcludes(),
                "org.gradle.api.internal.tasks.testing.junit.JUnitTestFramework");
        writeManifest(manifestB, List.of(
                row(":app", "testDebugUnitTest", repoB.resolve("app"), List.of(classesB, utCfgB),
                        Map.of("app.root", repoB + "/app", "flag", "on"), "2g", launchFw)));
        assertEquals(Set.of("com.ex.CfgTest#t1"),
                AxiomMain.computeSelection(repoB, golden, "android", AxiomRunner.readManifest(manifestB)).toRun());

        // 4. Merged AndroidManifest.xml changed (e.g. minSdk bumped in CommonExtension.kt)
        writeManifest(manifestB, List.of(
                row(":app", "testDebugUnitTest", repoB.resolve("app"), List.of(classesB, utCfgB),
                        Map.of("app.root", repoB + "/app", "flag", "on"), "2g", launchB)));
        Files.writeString(mergedManifestB, "<manifest package=\"com.ex\"><uses-sdk android:minSdkVersion=\"26\"/></manifest>");
        assertEquals(Set.of("com.ex.CfgTest#t1"),
                AxiomMain.computeSelection(repoB, golden, "android", AxiomRunner.readManifest(manifestB)).toRun());
    }

    @Test
    void optionsInAFileCountLikeTheOtherJvmArgumentsOfTheTask() throws Exception {
        Path repo = tmp.resolve("runner-a/repo");
        Path manifest = argFileRepo(repo);
        Path golden = tmp.resolve("golden.axg");
        Path witnesses = Files.createDirectories(tmp.resolve("witness"));
        Files.writeString(witnesses.resolve("all.jsonl"),
                witness("com.ex.PriceListTest#t1", List.of("H:com/ex/PriceListTest"))
                        + witness("com.ex.OtherTest#t1", List.of("H:com/ex/OtherTest")));
        AxiomMain.runSnapshot(repo, witnesses, golden, "android", null, true, manifest);
        assertEquals(Set.of(), selected(repo, golden, manifest), "nothing changed");
        Path elsewhere = tmp.resolve("runner-b/checkout");
        assertEquals(Set.of(), selected(elsewhere, golden, argFileRepo(elsewhere)), "another checkout of the same files");

        // Every edit is made to the files of the first snapshot, and undone before the next
        Set<String> affected = Set.of("com.ex.PriceListTest#t1");
        Path app = repo.resolve("app");
        Path options = app.resolve("test-jvm.args");
        String text = Files.readString(options);
        Files.writeString(options, "# reworded\n\n" + text.replace("# prices\n", ""));
        assertEquals(Set.of(), selected(repo, golden, manifest), "comments and blank lines are no options");
        Files.writeString(options, text.replace("winter", "summer"));
        assertEquals(affected, selected(repo, golden, manifest), "an option in the file changed");
        Files.delete(options);
        assertEquals(affected, selected(repo, golden, manifest), "the file is gone");
        Files.writeString(options, text);

        Path agent = app.resolve("agents/prices.jar");
        byte[] jar = Files.readAllBytes(agent);
        writeJar(agent, Map.of("agent/Premain.class", new byte[] {43}));
        assertEquals(affected, selected(repo, golden, manifest), "the agent that the file names changed");
        Files.write(agent, jar);

        // Only the JVM reads this one, by rules of its own: any edit counts
        Path vmOptions = app.resolve("vm.options");
        Files.writeString(vmOptions, "-Dprice.color=#eee");
        assertEquals(affected, selected(repo, golden, manifest), "the -XX:VMOptionsFile changed");
        Files.writeString(vmOptions, "-Dprice.color=#fff");

        // Two files that are not UTF-8 look the same once decoded
        Path latin = app.resolve("latin1.args");
        Files.write(latin, "-Dprice.city=Z\u00f6rich".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(affected, selected(repo, golden, manifest), "a file in another encoding changed");
        Files.write(latin, "-Dprice.city=Z\u00fcrich".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(Set.of(), selected(repo, golden, manifest), "everything is as it was");
    }

    /** Two test tasks, one of them with files of JVM options; returns the manifest. */
    private Path argFileRepo(Path repo) throws Exception {
        Path app = Files.createDirectories(repo.resolve("app"));
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/PriceListTest", "t1");
        Path other = writeClass(repo, "other/build/classes/kotlin/test", "com/ex/OtherTest", "t1");
        writeJar(app.resolve("agents/prices.jar"), Map.of("agent/Premain.class", new byte[] {42}));
        Files.writeString(app.resolve("test-jvm.args"),
                "# prices\n-Dprice.list=\"winter sale\" -Dprice.dir=" + app + "\n-javaagent:agents/prices.jar=all\n");
        Files.writeString(app.resolve("vm.options"), "-Dprice.color=#fff");
        Files.write(app.resolve("latin1.args"), "-Dprice.city=Z\u00fcrich".getBytes(StandardCharsets.ISO_8859_1));
        AxiomRunner.Launch launch = new AxiomRunner.Launch(app, null,
                List.of("-ea", "@test-jvm.args", "@latin1.args", "-XX:VMOptionsFile=vm.options"), List.of(classes), 0L, null);
        Path manifest = repo.resolveSibling("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "test", app, List.of(classes), Map.of(), "2g", launch),
                row(":other", "test", repo.resolve("other"), List.of(other), List.of(other))));
        return manifest;
    }

    private static Set<String> selected(Path repo, Path golden, Path manifest) throws Exception {
        return AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun();
    }

    @Test
    void internalModuleJarMethodEditStaysSurgicalWhileVendorOrAsmJarEditSelects() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreMain = writeClassWithReturn(repo, "core/build/classes/kotlin/main", "com/ex/CoreUtil", "used", 1, "unused", 1);
        Path appTest = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/AppTest", "t1");
        // Standard module runtime jar containing CoreUtil.class (which is already tracked by loose .class atoms)
        byte[] coreClassBytes = Files.readAllBytes(coreMain.resolve("com/ex/CoreUtil.class"));
        Path coreRuntimeJar = writeJar(
                repo.resolve("core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar"),
                Map.of("com/ex/CoreUtil.class", coreClassBytes, "META-INF/core.kotlin_module", new byte[] {1}));
        // Checked-in vendor jar inside repo (NOT under build/)
        Path vendorJar = writeJar(repo.resolve("app/libs/vendor.jar"), Map.of("vendor/Sdk.class", new byte[] {5, 6}));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTest, coreRuntimeJar, vendorJar), List.of(appTest))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        // AppTest#t1 calls CoreUtil#used, NOT CoreUtil#unused
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.AppTest#t1",
                        List.of("H:com/ex/AppTest", "M:com/ex/AppTest#t1()V", "H:com/ex/CoreUtil", "M:com/ex/CoreUtil#used()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // 1. Edit ONLY CoreUtil#unused (and rebuild core runtime jar): AppTest#t1 MUST stay SKIPPED!
        writeClassWithReturn(repo, "core/build/classes/kotlin/main", "com/ex/CoreUtil", "used", 1, "unused", 2);
        byte[] updatedCoreBytes = Files.readAllBytes(coreMain.resolve("com/ex/CoreUtil.class"));
        writeJar(coreRuntimeJar,
                Map.of("com/ex/CoreUtil.class", updatedCoreBytes, "META-INF/core.kotlin_module", new byte[] {2}));
        AxiomMain.SelectionResult afterUnusedEdit = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(afterUnusedEdit.toRun().isEmpty(),
                "editing an uncalled method in a dependency module jar must stay surgical: " + afterUnusedEdit.reasons());

        // 2. Edit checked-in vendor.jar: MUST select AppTest#t1!
        writeJar(vendorJar, Map.of("vendor/Sdk.class", new byte[] {5, 99}));
        AxiomMain.SelectionResult afterVendorEdit = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.AppTest#t1"), afterVendorEdit.toRun());
    }

    @Test
    void failClosedWhenSelectOmitsManifestOrWitnessMissingFromSnapshotManifest() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/FailClosedTest", "t1");
        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), List.of(classes))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("all.jsonl"),
                witness("com.ex.FailClosedTest#t1", List.of("H:com/ex/FailClosedTest", "M:com/ex/FailClosedTest#t1()V"))
                        + witness("com.ex.OrphanTest#t1", List.of("H:com/ex/OrphanTest", "M:com/ex/OrphanTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        Path unsealedOut = tmp.resolve("unsealed.tsv");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", unsealedOut, true, manifest);

        // 1. OrphanTest is in no row of the snapshot manifest -> marked UNSEALED (fail-closed!)
        AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
        assertTrue(store.tests().get("com.ex.FailClosedTest#t1").sealed());
        assertFalse(store.tests().get("com.ex.OrphanTest#t1").sealed(), "test missing from snapshot manifest must be unsealed");
        assertTrue(Files.readString(unsealedOut).contains("TASK_ENV_MISSING"));

        // 2. Calling select WITHOUT --manifest on a golden store that has TASK: atoms MUST fail closed!
        AxiomMain.SelectionResult noManifest = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(noManifest.toRun().contains("com.ex.FailClosedTest#t1"),
                "omitting --manifest when golden has TASK: atoms must select the test");
        assertTrue(noManifest.toSkip().isEmpty());
    }

    @Test
    void exactTaskMetadataDisambiguatesMultiFlavorTests() throws Exception {
        Path repo = tmp.resolve("repo");
        Path gplayClasses = writeClass(repo, "app/build/classes/kotlin/gplayTest", "com/ex/FlavorTest", "t1");
        Path fdroidClasses = writeClass(repo, "app/build/classes/kotlin/fdroidTest", "com/ex/FlavorTest", "t1");
        Path depGplay = writeJar(tmp.resolve("cache/gplay-1.0.jar"), Map.of("g/A.class", new byte[] {1}));
        Path depFdroid = writeJar(tmp.resolve("cache/fdroid-1.0.jar"), Map.of("f/A.class", new byte[] {2}));

        // Golden captured with only testGplayDebugUnitTest in manifest + witness
        Path gplayOnlyManifest = tmp.resolve("gplay-classpaths.tsv");
        writeManifest(gplayOnlyManifest, List.of(
                row(":app", "testGplayDebugUnitTest", repo.resolve("app"), List.of(gplayClasses, depGplay), List.of(gplayClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("gplay.jsonl"),
                "{\"test\":\"com.ex.FlavorTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testGplayDebugUnitTest\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/FlavorTest\",\"M:com/ex/FlavorTest#t1()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, gplayOnlyManifest);

        // Unchanged gplay manifest: skipped
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(gplayOnlyManifest)).toRun().isEmpty());

        // Adding a second task (testFdroidDebugUnitTest) running the existing test class MUST schedule it
        Path bothManifest = tmp.resolve("both-classpaths.tsv");
        writeManifest(bothManifest, List.of(
                row(":app", "testGplayDebugUnitTest", repo.resolve("app"), List.of(gplayClasses, depGplay), List.of(gplayClasses)),
                row(":app", "testFdroidDebugUnitTest", repo.resolve("app"), List.of(fdroidClasses, depFdroid), List.of(fdroidClasses))));
        AxiomMain.SelectionResult addedTask = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(bothManifest));
        assertEquals(Set.of("com.ex.FlavorTest#t1"), addedTask.toRun(),
                "existing test acquiring a second task must be scheduled");

        // Mutating gplay's dependency selects it under gplay manifest
        writeJar(depGplay, Map.of("g/A.class", new byte[] {99}));
        assertEquals(Set.of("com.ex.FlavorTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(gplayOnlyManifest)).toRun());
    }

    @Test
    void emptyWitnessWithMatchingTaskRemainsUnsealedAndAlwaysRuns() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/EmptyTest", "t1");
        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), List.of(classes))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"), witness("com.ex.EmptyTest#t1", List.of()));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
        assertFalse(store.tests().get("com.ex.EmptyTest#t1").sealed(),
                "attaching TASK: must not defeat the empty-witness safeguard");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.EmptyTest#t1"), sel.toRun());
    }

    @Test
    void previouslyExcludedTestBecomingRunnableIsSelected() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/kotlin/test", "com/ex/slow/SlowTest", "runs");
        writeTestAnnotatedClass(repo, "app/build/classes/kotlin/test", "com/ex/FastTest", "runs");

        // Baseline: SlowTest is excluded by test task excludes -> only FastTest has a witness
        AxiomRunner.Launch baselineLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of("**/slow/**"), Map.of(), null);
        Path baseManifest = tmp.resolve("base-cp.tsv");
        writeManifest(baseManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", baselineLaunch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.FastTest#runs", List.of("H:com/ex/FastTest", "M:com/ex/FastTest#runs()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, baseManifest);

        // Unchanged: SlowTest is excluded, FastTest is skipped
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(baseManifest)).toRun().isEmpty());

        // PR removes **/slow/** exclude: SlowTest#runs MUST now be selected even though TDECL: existed at baseline!
        AxiomRunner.Launch prLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of(), Map.of(), null);
        Path prManifest = tmp.resolve("pr-cp.tsv");
        writeManifest(prManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", prLaunch)));

        AxiomMain.SelectionResult res = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(prManifest));
        assertTrue(res.toRun().contains("com.ex.slow.SlowTest#runs"),
                "previously excluded test becoming runnable must be selected: " + res.toRun());
    }

    @Test
    void packagedClassRemovedOrReplacedInModuleJarSelectsEvenWhenLooseClassUnchanged() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreMain = writeClassWithReturn(repo, "core/build/classes/kotlin/main", "com/ex/Required", "a", 1, "b", 1);
        Path appTest = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/PkgTest", "t1");
        byte[] requiredBytes = Files.readAllBytes(coreMain.resolve("com/ex/Required.class"));
        Path coreJar = writeJar(
                repo.resolve("core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar"),
                Map.of("com/ex/Required.class", requiredBytes));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(appTest, coreJar), List.of(appTest))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.PkgTest#t1", List.of("H:com/ex/PkgTest", "M:com/ex/PkgTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun().isEmpty());

        // 1. Packaging rule drops Required.class from coreJar while loose Required.class stays untouched
        writeJar(coreJar, Map.of());
        assertEquals(Set.of("com.ex.PkgTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun(),
                "removing packaged class from module jar must select");

        // 2. Transform replaces Required.class inside coreJar with different bytes while loose class stays untouched
        writeJar(coreJar, Map.of("com/ex/Required.class", new byte[] {0x01, 0x02, 0x03}));
        assertEquals(Set.of("com.ex.PkgTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun(),
                "replacing packaged class with non-matching bytes must select");
    }

    @Test
    void generatedBoolResourceAndPackagedResourceApkInvalidateAppropriately() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/ResUnitTest", "robo", "plain");
        Path resValXml = repo.resolve("app/build/generated/res/resValues/debug/values/gradleResValues.xml");
        Files.createDirectories(resValXml.getParent());
        Files.writeString(resValXml, "<resources><bool name=\"flag_x\">true</bool></resources>");

        Path utCfg = repo.resolve("app/build/intermediates/unit_test_config_directory/debugUnitTest/out");
        Files.createDirectories(utCfg.resolve("com/android/tools"));
        Path resApk = writeJar(repo.resolve("app/build/intermediates/apk_for_local_test/debugUnitTest/apk-for-local-test.ap_"),
                Map.of("resources.arsc", new byte[] {1, 2, 3}));
        Files.writeString(utCfg.resolve("com/android/tools/test_config.properties"),
                "android_resource_apk=build/intermediates/apk_for_local_test/debugUnitTest/apk-for-local-test.ap_\n");

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, utCfg), List.of(classes))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.ResUnitTest#robo", List.of("H:com/ex/ResUnitTest", "M:com/ex/ResUnitTest#robo()V", "ENV:robolectric"))
                        + witness("com.ex.ResUnitTest#plain", List.of("H:com/ex/ResUnitTest", "M:com/ex/ResUnitTest#plain()V", "R:android:bool:flag_x")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun().isEmpty());

        // 1. Changing android_resource_apk selects Robolectric test via TASK_RES: while keeping plain test skipped
        writeJar(resApk, Map.of("resources.arsc", new byte[] {1, 2, 99}));
        AxiomMain.SelectionResult afterApk = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.ResUnitTest#robo"), afterApk.toRun());
        assertEquals(Set.of("com.ex.ResUnitTest#plain"), afterApk.toSkip());

        // 2. Changing generated <bool name="flag_x"> selects plain test via R:android:bool:flag_x
        writeJar(resApk, Map.of("resources.arsc", new byte[] {1, 2, 3}));
        Files.writeString(resValXml, "<resources><bool name=\"flag_x\">false</bool></resources>");
        AxiomMain.SelectionResult afterBool = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.ResUnitTest#plain"), afterBool.toRun());
    }

    @Test
    void mixedTaggedAndUntaggedWitnessesUnionFallbackAndVerifyRefusesMissingManifest() throws Exception {
        Path repo = tmp.resolve("repo");
        Path gplayClasses = writeClass(repo, "app/build/classes/kotlin/gplayTest", "com/ex/MixTest", "t1");
        Path fdroidClasses = writeClass(repo, "app/build/classes/kotlin/fdroidTest", "com/ex/MixTest", "t1");
        Path depFdroid = writeJar(tmp.resolve("cache/fdroid.jar"), Map.of("f/A.class", new byte[] {1}));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testGplayDebugUnitTest", repo.resolve("app"), List.of(gplayClasses), List.of(gplayClasses)),
                row(":app", "testFdroidDebugUnitTest", repo.resolve("app"), List.of(fdroidClasses, depFdroid), List.of(fdroidClasses))));

        // One tagged witness (gplay) + one untagged witness for the same test id
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("gplay.jsonl"),
                "{\"test\":\"com.ex.MixTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testGplayDebugUnitTest\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/MixTest\",\"M:com/ex/MixTest#t1()V\"]}\n");
        Files.writeString(witnessDir.resolve("legacy.jsonl"),
                witness("com.ex.MixTest#t1", List.of("H:com/ex/MixTest", "M:com/ex/MixTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Because one contributing record lacked task attribution, fdroid fallback MUST also be attached
        writeJar(depFdroid, Map.of("f/A.class", new byte[] {99}));
        assertEquals(Set.of("com.ex.MixTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun());

        // axiom verify MUST refuse (exit 1) when --manifest is missing for a task-aware golden
        int rcNoManifest = AxiomMain.runCli(
                "verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--actual-witness-dir", witnessDir.toString(), "--target", "android");
        assertEquals(1, rcNoManifest, "verify without --manifest on a task-aware golden must fail closed");

        // axiom verify with --manifest and only one flavor in actual witnesses must flag missing flavor (exit 1)
        writeJar(depFdroid, Map.of("f/A.class", new byte[] {1}));
        Path oneFlavorDir = tmp.resolve("actual-one-flavor");
        Files.createDirectories(oneFlavorDir);
        Files.copy(witnessDir.resolve("gplay.jsonl"), oneFlavorDir.resolve("gplay.jsonl"));
        int rcMissingFlavor = AxiomMain.runCli(
                "verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(),
                "--actual-witness-dir", oneFlavorDir.toString(), "--target", "android");
        assertEquals(1, rcMissingFlavor, "verify missing one skipped flavor must fail with exit 1");
    }

    @Test
    void systemPropertyBackslashesAndJunitPlatformPropertiesArePreservedAndTracked() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/PropTest", "t1");
        Path resDir = repo.resolve("app/build/resources/test");
        Files.createDirectories(resDir);
        Path junitProps = resDir.resolve("junit-platform.properties");
        Files.writeString(junitProps, "junit.jupiter.execution.parallel.enabled=false\n");

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L, repo.resolve("app/build/tmp/test"));
        Path manifest1 = tmp.resolve("m1.tsv");
        writeManifest(manifest1, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, resDir),
                        Map.of("regex", "\\d"), "2g", launch)));
        Path manifest2 = tmp.resolve("m2.tsv");
        writeManifest(manifest2, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, resDir),
                        Map.of("regex", "/d"), "2g", launch)));

        Map<String, String> atoms1 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest1), Map.of());
        Map<String, String> atoms2 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest2), Map.of());
        assertFalse(atoms1.equals(atoms2), "system property values \\d and /d must remain distinct");

        Files.writeString(junitProps, "junit.jupiter.execution.parallel.enabled=true\n");
        Map<String, String> atoms3 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest1), Map.of());
        assertFalse(atoms1.equals(atoms3), "editing build/resources/test/junit-platform.properties must change TASK:");
    }

    @Test
    void primitiveArrayAnnotationHashesDeterministicallyAcrossCalls() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of(
                "build/classes/java/test/dev/axiom/fixtures/reconcile/JupiterOutcomesFixture.class"));
        Map<String, String> a = new java.util.TreeMap<>();
        Map<String, String> b = new java.util.TreeMap<>();
        AxiomCanonicalHasher.hashClassBytes(bytes, a);
        AxiomCanonicalHasher.hashClassBytes(bytes, b);
        assertEquals(a, b, "primitive-array annotations like @ValueSource(ints = ...) must hash deterministically");
    }

    @Test
    void removingGradleIncludePatternSelectsNewlyEnabledTest() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/kotlin/test", "com/ex/FastTest", "fast");
        writeTestAnnotatedClass(repo, "app/build/classes/kotlin/test", "com/ex/SlowTest", "slow");

        AxiomRunner.Launch baseLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of(), Map.of(), null,
                List.of("**/FastTest.class"), List.of(), List.of(), List.of(), List.of(), List.of());
        Path baseManifest = tmp.resolve("base.tsv");
        writeManifest(baseManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", baseLaunch)));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.FastTest#fast", List.of("H:com/ex/FastTest", "M:com/ex/FastTest#fast()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, baseManifest);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(baseManifest)).toRun().isEmpty());

        // Remove include=**/FastTest.class -> SlowTest#slow MUST now be selected!
        AxiomRunner.Launch prLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of(), Map.of(), null);
        Path prManifest = tmp.resolve("pr.tsv");
        writeManifest(prManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", prLaunch)));
        AxiomMain.SelectionResult res = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(prManifest));
        assertTrue(res.toRun().contains("com.ex.SlowTest#slow"), "removing include filter must select SlowTest#slow: " + res.toRun());
    }

    @Test
    void inheritedTestsFromAbstractBaseAreDiscoveredAndUnionedWithDirectTests() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeAbstractTestBase(repo, "app/build/classes/kotlin/test", "com/ex/AbstractBaseTest", "inheritedCase");
        writeSubclassTest(repo, "app/build/classes/kotlin/test", "com/ex/sub/OnlyInheritedTest", "com/ex/AbstractBaseTest");
        writeSubclassTest(repo, "app/build/classes/kotlin/test", "com/ex/sub/MixedSubTest", "com/ex/AbstractBaseTest", "directCase");
        writeTestAnnotatedClass(repo, "app/build/classes/kotlin/test", "com/ex/OtherTest", "ok");

        AxiomRunner.Launch baseLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of("**/sub/**"), Map.of(), null);
        Path baseManifest = tmp.resolve("base.tsv");
        writeManifest(baseManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", baseLaunch)));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.OtherTest#ok", List.of("H:com/ex/OtherTest", "M:com/ex/OtherTest#ok()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, baseManifest);

        // Remove **/sub/** exclude -> both inherited-only and direct+inherited tests MUST be selected
        AxiomRunner.Launch prLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of("-ea"), List.of(classes), 0L,
                repo.resolve("app/build/tmp/test"), List.of(), Map.of(), null);
        Path prManifest = tmp.resolve("pr.tsv");
        writeManifest(prManifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), Map.of(), "2g", prLaunch)));
        AxiomMain.SelectionResult res = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(prManifest));
        assertTrue(res.toRun().contains("com.ex.sub.OnlyInheritedTest#inheritedCase"), "inherited test missing: " + res.toRun());
        assertTrue(res.toRun().contains("com.ex.sub.MixedSubTest#directCase"), "direct test missing: " + res.toRun());
        assertTrue(res.toRun().contains("com.ex.sub.MixedSubTest#inheritedCase"), "inherited test on mixed subclass missing: " + res.toRun());
    }

    @Test
    void moduleJarSwitchingBetweenTrackedVariantsAndDuplicateLooseClassRemovalBothSelect() throws Exception {
        Path repo = tmp.resolve("repo");
        Path varADir = writeClassWithReturn(repo, "core/build/classes/kotlin/variantA", "com/ex/Dual", "val", 1, "other", 1);
        Path varBDir = writeClassWithReturn(repo, "core/build/classes/kotlin/variantB", "com/ex/Dual", "val", 2, "other", 2);
        Path appTest = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/DualTest", "t1");
        byte[] bytesA = Files.readAllBytes(varADir.resolve("com/ex/Dual.class"));
        byte[] bytesB = Files.readAllBytes(varBDir.resolve("com/ex/Dual.class"));

        // 1. Module JAR starts with variantA; switching it to tracked variantB MUST select!
        Path coreJar = writeJar(repo.resolve("core/build/libs/core.jar"), Map.of("com/ex/Dual.class", bytesA));
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(appTest, coreJar, varADir), List.of(appTest))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("com.ex.DualTest#t1", List.of("H:com/ex/DualTest", "M:com/ex/DualTest#t1()V")));

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun().isEmpty());

        writeJar(coreJar, Map.of("com/ex/Dual.class", bytesB));
        assertEquals(Set.of("com.ex.DualTest#t1"),
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest)).toRun(),
                "switching module JAR between two tracked variants must invalidate TASK:");

        // 2. Restore JAR, make variantB identical to variantA, then delete Dual.class from varADir (on classpath)
        writeJar(coreJar, Map.of("com/ex/Dual.class", bytesA));
        Files.write(varBDir.resolve("com/ex/Dual.class"), bytesA);
        Path golden2 = tmp.resolve("golden2.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden2, "android", null, true, manifest);
        assertTrue(AxiomMain.computeSelection(repo, golden2, "android", AxiomRunner.readManifest(manifest)).toRun().isEmpty());

        Files.delete(varADir.resolve("com/ex/Dual.class"));
        assertEquals(Set.of("com.ex.DualTest#t1"),
                AxiomMain.computeSelection(repo, golden2, "android", AxiomRunner.readManifest(manifest)).toRun(),
                "removing class from classpath dir while identical copy remains in another variant must select");
    }

    @Test
    void mixedEmptyAndPopulatedWitnessStaysUnsealedAndMalformedJsonUnseals() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/EdgeTest", "mixed", "bad");
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes), List.of(classes))));
        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        // Mixed: one populated execution + one empty execution for the same test id
        Files.writeString(witnessDir.resolve("f1.jsonl"),
                witness("com.ex.EdgeTest#mixed", List.of("H:com/ex/EdgeTest", "M:com/ex/EdgeTest#mixed()V")));
        Files.writeString(witnessDir.resolve("f2.jsonl"),
                witness("com.ex.EdgeTest#mixed", List.of())
                        // Malformed JSON: missing closing ']' before '}'
                        + "{\"test\":\"com.ex.EdgeTest#bad\",\"passed\":true,\"duration_us\":10,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],\"atoms\":[\"H:com/ex/EdgeTest\"}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
        assertFalse(store.tests().get("com.ex.EdgeTest#mixed").sealed(),
                "merging an empty execution with a populated one must stay unsealed");
        assertFalse(store.tests().get("com.ex.EdgeTest#bad").sealed(),
                "malformed JSONL missing ']' before '}' must be unsealed");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("com.ex.EdgeTest#mixed", "com.ex.EdgeTest#bad"), sel.toRun());
    }

    @Test
    void attestationIncludesNewTaskMemberAndVerifyChecksSingleTaskAndUnselectedFailures() throws Exception {
        Path repo = tmp.resolve("repo");
        Path gplayClasses = writeTestAnnotatedClass(repo, "app/build/classes/kotlin/gplayTest", "com/ex/AttTest", "t1");
        Path fdroidClasses = writeTestAnnotatedClass(repo, "app/build/classes/kotlin/fdroidTest", "com/ex/AttTest", "t1");
        Path baseManifest = tmp.resolve("base.tsv");
        writeManifest(baseManifest, List.of(
                row(":app", "testGplayDebugUnitTest", repo.resolve("app"), List.of(gplayClasses), List.of(gplayClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        String gplayRecord = "{\"test\":\"com.ex.AttTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                + "\",\"task_name\":\"testGplayDebugUnitTest\",\"passed\":true,\"duration_us\":10,"
                + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                + "\"atoms\":[\"H:com/ex/AttTest\",\"M:com/ex/AttTest#t1()V\"]}\n";
        Files.writeString(witnessDir.resolve("gplay.jsonl"), gplayRecord);

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, baseManifest);

        // 1. PR adds second task testFdroidDebugUnitTest, but actual witnesses only have gplay pass (no fdroid pass)
        Path prManifest = tmp.resolve("pr.tsv");
        writeManifest(prManifest, List.of(
                row(":app", "testGplayDebugUnitTest", repo.resolve("app"), List.of(gplayClasses), List.of(gplayClasses)),
                row(":app", "testFdroidDebugUnitTest", repo.resolve("app"), List.of(fdroidClasses), List.of(fdroidClasses))));
        Path axp = tmp.resolve("pr1.axp");
        dev.axiom.merge.MergeQueueVerifier.PrAttestation att = AxiomMain.runAttest(
                repo, golden, witnessDir, "PR-1", "base", "android", axp, prManifest);
        assertTrue(att.addedOrModifiedTests().contains("com.ex.AttTest#t1"),
                "attestation must include NEW_TASK_MEMBER tests");
        assertFalse(att.passedTests().contains("com.ex.AttTest#t1"),
                "gplay-only pass must not satisfy newly required fdroid task");
        dev.axiom.merge.MergeQueueVerifier.MergeCheckResult mq = dev.axiom.merge.MergeQueueVerifier.verifyBatch(
                AxiomMain.readGolden(golden), Map.of(), List.of(att));
        assertTrue(mq.testsToRunInMergeGroup().contains("com.ex.AttTest#t1"),
                "merge-queue verifier must require rerunning unverified NEW_TASK_MEMBER test");

        // 2. Verify with single-task golden witness MUST reject evidence from the wrong task (fdroid instead of gplay)
        Path wrongTaskDir = tmp.resolve("wrong-task-witness");
        Files.createDirectories(wrongTaskDir);
        Files.writeString(wrongTaskDir.resolve("fdroid.jsonl"),
                "{\"test\":\"com.ex.AttTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testFdroidDebugUnitTest\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/AttTest\",\"M:com/ex/AttTest#t1()V\"]}\n");
        int rcWrongTask = AxiomMain.runCli("verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", baseManifest.toString(), "--actual-witness-dir", wrongTaskDir.toString(), "--target", "android");
        assertEquals(1, rcWrongTask, "single-task golden must not pass verify with another task's witness");

        // 3. Verify MUST fail with exit 2 when an unselected test (absent from golden.tests) fails in actual witnesses
        Path unselectedFailDir = tmp.resolve("unselected-fail");
        Files.createDirectories(unselectedFailDir);
        Files.writeString(unselectedFailDir.resolve("all.jsonl"),
                gplayRecord + "{\"test\":\"com.ex.NewOmittedTest#boom\",\"passed\":false,\"duration_us\":5,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],\"atoms\":[\"H:com/ex/NewOmittedTest\"]}\n");
        int rcUnselectedFail = AxiomMain.runCli("verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", baseManifest.toString(), "--actual-witness-dir", unselectedFailDir.toString(), "--target", "android");
        assertEquals(2, rcUnselectedFail, "failing unselected test in actual witnesses must trigger exit 2 violation");
    }

    @Test
    void manifestCaseInsensitiveAttrsSiblingConfigFilesAndSingleQuotedXmlAllTracked() throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeClass(repo, "app/build/classes/kotlin/test", "com/ex/MiscTest", "t1");
        Path resDir = repo.resolve("app/build/resources/test");
        Files.createDirectories(resDir.resolve("com/android/tools"));
        Files.writeString(resDir.resolve("com/android/tools/test_config.properties"), "android_custom_package=com.ex\n");
        Path siblingProps = resDir.resolve("junit-platform.properties");
        Files.writeString(siblingProps, "k=v1\n");

        Path modJar = writeJar(repo.resolve("core/build/libs/core.jar"),
                Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nclass-path: first.jar\r\n\r\n".getBytes(StandardCharsets.UTF_8)));

        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"), List.of(classes, resDir, modJar), List.of(classes))));
        Map<String, String> t1 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest), Map.of());

        // 1. Lowercase class-path change in MANIFEST.MF MUST change TASK:
        writeJar(modJar,
                Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nclass-path: second.jar\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
        Map<String, String> t2 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest), Map.of());
        assertFalse(t1.equals(t2), "lowercase class-path attribute change in MANIFEST.MF must change TASK:");

        // 2. Sibling junit-platform.properties next to test_config.properties MUST change TASK:
        Files.writeString(siblingProps, "k=v2\n");
        Map<String, String> t3 = TaskEnvironments.compute(repo, AxiomRunner.readManifest(manifest), Map.of());
        assertFalse(t2.equals(t3), "sibling resource file alongside test_config.properties must change TASK:");

        // 3. Single-quoted XML resource attribute MUST hash and detect edits
        Path xml = repo.resolve("app/src/main/res/values/flags.xml");
        Files.createDirectories(xml.getParent());
        Files.writeString(xml, "<resources><bool name='flag'>true</bool></resources>");
        Map<String, String> x1 = AxiomCanonicalHasher.hashRepository(repo, "android");
        assertTrue(x1.containsKey("R:android:bool:flag"));
        Files.writeString(xml, "<resources><bool name='flag'>false</bool></resources>");
        Map<String, String> x2 = AxiomCanonicalHasher.hashRepository(repo, "android");
        assertFalse(x1.get("R:android:bool:flag").equals(x2.get("R:android:bool:flag")));
    }

    @Test
    void generatedResValueXmlUpdatesAndroidResourceAtom() throws Exception {
        Path repo = tmp.resolve("repo");
        Path resValXml = repo.resolve("app/build/generated/res/resValues/debug/values/gradleResValues.xml");
        Files.createDirectories(resValXml.getParent());
        Files.writeString(resValXml, "<resources><string name=\"api_host\">https://v1.example</string></resources>");

        Map<String, String> before = AxiomCanonicalHasher.hashRepository(repo, "android");
        assertTrue(before.containsKey("R:android:string:api_host"),
                "generated resValue XML must produce R:android:string:* atom");

        Files.writeString(resValXml, "<resources><string name=\"api_host\">https://v2.example</string></resources>");
        Map<String, String> after = AxiomCanonicalHasher.hashRepository(repo, "android");
        assertFalse(before.get("R:android:string:api_host").equals(after.get("R:android:string:api_host")));
    }

    @Test
    void stage1ClassifiesPluginManagementIncludeBuildAsGlobalBuildConfig() throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve("plugins/src/main/kotlin/extension"));
        Files.createDirectories(repo.resolve("appnav/src/main/kotlin"));
        Files.writeString(repo.resolve("settings.gradle.kts"),
                "pluginManagement {\n  repositories {\n    includeBuild(\"plugins\")\n    google()\n  }\n}\ninclude(\":appnav\")\n");
        Files.writeString(repo.resolve("plugins/settings.gradle.kts"), "rootProject.name = \"plugins\"\n");
        Files.writeString(repo.resolve("plugins/build.gradle.kts"), "plugins { `kotlin-dsl` }\n");
        Files.writeString(repo.resolve("plugins/src/main/kotlin/extension/CommonExtension.kt"),
                "package extension\nfun configure() { val x = true }\n");
        Files.writeString(repo.resolve("appnav/build.gradle.kts"), "plugins { id(\"my.android\") }\n");

        Stage1Selector.WorkspaceGraph graph = Stage1Selector.parseWorkspace(repo);
        assertTrue(graph.pluginComposites().contains("plugins"),
                "pluginManagement includeBuild(\"plugins\") must be recognized: " + graph.pluginComposites());

        Stage1Selector.Stage1Plan plan = Stage1Selector.plan(
                repo,
                graph,
                null,
                Map.of("plugins/src/main/kotlin/extension/CommonExtension.kt", "- val x = true\n+ val x = false\n"));
        assertEquals(Stage1Selector.ChangeKind.BUILD_CONFIG_GLOBAL, plan.classifications().get(0).kind());
        assertTrue(plan.modulesToCompile().contains(":appnav"),
                "editing a convention plugin must globally invalidate :appnav");
    }

    @Test
    void gradleTestFilterRemovalSelectsNewlyEnabledTest(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/FastTest", "fast");
        writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/SlowTest", "slow");

        AxiomRunner.Launch filteredLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of("*SlowTest*"), "true", List.of(), List.of(), List.of(), List.of());
        Path m1 = tmp.resolve("m1.tsv");
        writeManifest(m1, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", filteredLaunch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.FastTest#fast\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/FastTest\",\"M:com/ex/FastTest#fast()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, m1);

        // Removing filter { excludeTestsMatching("*SlowTest*") } must change TASK: and schedule SlowTest#slow
        AxiomRunner.Launch unfilteredLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "true", List.of(), List.of(), List.of(), List.of());
        Path m2 = tmp.resolve("m2.tsv");
        writeManifest(m2, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", unfilteredLaunch)));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(m2));
        assertTrue(sel.toRun().contains("com.ex.SlowTest#slow"),
                "Removing Gradle TestFilter exclusion must select newly enabled SlowTest#slow: " + sel.toRun());
    }

    @Test
    void sourceLevelTagRemovalOnMethodAndClassSelectsUnwitnessedTest(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/TaggedTest",
                null, "fast", null, "slow", "slow");
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/TaggedClassTest",
                "slow", "clsTest", null, null, null);

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.TaggedTest#fast\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/TaggedTest\",\"M:com/ex/TaggedTest#fast()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Unchanged -> 0 changed atoms, neither unwitnessed slow test selected
        AxiomMain.SelectionResult clean = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(clean.changedAtoms().isEmpty(), "Expected 0 changed atoms: " + clean.changedAtoms());
        assertTrue(clean.toRun().isEmpty());

        // 1. Remove @Tag("slow") from method TaggedTest#slow -> must select TaggedTest#slow
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/TaggedTest",
                null, "fast", null, "slow", null);
        AxiomMain.SelectionResult afterMethodUntag =
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(afterMethodUntag.toRun().contains("com.ex.TaggedTest#slow"),
                "Removing @Tag(\"slow\") from unwitnessed method must schedule it: " + afterMethodUntag.toRun());

        // 2. Restore method tag, remove @Tag("slow") from class TaggedClassTest -> must select TaggedClassTest#clsTest
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/TaggedTest",
                null, "fast", null, "slow", "slow");
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/TaggedClassTest",
                null, "clsTest", null, null, null);
        AxiomMain.SelectionResult afterClassUntag =
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(afterClassUntag.toRun().contains("com.ex.TaggedClassTest#clsTest"),
                "Removing @Tag(\"slow\") from unwitnessed class must schedule its tests: " + afterClassUntag.toRun());
    }

    @Test
    void addingInheritedTestMethodToAbstractBaseSelectsConcreteSubclassMethod(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeAbstractTestBase(repo, "app/build/classes/java/test", "com/ex/AbstractBase", "existingBase");
        writeSubclassTest(repo, "app/build/classes/java/test", "com/ex/ConcreteSub", "com/ex/AbstractBase", "directTest");

        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), List.of(classes))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.ConcreteSub#existingBase\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/ConcreteSub\",\"H:com/ex/AbstractBase\",\"M:com/ex/AbstractBase#existingBase()V\"]}\n"
                        + "{\"test\":\"com.ex.ConcreteSub#directTest\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/ConcreteSub\",\"M:com/ex/ConcreteSub#directTest()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Add a brand-new @Test method to AbstractBase while ConcreteSub itself is unchanged
        writeAbstractTestBase(repo, "app/build/classes/java/test", "com/ex/AbstractBase", "existingBase", "newInherited");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(sel.toRun().contains("com.ex.ConcreteSub#newInherited"),
                "Adding @Test to abstract base must schedule ConcreteSub#newInherited: " + sel.toRun());
    }

    @Test
    void nestedTestClassMembershipTrackedAlongsideAllowedOuterClass(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/OuterTest", "outerTest");
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/OuterTest$Inner",
                null, "nestedTest", "slow", null, null);

        AxiomRunner.Launch taggedLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path m1 = tmp.resolve("m1.tsv");
        writeManifest(m1, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", taggedLaunch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.OuterTest#outerTest\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/OuterTest\",\"M:com/ex/OuterTest#outerTest()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, m1);

        // Remove excludeTags("slow") -> must schedule nested OuterTest$Inner#nestedTest even though OuterTest was allowed
        AxiomRunner.Launch untaggedLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        Path m2 = tmp.resolve("m2.tsv");
        writeManifest(m2, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", untaggedLaunch)));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(m2));
        assertTrue(sel.toRun().contains("com.ex.OuterTest$Inner#nestedTest"),
                "Removing tag exclusion must schedule nested OuterTest$Inner#nestedTest: " + sel.toRun());
    }

    @Test
    void mergeQueueAttestRejectsWrongTaskAndUntaggedEvidence(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/MqTest", "t1");
        Path depA = writeJar(tmp.resolve("dep-a.jar"), Map.of("a/A.class", new byte[] {1}));
        Path depB = writeJar(tmp.resolve("dep-b.jar"), Map.of("b/B.class", new byte[] {1}));

        Path mTwoTasks = tmp.resolve("m-two.tsv");
        writeManifest(mTwoTasks, List.of(
                row(":app", "testA", repo.resolve("app"), List.of(classes, depA), List.of(classes)),
                row(":app", "testB", repo.resolve("app"), List.of(classes, depB), List.of(classes))));

        Path witnessTwo = tmp.resolve("witness-two");
        Files.createDirectories(witnessTwo);
        Files.writeString(witnessTwo.resolve("a.jsonl"),
                "{\"test\":\"com.ex.MqTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testA\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/MqTest\",\"M:com/ex/MqTest#t1()V\"]}\n");
        Files.writeString(witnessTwo.resolve("b.jsonl"),
                "{\"test\":\"com.ex.MqTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testB\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/MqTest\",\"M:com/ex/MqTest#t1()V\"]}\n");

        Path goldenTwo = tmp.resolve("golden-two.axg");
        AxiomMain.runSnapshot(repo, witnessTwo, goldenTwo, "android", null, true, mTwoTasks);

        // Case 1: Change task B's environment, supply ONLY task A's passing witness -> MUST_RUN
        writeJar(depB, Map.of("b/B.class", new byte[] {2}));
        Path onlyTaskA = tmp.resolve("only-task-a");
        Files.createDirectories(onlyTaskA);
        Files.copy(witnessTwo.resolve("a.jsonl"), onlyTaskA.resolve("a.jsonl"));
        dev.axiom.merge.MergeQueueVerifier.PrAttestation att1 = AxiomMain.runAttest(
                repo, goldenTwo, onlyTaskA, "PR-1", "base", "android", tmp.resolve("pr1.axp"), mTwoTasks);
        dev.axiom.merge.MergeQueueVerifier.MergeCheckResult mq1 =
                dev.axiom.merge.MergeQueueVerifier.verifyBatch(AxiomMain.readGolden(goldenTwo), Map.of(), List.of(att1));
        assertFalse(mq1.disjoint(), "Passing only task A cannot prove changed task B");
        assertTrue(mq1.testsToRunInMergeGroup().contains("com.ex.MqTest#t1"));
        assertTrue(mq1.testsReusedFromPrProofs().isEmpty());

        // Case 2: Golden had only task A; PR adds task B, supplies UNTAGGED passing witness -> MUST_RUN
        Path mOneTask = tmp.resolve("m-one.tsv");
        writeManifest(mOneTask, List.of(
                row(":app", "testA", repo.resolve("app"), List.of(classes, depA), List.of(classes))));
        Path goldenOne = tmp.resolve("golden-one.axg");
        AxiomMain.runSnapshot(repo, onlyTaskA, goldenOne, "android", null, true, mOneTask);

        Path untaggedWitness = tmp.resolve("untagged");
        Files.createDirectories(untaggedWitness);
        Files.writeString(untaggedWitness.resolve("u.jsonl"),
                witness("com.ex.MqTest#t1", List.of("H:com/ex/MqTest", "M:com/ex/MqTest#t1()V")));
        dev.axiom.merge.MergeQueueVerifier.PrAttestation att2 = AxiomMain.runAttest(
                repo, goldenOne, untaggedWitness, "PR-2", "base", "android", tmp.resolve("pr2.axp"), mTwoTasks);
        dev.axiom.merge.MergeQueueVerifier.MergeCheckResult mq2 =
                dev.axiom.merge.MergeQueueVerifier.verifyBatch(AxiomMain.readGolden(goldenOne), Map.of(), List.of(att2));
        assertFalse(mq2.disjoint(), "Untagged passing witness cannot prove newly added task B");
        assertTrue(mq2.testsToRunInMergeGroup().contains("com.ex.MqTest#t1"));
        assertTrue(mq2.testsReusedFromPrProofs().isEmpty());
    }

    @Test
    void manifestImplementationVersionChangeInvalidatesModuleJar(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path testClasses = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/VerTest", "t1");
        Path libClasses = writeClass(repo, "lib/build/classes/java/main", "com/ex/Lib", "fn");
        byte[] libBytes = Files.readAllBytes(libClasses.resolve("com/ex/Lib.class"));
        Path libJar = repo.resolve("lib/build/libs/lib.jar");
        writeJar(libJar, Map.of(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nImplementation-Version: 1.0.0\r\n\r\n".getBytes(StandardCharsets.UTF_8),
                "com/ex/Lib.class", libBytes));

        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(testClasses, libJar), List.of(testClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.VerTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/VerTest\",\"M:com/ex/VerTest#t1()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        writeJar(libJar, Map.of(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nImplementation-Version: 2.0.0\r\n\r\n".getBytes(StandardCharsets.UTF_8),
                "com/ex/Lib.class", libBytes));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(sel.toRun().contains("com.ex.VerTest#t1"),
                "Changing Implementation-Version in module JAR manifest must invalidate TASK: and select VerTest#t1");
    }

    @Test
    void strictJsonValidationAndSpacedVerifyAndUntaggedMultiTaskVerify(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/JsonTest", "t1", "broken");
        Path depA = writeJar(tmp.resolve("dep-a.jar"), Map.of("a/A.class", new byte[] {1}));
        Path depB = writeJar(tmp.resolve("dep-b.jar"), Map.of("b/B.class", new byte[] {1}));

        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testA", repo.resolve("app"), List.of(classes, depA), List.of(classes)),
                row(":app", "testB", repo.resolve("app"), List.of(classes, depB), List.of(classes))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.JsonTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testA\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/JsonTest\",\"M:com/ex/JsonTest#t1()V\"]}\n"
                        + "{\"test\":\"com.ex.JsonTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"testB\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/JsonTest\",\"M:com/ex/JsonTest#t1()V\"]}\n"
                        + "{\"test\":\"com.ex.JsonTest#broken\",\"passed\":trueBROKEN,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/JsonTest\",\"M:com/ex/JsonTest#broken()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomMain.GoldenStore g = AxiomMain.readGolden(golden);
        assertFalse(g.tests().get("com.ex.JsonTest#broken").sealed(),
                "Malformed \"passed\":trueBROKEN must NOT be sealed");
        assertFalse(g.tests().get("com.ex.JsonTest#broken").passed(),
                "Malformed \"passed\":trueBROKEN must NOT be treated as passed");

        // 1. Verify with valid JSON containing whitespace after colons hiding an unselected failure -> exit 2
        Path spacedFailDir = tmp.resolve("spaced-fail");
        Files.createDirectories(spacedFailDir);
        Files.writeString(spacedFailDir.resolve("f.jsonl"),
                "{\"test\": \"com.ex.JsonTest#t1\", \"task_dir\": \"" + repo.resolve("app")
                        + "\", \"task_name\": \"testA\", \"passed\": true, \"atoms\": []}\n"
                        + "{\"test\": \"com.ex.JsonTest#t1\", \"task_dir\": \"" + repo.resolve("app")
                        + "\", \"task_name\": \"testB\", \"passed\": true, \"atoms\": []}\n"
                        + "{\"test\": \"com.ex.Unselected#fail\", \"passed\": false, \"atoms\": []}\n");
        int rcSpaced = AxiomMain.runCli("verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(), "--actual-witness-dir", spacedFailDir.toString(), "--target", "android");
        assertEquals(2, rcSpaced, "Whitespace-formatted JSON failure must be caught with exit 2");

        // 2. Verify with entirely untagged passing witnesses against a two-task golden -> exit 1 (missing per-task proof)
        Path untaggedDir = tmp.resolve("untagged-actual");
        Files.createDirectories(untaggedDir);
        Files.writeString(untaggedDir.resolve("u.jsonl"),
                "{\"test\":\"com.ex.JsonTest#t1\",\"passed\":true,\"atoms\":[\"H:com/ex/JsonTest\"]}\n");
        int rcUntagged = AxiomMain.runCli("verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--manifest", manifest.toString(), "--actual-witness-dir", untaggedDir.toString(), "--target", "android");
        assertEquals(1, rcUntagged, "Untagged witnesses must NOT satisfy a two-task golden in verify");
    }

    @Test
    void xmlDomParserSeparatesStringArrayFromStringAndHashesStyleParent(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path valuesXml = repo.resolve("app/src/main/res/values/resources.xml");
        Files.createDirectories(valuesXml.getParent());
        Files.writeString(valuesXml,
                "<resources>\n"
                        + "  <string-array name=\"letters\"><item>a</item><item>b</item></string-array>\n"
                        + "  <string name=\"hello\">world</string>\n"
                        + "  <style name=\"AppTheme\" parent=\"Theme.A\"><item name=\"x\">1</item></style>\n"
                        + "</resources>\n");

        Map<String, String> h1 = AxiomCanonicalHasher.hashRepository(repo, "android");
        assertTrue(h1.containsKey("R:android:array:letters"), "string-array must emit R:android:array:letters: " + h1.keySet());
        assertFalse(h1.containsKey("R:android:string:letters"), "string-array must NOT emit R:android:string:letters");
        assertTrue(h1.containsKey("R:android:string:hello"), "following <string> must not be swallowed: " + h1.keySet());
        assertTrue(h1.containsKey("R:android:style:AppTheme"), "style must emit R:android:style:AppTheme");

        // Changing style parent attribute must change R:android:style:AppTheme hash
        Files.writeString(valuesXml,
                "<resources>\n"
                        + "  <string-array name=\"letters\"><item>a</item><item>b</item></string-array>\n"
                        + "  <string name=\"hello\">world</string>\n"
                        + "  <style name=\"AppTheme\" parent=\"Theme.B\"><item name=\"x\">1</item></style>\n"
                        + "</resources>\n");
        Map<String, String> h2 = AxiomCanonicalHasher.hashRepository(repo, "android");
        org.junit.jupiter.api.Assertions.assertNotEquals(
                h1.get("R:android:style:AppTheme"), h2.get("R:android:style:AppTheme"),
                "Changing <style parent=...> must change R:android:style:AppTheme hash");
        assertEquals(h1.get("R:android:string:hello"), h2.get("R:android:string:hello"));
    }

    @Test
    void nestedTestClassWithDollarExcludeStillTrackedAndSelected(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/OuterTest", "outerTest");
        writeTaggedTestClass(repo, "app/build/classes/java/test", "com/ex/OuterTest$Inner",
                null, "nestedTest", "slow", null, null);

        AxiomRunner.Launch taggedExcludedDollar = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of("**/*$*.class"), Map.of(),
                "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path m1 = tmp.resolve("m1.tsv");
        writeManifest(m1, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", taggedExcludedDollar)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.OuterTest#outerTest\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/OuterTest\",\"M:com/ex/OuterTest#outerTest()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, m1);

        // Removing excludeTags("slow") while keeping exclude '**/*$*.class' must still select OuterTest$Inner#nestedTest
        AxiomRunner.Launch untaggedExcludedDollar = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of("**/*$*.class"), Map.of(),
                "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        Path m2 = tmp.resolve("m2.tsv");
        writeManifest(m2, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", untaggedExcludedDollar)));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(m2));
        assertTrue(sel.toRun().contains("com.ex.OuterTest$Inner#nestedTest"),
                "Nested test discovered via allowed outer class must be selected even with exclude '**/*$*.class': " + sel.toRun());
    }

    @Test
    void anUntracedClassEditRunsOnlyTasksThatCanLoadIt(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        String dir = "app/build/classes/java/main";
        Path main = writeClass(repo, dir, "com/ex/RateTable", "before");
        Path app = writeClass(repo, "app/build/classes/java/test", "com/ex/PriceTest", "price");
        Path other = writeClass(repo, "other/build/classes/java/test", "com/ex/OtherTest", "other");
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "test", repo.resolve("app"), List.of(app, main), List.of(app)),
                row(":other", "test", repo.resolve("other"), List.of(other), List.of(other))));
        Path witnesses = Files.createDirectory(tmp.resolve("witness"));
        String price = "com.ex.PriceTest#price";
        Files.writeString(witnesses.resolve("all.jsonl"), witness(price, List.of("H:com/ex/PriceTest"))
                + witness("com.ex.OtherTest#other", List.of("H:com/ex/OtherTest")));
        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnesses, golden, "android", null, true, manifest);
        var rows = AxiomRunner.readManifest(manifest);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", rows).toRun().isEmpty());
        Path packed = tmp.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));
        writeClass(repo, dir, "com/ex/RateTable", "after");
        for (Path baseline : List.of(golden, packed)) {
            var result = AxiomMain.computeSelection(repo, baseline, "android", rows);
            assertEquals(Set.of(price), result.toRun(), result.reasons().toString());
            assertTrue(result.reasons().get(price).contains("UNTRACED_CLASS:com/ex/RateTable"));
        }
    }

    @Test
    void aPromotionKeepsWhatTheJvmsOfItsCarriedTestsLoaded(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        String mainDir = "app/build/classes/java/main", testDir = "app/build/classes/java/test";
        Path main = writeClass(repo, mainDir, "com/ex/UnusedTable", "before");
        for (String cls : List.of("LoadedTable", "OnceTable", "RateTable")) writeClass(repo, mainDir, "com/ex/" + cls, "before");
        Path test = writeClass(repo, testDir, "com/ex/PriceTest", "price");
        writeClass(repo, testDir, "com/ex/NameTest", "name");
        Path app = repo.resolve("app");
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", app, List.of(test, main), List.of(test))));
        String price = "com.ex.PriceTest#price", name = "com.ex.NameTest#name";
        Path first = Files.createDirectory(tmp.resolve("first"));
        // One JVM ran both. It loaded LoadedTable for no test, and OnceTable only for the test that runs again
        Files.writeString(first.resolve("app.jsonl"),
                inJvm(app, "1", price, "H:com/ex/PriceTest", "H:com/ex/RateTable", "H:com/ex/OnceTable")
                        + inJvm(app, "1", name, "H:com/ex/NameTest"));
        Files.writeString(first.resolve("app.jsonl.loads"),
                loads("1", "PriceTest", "NameTest", "RateTable", "OnceTable", "LoadedTable"));
        Path base = tmp.resolve("base.axg");
        AxiomMain.runSnapshot(repo, first, base, "android", null, true, manifest);
        var rows = AxiomRunner.readManifest(manifest);
        Set<String> both = Set.of(price, name);
        assertEquals(Set.of(), afterEdit(repo, mainDir, "UnusedTable", base, rows));
        assertEquals(both, afterEdit(repo, mainDir, "LoadedTable", base, rows));

        writeClass(repo, mainDir, "com/ex/RateTable", "after");
        assertEquals(Set.of(price), AxiomMain.computeSelection(repo, base, "android", rows).toRun());
        Path fresh = Files.createDirectory(tmp.resolve("fresh"));
        Files.writeString(fresh.resolve("app.jsonl"), inJvm(app, "2", price, "H:com/ex/PriceTest", "H:com/ex/RateTable"));
        Path list = Files.writeString(fresh.resolve("app.jsonl.loads"), loads("2", "PriceTest", "RateTable"));
        // What Gradle's side of a capture leaves
        var b64 = Base64.getUrlEncoder().withoutPadding();
        String dir = b64.encodeToString(app.toString().getBytes(StandardCharsets.UTF_8));
        Files.writeString(fresh.resolve("app.jsonl.expected"),
                "EXPECTED\t" + b64.encodeToString((app + "\ntest").getBytes(StandardCharsets.UTF_8)));
        Files.writeString(fresh.resolve("app.jsonl.gradle"), "AXIOM1\t" + dir + "\t" + b64.encodeToString("test".getBytes())
                + "\nSUCCESS\t" + b64.encodeToString(price.getBytes(StandardCharsets.UTF_8)) + "\nEND\t1\n");
        for (boolean complete : new boolean[] {true, false}) {
            if (!complete) Files.delete(list);
            Path out = tmp.resolve("next-" + complete);
            Files.writeString(tmp.resolve("revision"), "head");
            Files.writeString(tmp.resolve("status"),
                    "axiom-build-status 1\noutcome=success\nfinishedAtMs=" + System.currentTimeMillis());
            Files.writeString(tmp.resolve("ids"), price + "\n" + name + "\n");
            assertEquals(0, AxiomMain.runCli(new String[] {"promote", "--repo", repo.toString(), "--golden", base.toString(),
                    "--witness-dir", fresh.toString(), "--inventory", tmp.resolve("ids").toString(), "--out", out.toString(),
                    "--manifest", manifest.toString(), "--target", "android", "--results-revision",
                    tmp.resolve("revision").toString(), "--target-revision", "head",
                    "--build-status", tmp.resolve("status").toString()}));
            Path next = out.resolve("golden.axb");
            assertEquals(complete ? Set.of() : both, afterEdit(repo, mainDir, "UnusedTable", next, rows));
            assertEquals(both, afterEdit(repo, mainDir, "LoadedTable", next, rows));
            assertEquals(both, afterEdit(repo, mainDir, "OnceTable", next, rows), "the JVM of NameTest loaded it");
        }
    }

    private static Set<String> afterEdit(Path repo, String dir, String cls, Path golden,
            Map<String, AxiomRunner.ModuleClasspath> rows) throws Exception {
        Path file = repo.resolve(dir).resolve("com/ex/" + cls + ".class");
        byte[] before = Files.readAllBytes(file);
        writeClass(repo, dir, "com/ex/" + cls, "edited");
        try {
            return AxiomMain.computeSelection(repo, golden, "android", rows).toRun();
        } finally {
            Files.write(file, before);
        }
    }

    private static String inJvm(Path moduleDir, String jvm, String test, String... atoms) {
        return "{\"capture_v\":5,\"rec_v\":2,\"cumulative\":true,\"jvm\":\"" + jvm + "\",\"task_dir\":\"" + moduleDir
                + "\",\"task_name\":\"test\"," + witness(test, List.of(atoms)).substring(1);
    }

    private static String loads(String jvm, String... classes) {
        StringBuilder out = new StringBuilder("S\t" + jvm + "\n");
        for (String c : classes) out.append("C\t").append(jvm).append("\tcom/ex/").append(c).append('\n');
        return out.append("E\t").append(jvm).append('\t').append(classes.length).append('\n').toString();
    }

    @Test
    void newTemplatesAndTheirComposedAnnotationsAreSelected(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        String dir = "app/build/classes/java/test";
        Path classes = writeAnnotationClass(repo, dir, "com/ex/Rows", "Lorg/junit/jupiter/api/TestTemplate;", null);
        Path manifest = tmp.resolve("m.tsv");
        AxiomRunner.Launch launch = new AxiomRunner.Launch(repo.resolve("app"), null, List.of(),
                List.of(classes), 0L, null);
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch)));
        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, Files.createDirectories(tmp.resolve("witness")), golden, "android", null, true, manifest);
        writeCustomAnnotatedTestClass(repo, dir, "com/ex/RateTable",
                "direct", List.of("Lorg/junit/jupiter/api/TestTemplate;"), "composed", List.of("Lcom/ex/Rows;"));
        var selected = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(selected.toRun().containsAll(List.of("com.ex.RateTable#direct", "com.ex.RateTable#composed")),
                selected.toRun().toString());
    }

    @Test
    void composedJunitMetaAnnotationsTestAndTagAreTracked(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        // Custom @IntegrationTest meta-annotated with @org.junit.jupiter.api.Test
        Path classes = writeAnnotationClass(repo, "app/build/classes/java/test", "com/ex/IntegrationTest",
                "Lorg/junit/jupiter/api/Test;", null);
        // Custom @Slow meta-annotated with @org.junit.jupiter.api.Tag("slow")
        writeAnnotationClass(repo, "app/build/classes/java/test", "com/ex/Slow",
                "Lorg/junit/jupiter/api/Tag;", "slow");
        // Test class with @IntegrationTest on runMeta() and @Test + @Slow on slowComposed()
        writeCustomAnnotatedTestClass(repo, "app/build/classes/java/test", "com/ex/MetaTest",
                "runMeta", List.of("Lcom/ex/IntegrationTest;"),
                "slowComposed", List.of("Lorg/junit/jupiter/api/Test;", "Lcom/ex/Slow;"));

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.MetaTest#runMeta\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/MetaTest\",\"M:com/ex/MetaTest#runMeta()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomMain.GoldenStore g = AxiomMain.readGolden(golden);
        assertTrue(g.atoms().keySet().stream().anyMatch(k -> k.endsWith("|com.ex.MetaTest#runMeta")),
                "Composed @IntegrationTest must emit a TMEM: atom: " + g.atoms().keySet());

        // Changing @Slow's underlying @Tag from "slow" -> "fast" must schedule unwitnessed MetaTest#slowComposed
        writeAnnotationClass(repo, "app/build/classes/java/test", "com/ex/Slow",
                "Lorg/junit/jupiter/api/Tag;", "fast");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(sel.toRun().contains("com.ex.MetaTest#slowComposed"),
                "Changing composed @Slow annotation's underlying @Tag must select slowComposed: " + sel.toRun());
    }

    @Test
    void environmentDependentDiscoveryOverrideAndAnnotationFailClosed(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeCustomAnnotatedTestClass(repo, "app/build/classes/java/test", "com/ex/EnvTest",
                "always", List.of("Lorg/junit/jupiter/api/Test;"),
                "envGated", List.of("Lorg/junit/jupiter/api/Test;", "Lorg/junit/jupiter/api/condition/EnabledIfEnvironmentVariable;"));

        AxiomRunner.Launch launch1 = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "true", List.of(), List.of(), List.of(), List.of(), "hash_env_v1");
        Path m1 = tmp.resolve("m1.tsv");
        writeManifest(m1, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch1)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.EnvTest#always\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/EnvTest\",\"M:com/ex/EnvTest#always()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, m1);

        // 1. Even with UNCHANGED manifest, unwitnessed @EnabledIfEnvironmentVariable test fails closed (COND:)
        AxiomMain.SelectionResult sameManifest =
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(m1));
        assertTrue(sameManifest.toRun().contains("com.ex.EnvTest#envGated"),
                "Unwitnessed @EnabledIfEnvironmentVariable test must conservatively run: " + sameManifest.toRun());
        assertFalse(sameManifest.toRun().contains("com.ex.EnvTest#always"),
                "Witnessed EnvTest#always must still skip when task env did not change");

        // 2. Changing envOverridesHash changes TASK: and invalidates witnessed EnvTest#always too
        AxiomRunner.Launch launch2 = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "true", List.of(), List.of(), List.of(), List.of(), "hash_env_v2");
        Path m2 = tmp.resolve("m2.tsv");
        writeManifest(m2, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch2)));
        AxiomMain.SelectionResult envChanged =
                AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(m2));
        assertTrue(envChanged.toRun().contains("com.ex.EnvTest#always"),
                "Changing task envOverridesHash must invalidate TASK: and select EnvTest#always");
    }

    @Test
    void mergeQueueCrossPrBatchDoesNotReuseProofWhenTaskAddedForExistingTest(@TempDir Path tmp) throws Exception {
        AxiomMain.GoldenStore golden = new AxiomMain.GoldenStore(
                Map.of(
                        "TASK:app:testA", "tA",
                        "M:com/ex/Helper#calc()I", "h1",
                        "H:com/ex/CrossTest", "c1"),
                Map.of("com.ex.CrossTest#t1", new AxiomMain.WitnessRecord(
                        "com.ex.CrossTest#t1", true, true, 10L,
                        List.of("H:com/ex/CrossTest", "TASK:app:testA"))));

        // PR A added taskB for existing CrossTest#t1 (putting it in addedOrModifiedTests) and passed it
        var prA = new dev.axiom.merge.MergeQueueVerifier.PrAttestation(
                "PR-A", "base",
                Set.of("TASK:app:testB", "TMEM:app:testB|com.ex.CrossTest#t1"),
                Set.of("com.ex.CrossTest#t1"),
                Set.of("com.ex.CrossTest#t1"));
        // PR B independently mutated Helper#calc()I (absent from golden witness of CrossTest#t1!)
        var prB = new dev.axiom.merge.MergeQueueVerifier.PrAttestation(
                "PR-B", "base",
                Set.of("M:com/ex/Helper#calc()I"),
                Set.of(),
                Set.of());

        var res = dev.axiom.merge.MergeQueueVerifier.verifyBatch(golden, Map.of(), List.of(prA, prB));
        assertFalse(res.disjoint(), "Cross-PR batch with newly added task membership MUST NOT reuse PR-A proof");
        assertTrue(res.testsToRunInMergeGroup().contains("com.ex.CrossTest#t1"));
        assertTrue(res.testsReusedFromPrProofs().isEmpty());
    }

    @Test
    void xmlCanonicalizationDistinguishesWhitespaceAndEscapedMarkup(@TempDir Path tmp) throws Exception {
        Path r1 = tmp.resolve("r1");
        Path r2 = tmp.resolve("r2");
        Path r3 = tmp.resolve("r3");
        writeXml(r1.resolve("app/src/main/res/values/strings.xml"),
                "<resources><string name=\"s\">a <b>b</b></string></resources>");
        writeXml(r2.resolve("app/src/main/res/values/strings.xml"),
                "<resources><string name=\"s\">a<b>b</b></string></resources>");
        writeXml(r3.resolve("app/src/main/res/values/strings.xml"),
                "<resources><string name=\"s\">a&lt;b&gt;b&lt;/b&gt;</string></resources>");

        String h1 = AxiomCanonicalHasher.hashRepository(r1, "android").get("R:android:string:s");
        String h2 = AxiomCanonicalHasher.hashRepository(r2, "android").get("R:android:string:s");
        String h3 = AxiomCanonicalHasher.hashRepository(r3, "android").get("R:android:string:s");
        org.junit.jupiter.api.Assertions.assertNotEquals(h1, h2, "a <b>b</b> must differ from a<b>b</b>");
        org.junit.jupiter.api.Assertions.assertNotEquals(h1, h3, "a <b>b</b> must differ from escaped markup");
        org.junit.jupiter.api.Assertions.assertNotEquals(h2, h3, "a<b>b</b> must differ from escaped markup");
    }

    @Test
    void duplicateJsonKeysInWitnessFailClosedInSnapshotAndVerify(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/DupKeyTest", "t1");
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), List.of(classes))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.DupKeyTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":false,\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/DupKeyTest\",\"M:com/ex/DupKeyTest#t1()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomMain.GoldenStore g = AxiomMain.readGolden(golden);
        assertFalse(g.tests().get("com.ex.DupKeyTest#t1").sealed(), "Duplicate JSON keys must not seal");
        assertFalse(g.tests().get("com.ex.DupKeyTest#t1").passed(), "Duplicate \"passed\" keys must fail closed");

        // Also test verify rejecting duplicate keys when test was validly sealed in golden
        Path cleanWitness = tmp.resolve("clean-witness");
        Files.createDirectories(cleanWitness);
        Files.writeString(cleanWitness.resolve("c.jsonl"),
                "{\"test\":\"com.ex.DupKeyTest#t1\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/DupKeyTest\",\"M:com/ex/DupKeyTest#t1()V\"]}\n");
        Path cleanGolden = tmp.resolve("clean-golden.axg");
        AxiomMain.runSnapshot(repo, cleanWitness, cleanGolden, "android", null, true, manifest);

        int rc = AxiomMain.runCli("verify", "--repo", repo.toString(), "--golden", cleanGolden.toString(),
                "--manifest", manifest.toString(), "--actual-witness-dir", witnessDir.toString(), "--target", "android");
        assertEquals(2, rc, "Duplicate JSON keys in verify must trigger P0 violation (exit 2)");
    }

    @Test
    void runnerHonorsJunitPlatformExcludeTagsFromTaskLaunch(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = repo.resolve("app/build/classes/java/test");
        // Write a real executable Jupiter class with fast() passing and slowFail() throwing under @Tag("slow")
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/ex/TagRunTest", null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor fast = cw.visitMethod(Opcodes.ACC_PUBLIC, "fast", "()V", null, null);
        fast.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
        fast.visitCode();
        fast.visitInsn(Opcodes.RETURN);
        fast.visitMaxs(0, 1);
        fast.visitEnd();

        MethodVisitor slowFail = cw.visitMethod(Opcodes.ACC_PUBLIC, "slowFail", "()V", null, null);
        slowFail.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
        var tagAnn = slowFail.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
        tagAnn.visit("value", "slow");
        tagAnn.visitEnd();
        slowFail.visitCode();
        slowFail.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
        slowFail.visitInsn(Opcodes.DUP);
        slowFail.visitLdcInsn("slow test must not execute");
        slowFail.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
        slowFail.visitInsn(Opcodes.ATHROW);
        slowFail.visitMaxs(3, 1);
        slowFail.visitEnd();
        cw.visitEnd();

        Path clsFile = classes.resolve("com/ex/TagRunTest.class");
        Files.createDirectories(clsFile.getParent());
        Files.write(clsFile, cw.toByteArray());

        List<Path> cp = new java.util.ArrayList<>();
        cp.add(classes);
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (!entry.isBlank()) cp.add(Path.of(entry));
        }

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), cp, Map.of(), "1g", launch)));

        AxiomRunner.RunSummary summary = AxiomRunner.run(
                manifest, List.of("com.ex.TagRunTest#fast", "com.ex.TagRunTest#slowFail"), null, 1);
        assertEquals(0, summary.failed(), "Runner must honor excludeTags(\"slow\") and not fail on slowFail: " + summary.failures());
        assertEquals(1, summary.passed());
        assertEquals(1, summary.skipped());
    }

    @Test
    void composedIntegrationTestChangingDirectTagSelectsTest(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = writeAnnotationClass(repo, "app/build/classes/java/test", "com/ex/IntegrationTest",
                "Lorg/junit/jupiter/api/Test;", null);
        writeMethodWithCustomAndTagAnnotation(repo, "app/build/classes/java/test", "com/ex/MetaTagTest",
                "fast", "Lorg/junit/jupiter/api/Test;", null,
                "slowIntegration", "Lcom/ex/IntegrationTest;", "slow");

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.MetaTagTest#fast\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/MetaTagTest\",\"M:com/ex/MetaTagTest#fast()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Change @IntegrationTest @Tag("slow") -> @IntegrationTest @Tag("fast")
        writeMethodWithCustomAndTagAnnotation(repo, "app/build/classes/java/test", "com/ex/MetaTagTest",
                "fast", "Lorg/junit/jupiter/api/Test;", null,
                "slowIntegration", "Lcom/ex/IntegrationTest;", "fast");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(sel.toRun().contains("com.ex.MetaTagTest#slowIntegration"),
                "Changing direct @Tag on @IntegrationTest method must change TMEM: and select slowIntegration: " + sel.toRun());
    }

    @Test
    void nestedTestInheritingTagFromOuterSuperclassSelectsWhenSuperTagChanges(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        // Abstract outer superclass carrying @Tag("slow")
        Path classes = writeTaggedAbstractClass(repo, "app/build/classes/java/test", "com/ex/OuterBase", "slow");
        // OuterTest extends OuterBase
        writeSubclassTest(repo, "app/build/classes/java/test", "com/ex/OuterTest", "com/ex/OuterBase");
        // Nested class OuterTest$Inner with @Test nestedRun()
        writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/OuterTest$Inner", "nestedRun");
        writeTestAnnotatedClass(repo, "app/build/classes/java/test", "com/ex/ControlTest", "ok");

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", launch)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.ex.ControlTest#ok\",\"task_dir\":\"" + repo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/ControlTest\",\"M:com/ex/ControlTest#ok()V\"]}\n");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Change OuterBase's @Tag("slow") -> @Tag("fast"): OuterTest$Inner#nestedRun is now enabled and MUST run
        writeTaggedAbstractClass(repo, "app/build/classes/java/test", "com/ex/OuterBase", "fast");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertTrue(sel.toRun().contains("com.ex.OuterTest$Inner#nestedRun"),
                "Changing @Tag on enclosing outer class's superclass must select nested test: " + sel.toRun());
    }

    @Test
    void runnerAppliesVerifiedTaskEnvOverridesAndFailsClosedWhenSidecarMissing(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = repo.resolve("app/build/classes/java/test");
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/ex/EnvExecTest", null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor gated = cw.visitMethod(Opcodes.ACC_PUBLIC, "failsWhenEnvEnabled", "()V", null, null);
        gated.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
        var envAnn = gated.visitAnnotation("Lorg/junit/jupiter/api/condition/EnabledIfEnvironmentVariable;", true);
        envAnn.visit("named", "AXIOM_GATE_RUN");
        envAnn.visit("matches", "true");
        envAnn.visitEnd();
        gated.visitCode();
        gated.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
        gated.visitInsn(Opcodes.DUP);
        gated.visitLdcInsn("enabled by Gradle env override");
        gated.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
        gated.visitInsn(Opcodes.ATHROW);
        gated.visitMaxs(3, 1);
        gated.visitEnd();
        cw.visitEnd();

        Path clsFile = classes.resolve("com/ex/EnvExecTest.class");
        Files.createDirectories(clsFile.getParent());
        Files.write(clsFile, cw.toByteArray());

        List<Path> cp = new java.util.ArrayList<>();
        cp.add(classes);
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (!entry.isBlank()) cp.add(Path.of(entry));
        }

        Map<String, String> envSet = Map.of("AXIOM_GATE_RUN", "true");
        String digest = AxiomRunner.computeEnvOverridesDigest(envSet, Set.of());
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "true", List.of(), List.of(), List.of(), List.of(), digest);
        Path manifest = tmp.resolve("env-exec.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), cp, Map.of(), "1g", launch)));

        // Write verified <manifest>.env sidecar
        Base64.Encoder enc = Base64.getEncoder();
        String payload = "SET\t" + enc.encodeToString("AXIOM_GATE_RUN".getBytes(StandardCharsets.UTF_8))
                + "\t" + enc.encodeToString("true".getBytes(StandardCharsets.UTF_8));
        Path sidecar = Path.of(manifest.toString() + ".env");
        Files.writeString(sidecar,
                ":app\ttest\t" + repo.resolve("app") + "\t" + digest + "\t"
                        + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "\n",
                StandardCharsets.UTF_8);

        // 1. With verified sidecar: worker receives AXIOM_GATE_RUN=true and CATCHES the failure
        AxiomRunner.RunSummary withEnv = AxiomRunner.run(manifest, List.of("com.ex.EnvExecTest#failsWhenEnvEnabled"), null, 1);
        assertEquals(1, withEnv.failed(), "Worker must receive task env override and catch failing test: " + withEnv);

        // 2. Without sidecar: runner MUST fail closed (never silently skip and exit 0)
        Files.delete(sidecar);
        AxiomRunner.RunSummary withoutEnv =
                AxiomRunner.run(manifest, List.of("com.ex.EnvExecTest#failsWhenEnvEnabled"), null, 1);
        assertEquals(1, withoutEnv.failed(), "Missing .env sidecar must fail closed instead of silently skipping");
        assertTrue(withoutEnv.failures().get(0).contains(".env sidecar"),
                "The failure must explain the missing .env sidecar: " + withoutEnv.failures());
    }

    @Test
    void runnerHonorsExcludeEnginesJunitVintageAndSkipsJunit4Tests(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("repo");
        Path classes = repo.resolve("app/build/classes/java/test");
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/ex/VintageRunTest", null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor j4Fail = cw.visitMethod(Opcodes.ACC_PUBLIC, "vintageFails", "()V", null, null);
        j4Fail.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
        j4Fail.visitCode();
        j4Fail.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
        j4Fail.visitInsn(Opcodes.DUP);
        j4Fail.visitLdcInsn("junit-vintage is excluded and must not run");
        j4Fail.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
        j4Fail.visitInsn(Opcodes.ATHROW);
        j4Fail.visitMaxs(3, 1);
        j4Fail.visitEnd();
        cw.visitEnd();

        Path clsFile = classes.resolve("com/ex/VintageRunTest.class");
        Files.createDirectories(clsFile.getParent());
        Files.write(clsFile, cw.toByteArray());

        List<Path> cp = new java.util.ArrayList<>();
        cp.add(classes);
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (!entry.isBlank()) cp.add(Path.of(entry));
        }

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of("junit-vintage"), List.of());
        Path manifest = tmp.resolve("vintage.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), cp, Map.of(), "1g", launch)));

        AxiomRunner.RunSummary summary = AxiomRunner.run(manifest, List.of("com.ex.VintageRunTest#vintageFails"), null, 1);
        assertEquals(0, summary.failed(), "Runner must honor excludeEngines(\"junit-vintage\") and skip JUnit 4 tests: " + summary.failures());
        assertEquals(1, summary.skipped());
    }

    @Test
    void mixedRunWithJupiterClassWithVintageExcludedStillRunsJupiterAndSidecarRejectsConflictsAndDiamondHierarchy(@TempDir Path tmp)
            throws Exception {
        // 1. Mixed @RunWith(JUnit4.class) + Jupiter test with excludeEngines("junit-vintage") -> Jupiter failure caught!
        Path repo = tmp.resolve("repo");
        Path classes = repo.resolve("app/build/classes/java/test");
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/ex/MixedRunWithTest", null, "java/lang/Object", null);
        var rw = cw.visitAnnotation("Lorg/junit/runner/RunWith;", true);
        rw.visit("value", org.objectweb.asm.Type.getType("Lorg/junit/runners/JUnit4;"));
        rw.visitEnd();
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor j4 = cw.visitMethod(Opcodes.ACC_PUBLIC, "j4Skip", "()V", null, null);
        j4.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
        j4.visitCode();
        j4.visitInsn(Opcodes.RETURN);
        j4.visitMaxs(0, 1);
        j4.visitEnd();

        MethodVisitor j5 = cw.visitMethod(Opcodes.ACC_PUBLIC, "jupiterFail", "()V", null, null);
        j5.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
        j5.visitCode();
        j5.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
        j5.visitInsn(Opcodes.DUP);
        j5.visitLdcInsn("jupiter must still run");
        j5.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
        j5.visitInsn(Opcodes.ATHROW);
        j5.visitMaxs(3, 1);
        j5.visitEnd();
        cw.visitEnd();

        Path clsFile = classes.resolve("com/ex/MixedRunWithTest.class");
        Files.createDirectories(clsFile.getParent());
        Files.write(clsFile, cw.toByteArray());

        List<Path> cp = new java.util.ArrayList<>();
        cp.add(classes);
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (!entry.isBlank()) cp.add(Path.of(entry));
        }

        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of(), List.of(), List.of("junit-vintage"), List.of());
        Path manifest = tmp.resolve("mixed.tsv");
        writeManifest(manifest, List.of(row(":app", "test", repo.resolve("app"), cp, Map.of(), "1g", launch)));

        AxiomRunner.RunSummary summary = AxiomRunner.run(
                manifest, List.of("com.ex.MixedRunWithTest#j4Skip", "com.ex.MixedRunWithTest#jupiterFail"), null, 1);
        assertEquals(1, summary.failed(), "Jupiter method on @RunWith class MUST still fail when vintage is excluded");
        assertEquals(1, summary.skipped(), "JUnit 4 method must be skipped when vintage is excluded");

        // 2. Conflicting SET + UNSET for same key in sidecar -> rejected as missing
        String digest = AxiomRunner.computeEnvOverridesDigest(Map.of(), Set.of("K"));
        AxiomRunner.Launch envLaunch = new AxiomRunner.Launch(
                repo.resolve("app"), null, List.of(), List.of(classes), 0L, null,
                List.of(), Map.of(), null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), null, List.of(), List.of(), List.of(), List.of(), digest);
        Path mConflict = tmp.resolve("conflict.tsv");
        writeManifest(mConflict, List.of(row(":app", "test", repo.resolve("app"), List.of(classes), Map.of(), "1g", envLaunch)));
        Base64.Encoder enc = Base64.getEncoder();
        String badPayload = "SET\t" + enc.encodeToString("K".getBytes(StandardCharsets.UTF_8)) + "\t"
                + enc.encodeToString("v".getBytes(StandardCharsets.UTF_8)) + "\n"
                + "UNSET\t" + enc.encodeToString("K".getBytes(StandardCharsets.UTF_8));
        Files.writeString(Path.of(mConflict.toString() + ".env"),
                ":app\ttest\t" + repo.resolve("app") + "\t" + digest + "\t"
                        + enc.encodeToString(badPayload.getBytes(StandardCharsets.UTF_8)) + "\n");
        assertTrue(AxiomRunner.readManifest(mConflict).get(":app").envOverrides().missing(),
                "Conflicting SET + UNSET for the same env key must be rejected");

        // 3. Shallow diamond interface hierarchy (8 levels = 256 paths, 17 unique interfaces) reaches root @Tag
        Path dRepo = tmp.resolve("drepo");
        Path dClasses = dRepo.resolve("app/build/classes/java/test");
        writeTaggedInterface(dClasses, "com/ex/RootIface", "slow", new String[0]);
        for (int lvl = 0; lvl < 8; lvl++) {
            String[] parents = lvl == 0
                    ? new String[] {"com/ex/RootIface"}
                    : new String[] {"com/ex/L" + (lvl - 1) + "A", "com/ex/L" + (lvl - 1) + "B"};
            writeTaggedInterface(dClasses, "com/ex/L" + lvl + "A", null, parents);
            writeTaggedInterface(dClasses, "com/ex/L" + lvl + "B", null, parents);
        }
        writeInterfaceImplClass(dClasses, "com/ex/DiamondOuter", new String[] {"com/ex/L7A", "com/ex/L7B"});
        writeTestAnnotatedClass(dRepo, "app/build/classes/java/test", "com/ex/DiamondOuter$Inner", "nested");
        writeTestAnnotatedClass(dRepo, "app/build/classes/java/test", "com/ex/CtrlTest", "ok");

        AxiomRunner.Launch dLaunch = new AxiomRunner.Launch(
                dRepo.resolve("app"), null, List.of(), List.of(dClasses), 0L, null,
                List.of(), Map.of(), "org.gradle.api.internal.tasks.testing.junitplatform.JUnitPlatformTestFramework",
                List.of(), List.of(), List.of("slow"), List.of(), List.of(), List.of());
        Path dManifest = tmp.resolve("diamond.tsv");
        writeManifest(dManifest, List.of(row(":app", "test", dRepo.resolve("app"), List.of(dClasses), Map.of(), "1g", dLaunch)));
        Path dWitness = tmp.resolve("dwitness");
        Files.createDirectories(dWitness);
        Files.writeString(dWitness.resolve("w.jsonl"),
                "{\"test\":\"com.ex.CtrlTest#ok\",\"task_dir\":\"" + dRepo.resolve("app")
                        + "\",\"task_name\":\"test\",\"passed\":true,\"duration_us\":10,"
                        + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],"
                        + "\"atoms\":[\"H:com/ex/CtrlTest\",\"M:com/ex/CtrlTest#ok()V\"]}\n");
        Path dGolden = tmp.resolve("dgolden.axg");
        AxiomMain.runSnapshot(dRepo, dWitness, dGolden, "android", null, true, dManifest);

        // Change RootIface @Tag("slow") -> @Tag("fast"): must traverse diamond without exhausting queue cap!
        writeTaggedInterface(dClasses, "com/ex/RootIface", "fast", new String[0]);
        AxiomMain.SelectionResult dSel =
                AxiomMain.computeSelection(dRepo, dGolden, "android", AxiomRunner.readManifest(dManifest));
        assertTrue(dSel.toRun().contains("com.ex.DiamondOuter$Inner#nested"),
                "Diamond interface hierarchy must reach root @Tag and select nested test: " + dSel.toRun());
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static void writeTaggedInterface(Path dir, String internalName, String tag, String[] superIfaces) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                internalName, null, "java/lang/Object", superIfaces);
        if (tag != null) {
            var a = cw.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
            a.visit("value", tag);
            a.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
    }

    private static void writeInterfaceImplClass(Path dir, String internalName, String[] ifaces) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", ifaces);
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
    }

    private static Path writeMethodWithCustomAndTagAnnotation(
            Path repo, String relDir, String internalName,
            String m1, String m1Ann, String m1Tag,
            String m2, String m2Ann, String m2Tag) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (String[] spec : new String[][] {{m1, m1Ann, m1Tag}, {m2, m2Ann, m2Tag}}) {
            if (spec[0] == null) continue;
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, spec[0], "()V", null, null);
            mv.visitAnnotation(spec[1], true).visitEnd();
            if (spec[2] != null) {
                var ta = mv.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
                ta.visit("value", spec[2]);
                ta.visitEnd();
            }
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeTaggedAbstractClass(
            Path repo, String relDir, String internalName, String classTag) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        if (classTag != null) {
            var ca = cw.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
            ca.visit("value", classTag);
            ca.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static void writeXml(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static Path writeAnnotationClass(
            Path repo, String relDir, String internalName, String metaAnnDesc, String metaAnnValue) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_ANNOTATION,
                internalName, null, "java/lang/Object", new String[] {"java/lang/annotation/Annotation"});
        var ret = cw.visitAnnotation("Ljava/lang/annotation/Retention;", true);
        ret.visitEnum("value", "Ljava/lang/annotation/RetentionPolicy;", "RUNTIME");
        ret.visitEnd();
        if (metaAnnDesc != null) {
            var ma = cw.visitAnnotation(metaAnnDesc, true);
            if (metaAnnValue != null) ma.visit("value", metaAnnValue);
            ma.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeCustomAnnotatedTestClass(
            Path repo, String relDir, String internalName,
            String m1, List<String> m1Anns,
            String m2, List<String> m2Anns) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (Object[] spec : new Object[][] {{m1, m1Anns}, {m2, m2Anns}}) {
            String name = (String) spec[0];
            @SuppressWarnings("unchecked")
            List<String> anns = (List<String>) spec[1];
            if (name == null) continue;
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, "()V", null, null);
            for (String a : anns) mv.visitAnnotation(a, true).visitEnd();
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeTaggedTestClass(
            Path repo,
            String relDir,
            String internalName,
            String classTag,
            String method1,
            String method1Tag,
            String method2,
            String method2Tag) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        if (classTag != null) {
            var ca = cw.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
            ca.visit("value", classTag);
            ca.visitEnd();
        }
        String[][] methods = new String[][] {{method1, method1Tag}, {method2, method2Tag}};
        for (String[] pair : methods) {
            if (pair[0] == null) continue;
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, pair[0], "()V", null, null);
            mv.visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd();
            if (pair[1] != null) {
                var ma = mv.visitAnnotation("Lorg/junit/jupiter/api/Tag;", true);
                ma.visit("value", pair[1]);
                ma.visitEnd();
            }
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static String witness(String testId, List<String> atoms) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"test\":\"").append(testId)
                .append("\",\"passed\":true,\"duration_us\":100,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(atoms.get(i)).append('"');
        }
        sb.append("]}\n");
        return sb.toString();
    }

    private static Path writeClass(Path repo, String relDir, String internalName, String... methods) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (String m : methods) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
            mv.visitCode();
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.POP);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(1, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeAbstractTestBase(Path repo, String relDir, String internalName, String... methods)
            throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        for (String m : methods) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
            mv.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeSubclassTest(
            Path repo, String relDir, String internalName, String superInternal, String... directMethods)
            throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, superInternal, null);
        for (String m : directMethods) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
            mv.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeTestAnnotatedClass(Path repo, String relDir, String internalName, String... methods)
            throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (String m : methods) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
            mv.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static byte[] rClassBytes(String internalName, Map<String, Integer> fields) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null);
        for (Map.Entry<String, Integer> e : fields.entrySet()) {
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, e.getKey(), "I", null, e.getValue()).visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static Path writeClassWithReturn(
            Path repo, String relDir, String internalName, String m1, int v1, String m2, int v2) throws IOException {
        Path dir = repo.resolve(relDir);
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        for (Object[] pair : new Object[][] {{m1, v1}, {m2, v2}}) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, (String) pair[0], "()V", null, null);
            mv.visitCode();
            mv.visitIntInsn(Opcodes.BIPUSH, (Integer) pair[1]);
            mv.visitInsn(Opcodes.POP);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(1, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        Path file = dir.resolve(internalName + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
        return dir;
    }

    private static Path writeJar(Path jarFile, Map<String, byte[]> entries) throws IOException {
        return writeJarWithTime(jarFile, entries, 0L);
    }

    private static Path writeJarWithTime(Path jarFile, Map<String, byte[]> entries, long epochMillis) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                JarEntry je = new JarEntry(e.getKey());
                if (epochMillis > 0L) {
                    je.setLastModifiedTime(FileTime.fromMillis(epochMillis));
                }
                jos.putNextEntry(je);
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarFile;
    }

    private static Path createFakeJdk(Path home, String version, String implementor) throws IOException {
        Files.createDirectories(home.resolve("bin"));
        Path javaExe = home.resolve("bin/java");
        Files.writeString(javaExe, "#!/bin/sh\n");
        Files.writeString(home.resolve("release"),
                "JAVA_VERSION=\"" + version + "\"\nIMPLEMENTOR=\"" + implementor + "\"\n");
        return javaExe;
    }

    private static String row(String mod, String task, Path modDir, List<Path> cp, List<Path> testClassesDirs) {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                modDir, null, List.of("-ea"), testClassesDirs, 0L, modDir.resolve("build/tmp/" + task));
        return row(mod, task, modDir, cp, Map.of(), "2g", launch);
    }

    private static String row(
            String mod,
            String task,
            Path modDir,
            List<Path> cp,
            Map<String, String> sysProps,
            String maxHeap,
            AxiomRunner.Launch launch) {
        String cpStr = String.join(File.pathSeparator, cp.stream().map(Path::toString).toList());
        StringBuilder sp = new StringBuilder();
        sysProps.forEach((k, v) -> sp.append(k).append('=').append(v).append('\n'));
        String spB64 = sp.length() == 0
                ? ""
                : Base64.getEncoder().encodeToString(sp.toString().getBytes(StandardCharsets.UTF_8));
        return mod + "\t" + task + "\t" + modDir + "\t" + cpStr + "\t" + spB64 + "\t" + maxHeap + "\t" + launch.encode();
    }

    private static void writeManifest(Path manifest, List<String> rows) throws IOException {
        Files.writeString(manifest, String.join("\n", rows) + "\n", StandardCharsets.UTF_8);
    }
}
