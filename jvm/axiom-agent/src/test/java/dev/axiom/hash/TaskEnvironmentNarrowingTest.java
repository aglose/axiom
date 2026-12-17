package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.merge.MergeQueueVerifier;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.TypeReference;

/**
 * Regression and soundness tests for Issue #29:
 * task-environment diagnostics, metadata persistence/integrity, and strict Tier-1 narrowing
 * when Kotlin adds compiler-generated classes in a shared module JAR.
 */
class TaskEnvironmentNarrowingTest {

    @TempDir
    Path tmp;

    @Test
    void kotlinFileFacadeAndSuspendLambdaInSharedJarNarrowWhileUnrelatedStaysSkipped() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));

        writeTestClass(appTestClasses, "demo/AppTest", List.of("usesCore", "unrelated"));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#usesCore",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesCore()V", "H:demo/Core", "M:demo/Core#value()I"))
                        + witness("demo.AppTest#unrelated",
                        List.of("H:demo/AppTest", "M:demo/AppTest#unrelated()V")));

        Path goldenAxg = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, goldenAxg, "android", null, true, manifest);
        Path goldenAxb = tmp.resolve("golden.axb");
        AxiomBinaryStore.writeBinary(goldenAxb, AxiomMain.readGolden(goldenAxg));

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 0. No change -> 0/2
        AxiomMain.SelectionResult clean = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertTrue(clean.toRun().isEmpty());
        assertTrue(clean.taskChanges().isEmpty());

        // 1. Change unused() return value -> 0/2
        byte[] coreUnusedChanged = coreClassBytes(false, 3);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreUnusedChanged);
        writeJar(coreJar, Map.of("demo/Core.class", coreUnusedChanged));
        AxiomMain.SelectionResult afterUnused = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertTrue(afterUnused.toRun().isEmpty());

        // Restore Core.class and add private-only Kotlin file facade demo/CoreKt.class (`private const val NONCE = "x"`)
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));

        for (Path golden : List.of(goldenAxg, goldenAxb)) {
            AxiomMain.SelectionResult afterFacade = AxiomMain.computeSelection(repo, golden, "android", rows);
            assertTrue(afterFacade.toRun().isEmpty(),
                    "Private-only Kotlin file facade must select 0/2 tests, got: " + afterFacade.reasons());
            assertEquals(Set.of("demo.AppTest#usesCore", "demo.AppTest#unrelated"), afterFacade.toSkip());
            assertEquals(1, afterFacade.taskChanges().size());
            TaskEnvironmentAnalysis.TaskChangeDetail detail = afterFacade.taskChanges().values().iterator().next();
            assertTrue(detail.narrowed(), "Expected narrowing for private-only file facade: " + detail);
            assertEquals(1, detail.changes().size());
            assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_INVENTORY, detail.changes().get(0).category());
            assertEquals(List.of("demo/CoreKt"), detail.changes().get(0).addedClasses());
            assertTrue(detail.changes().get(0).removedClasses().isEmpty());
        }

        // 2. Remove CoreKt, add `private fun job(): suspend () -> Int = { 7 }` -> updates Core.class + adds Core$job$1.class
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        byte[] coreWithJob = coreClassBytes(true, 2);
        byte[] suspendLambda = suspendLambdaBytes(
                "demo/Core$job$1", "demo/Core", "job", "()Lkotlin/jvm/functions/Function1;");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreWithJob);
        writeBytes(coreClasses.resolve("demo/Core$job$1.class"), suspendLambda);
        writeJar(coreJar, orderedMap("demo/Core.class", coreWithJob, "demo/Core$job$1.class", suspendLambda));

        for (Path golden : List.of(goldenAxg, goldenAxb)) {
            AxiomMain.SelectionResult afterSuspend = AxiomMain.computeSelection(repo, golden, "android", rows);
            assertEquals(Set.of("demo.AppTest#usesCore"), afterSuspend.toRun(),
                    "Suspend lambda in Core must select only usesCore (1/2): " + afterSuspend.reasons());
            assertEquals(Set.of("demo.AppTest#unrelated"), afterSuspend.toSkip());
            assertEquals(List.of("H:demo/Core"), afterSuspend.reasons().get("demo.AppTest#usesCore"));
            TaskEnvironmentAnalysis.TaskChangeDetail detail = afterSuspend.taskChanges().values().iterator().next();
            assertTrue(detail.narrowed(), "Expected narrowing for enclosed suspend lambda: " + detail);
            assertEquals(List.of("demo/Core$job$1"), detail.changes().get(0).addedClasses());
        }

        // 3. Nested suspend lambda Core$job$1$1 enclosed by Core$job$1#invokeSuspend -> still narrows to usesCore (1/2)
        byte[] nestedLambda = suspendLambdaBytes(
                "demo/Core$job$1$1", "demo/Core$job$1", "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;");
        writeBytes(coreClasses.resolve("demo/Core$job$1$1.class"), nestedLambda);
        writeJar(coreJar, orderedMap(
                "demo/Core.class", coreWithJob,
                "demo/Core$job$1.class", suspendLambda,
                "demo/Core$job$1$1.class", nestedLambda));
        AxiomMain.SelectionResult afterNested = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#usesCore"), afterNested.toRun(),
                "Nested suspend lambda must resolve transitively to Core and select 1/2: " + afterNested.reasons());
        assertEquals(Set.of("demo.AppTest#unrelated"), afterNested.toSkip());
    }

    @Test
    void realKotlincCompiledFacadeAndSuspendLambdaNarrowCorrectly() throws Exception {
        String kotlinc = findOnPath("kotlinc");
        assumeTrue(kotlinc != null, "kotlinc not installed on PATH");

        Path repo = tmp.resolve("kt-repo");
        Path srcDir = repo.resolve("core/src/main/kotlin/demo");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        Files.createDirectories(srcDir);
        Path coreKtFile = srcDir.resolve("Core.kt");
        Files.writeString(coreKtFile, "package demo\nclass Core { fun value() = 1; fun unused() = 2 }\n");
        compileKotlin(kotlinc, coreKtFile, coreClasses);
        packDirIntoJar(coreClasses, coreJar);
        writeTestClass(appTestClasses, "demo/AppTest", List.of("usesCore", "unrelated"));

        Path manifest = tmp.resolve("kt-classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("kt-witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#usesCore",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesCore()V", "H:demo/Core", "M:demo/Core#value()I"))
                        + witness("demo.AppTest#unrelated",
                        List.of("H:demo/AppTest", "M:demo/AppTest#unrelated()V")));

        Path golden = tmp.resolve("kt-golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // Edit A: first top-level private const val -> real kotlinc emits demo/CoreKt.class
        cleanDir(coreClasses);
        Files.writeString(coreKtFile,
                "package demo\nprivate const val NONCE = \"x\"\nclass Core { fun value() = 1; fun unused() = 2 }\n");
        compileKotlin(kotlinc, coreKtFile, coreClasses);
        packDirIntoJar(coreClasses, coreJar);
        AxiomMain.SelectionResult resFacade = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertTrue(resFacade.toRun().isEmpty(),
                "Real kotlinc private const val facade must select 0/2: " + resFacade.reasons()
                        + " | taskChanges=" + resFacade.taskChanges());

        // Edit B: private fun job(): suspend () -> Int = { 7 } -> real kotlinc emits demo/Core$job$1.class
        cleanDir(coreClasses);
        Files.writeString(coreKtFile,
                "package demo\nclass Core { fun value() = 1; fun unused() = 2; private fun job(): suspend () -> Int = { 7 } }\n");
        compileKotlin(kotlinc, coreKtFile, coreClasses);
        packDirIntoJar(coreClasses, coreJar);
        AxiomMain.SelectionResult resSuspend = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("demo.AppTest#usesCore"), resSuspend.toRun(),
                "Real kotlinc suspend lambda must select 1/2 (usesCore only): " + resSuspend.reasons()
                        + " | taskChanges=" + resSuspend.taskChanges());
    }

    @Test
    void packagingOnlyAdditionOfExistingLooseClassStaysConservative() throws Exception {
        // Astra P0 #1: demo/CoreKt already exists loose in another dir at baseline (so golden has H:demo/CoreKt),
        // excluded from core.jar. Adding it to core.jar later is a packaging-only addition and MUST NOT narrow!
        Path repo = tmp.resolve("repo-pkg");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path otherVariant = repo.resolve("core/build/classes/kotlin/extra");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeBytes(otherVariant.resolve("demo/CoreKt.class"), coreKt); // already in repo at baseline!
        writeJar(coreJar, Map.of("demo/Core.class", coreV1)); // excluded from JAR at baseline

        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1", "t2"));
        Path manifest = tmp.resolve("m.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V", "H:demo/CoreKt"))
                        + witness("demo.AppTest#t2", List.of("H:demo/AppTest", "M:demo/AppTest#t2()V")));

        Path golden = tmp.resolve("g.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Packaging now includes CoreKt.class in core.jar while loose bytes are unchanged
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult res = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("demo.AppTest#t1", "demo.AppTest#t2"), res.toRun(),
                "Packaging-only addition must stay conservative");
        TaskEnvironmentAnalysis.TaskChangeDetail d = res.taskChanges().values().iterator().next();
        assertFalse(d.narrowed());
        assertTrue(d.narrowingStatus().contains("packaging-only"), d.narrowingStatus());
    }

    @Test
    void shadowingMultiReleaseManifestClassPathAndScannersBlockNarrowing() throws Exception {
        Path repo = tmp.resolve("repo-guards");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));

        // 1. Multi-release external JAR containing META-INF/versions/17/demo/CoreKt.class -> must block narrowing!
        Path mrExtJar = tmp.resolve("ext/mr-lib.jar");
        writeJar(mrExtJar, orderedMap(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMulti-Release: true\n\n".getBytes(StandardCharsets.UTF_8),
                "META-INF/versions/17/demo/CoreKt.class", coreKt));

        // 2. External JAR with Class-Path manifest attribute -> must block narrowing!
        Path cpAttrJar = tmp.resolve("ext/cp-attr.jar");
        writeJar(cpAttrJar, Map.of(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: extra.jar\n\n".getBytes(StandardCharsets.UTF_8)));

        // 3. Indirect ArchUnit dependency on classpath (even though AppTest.class has no ArchUnit bytes!)
        Path archUnitJar = tmp.resolve("ext/helper-rules.jar");
        writeJar(archUnitJar, Map.of(
                "com/tngtech/archunit/core/importer/ClassFileImporter.class", new byte[] {1, 2, 3}));

        Path witnessDir = tmp.resolve("w-guards");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));

        for (Object[] tc : new Object[][] {
                {"multi-release", mrExtJar, "multi-release shadowing"},
                {"manifest-classpath", cpAttrJar, "Class-Path"},
                {"indirect-scanner", archUnitJar, "scanner"}
        }) {
            String name = (String) tc[0];
            Path extraJar = (Path) tc[1];
            String expectedMsg = (String) tc[2];

            Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
            writeJar(coreJar, Map.of("demo/Core.class", coreV1));
            Path manifest = tmp.resolve("m-" + name + ".tsv");
            writeManifest(manifest, List.of(
                    row(":app", "testDebugUnitTest", repo.resolve("app"),
                            List.of(appTestClasses, coreJar, extraJar), List.of(appTestClasses))));
            Path golden = tmp.resolve("g-" + name + ".axg");
            AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

            writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
            writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
            AxiomMain.SelectionResult res = AxiomMain.computeSelection(
                    repo, golden, "android", AxiomRunner.readManifest(manifest));
            assertEquals(Set.of("demo.AppTest#t1"), res.toRun(),
                    "Guard " + name + " must keep selection conservative");
            TaskEnvironmentAnalysis.TaskChangeDetail detail = res.taskChanges().values().iterator().next();
            assertFalse(detail.narrowed(), "Guard " + name + " must not narrow");
            assertTrue(detail.narrowingStatus().toLowerCase().contains(expectedMsg.toLowerCase()),
                    "Expected '" + expectedMsg + "' in: " + detail.narrowingStatus());
        }
    }

    @Test
    void unwitnessedTmemAndMergeQueueStayConservativeWhenWitnessedTestsNarrow() throws Exception {
        Path repo = tmp.resolve("repo-mq");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        // AppTest has witnessed `ok` AND unwitnessed `disabled` (e.g. skipped by a custom condition)
        writeTestClass(appTestClasses, "demo/AppTest", List.of("ok", "disabled"));

        Path manifest = tmp.resolve("mq.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("mq-w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#ok", List.of("H:demo/AppTest", "M:demo/AppTest#ok()V")));

        Path golden = tmp.resolve("mq.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Add CoreKt.class
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));

        AxiomMain.SelectionResult res = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        // Witnessed `ok` is skipped (narrowed), while unwitnessed `disabled` STILL runs via NEW_TASK_MEMBER!
        assertEquals(Set.of("demo.AppTest#disabled"), res.toRun(),
                "Unwitnessed TMEM member must stay conservative while witnessed ok is narrowed: " + res.reasons());
        assertEquals(Set.of("demo.AppTest#ok"), res.toSkip());

        // Raw TASK: remains in changedAtoms so runAttest + MergeQueueVerifier stay conservative
        assertTrue(res.changedAtoms().stream().anyMatch(TaskEnvironments::isTaskAtom),
                "Raw TASK: atom must remain in changedAtoms for merge-queue soundness");

        Path prWitness = tmp.resolve("pr-w");
        Files.createDirectories(prWitness);
        Files.writeString(prWitness.resolve("pr.jsonl"), "");
        Path axp = tmp.resolve("pr.axp");
        MergeQueueVerifier.PrAttestation att = AxiomMain.runAttest(
                repo, golden, prWitness, "PR-1", "base-sha", "android", axp, manifest);
        assertTrue(att.deltaAtoms().stream().anyMatch(TaskEnvironments::isTaskAtom),
                "Attestation must retain raw TASK: delta");

        // MergeQueueVerifier.verifyBatch sees TASK: delta and requires `ok` (not verified on PR) to run
        MergeQueueVerifier.MergeCheckResult mqRes = MergeQueueVerifier.verifyBatch(
                AxiomMain.readGolden(golden), Map.of(), List.of(att));
        assertTrue(mqRes.testsToRunInMergeGroup().contains("demo.AppTest#ok"),
                "MergeQueueVerifier must retain obligation for narrowed TASK: when unverified on PR: " + mqRes.conflictReasons());
    }

    @Test
    void twoTaskAttestationRejectsWrongTaskAndUntaggedPassWhenOneTaskIsNarrowed() throws Exception {
        // Astra P0 #2: test witnessed in Task A and Task B; only Task B gets narrowable CoreKt.
        // Passing only Task A (or untagged) MUST NOT be accepted as verified passing for PR attestation!
        Path repo = tmp.resolve("repo-twotask");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("shared"));

        Path appDir = repo.resolve("app");
        Path manifest = tmp.resolve("twotask.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testA", appDir, List.of(appTestClasses), List.of(appTestClasses)),
                row(":app", "testB", appDir, List.of(appTestClasses, coreJar), List.of(appTestClasses))));

        Path witnessDir = tmp.resolve("twotask-w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("a.jsonl"),
                witnessTagged("demo.AppTest#shared", appDir, "testA", List.of("H:demo/AppTest", "M:demo/AppTest#shared()V")));
        Files.writeString(witnessDir.resolve("b.jsonl"),
                witnessTagged("demo.AppTest#shared", appDir, "testB", List.of("H:demo/AppTest", "M:demo/AppTest#shared()V")));

        Path golden = tmp.resolve("twotask.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Add narrowable CoreKt to coreJar (affects only testB)
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));

        // PR only ran testA (wrong task!) -> attestation MUST reject `shared` as passed!
        Path wrongTaskWitness = tmp.resolve("pr-wrong-task");
        Files.createDirectories(wrongTaskWitness);
        Files.writeString(wrongTaskWitness.resolve("a.jsonl"),
                witnessTagged("demo.AppTest#shared", appDir, "testA", List.of("H:demo/AppTest", "M:demo/AppTest#shared()V")));
        MergeQueueVerifier.PrAttestation attWrong = AxiomMain.runAttest(
                repo, golden, wrongTaskWitness, "PR-wrong", "base", "android", tmp.resolve("wrong.axp"), manifest);
        assertFalse(attWrong.passedTests().contains("demo.AppTest#shared"),
                "Passing only in unaffected task A must NOT satisfy narrowed task B attestation");

        MergeQueueVerifier.MergeCheckResult mqWrong = MergeQueueVerifier.verifyBatch(
                AxiomMain.readGolden(golden), Map.of(), List.of(attWrong));
        assertTrue(mqWrong.testsToRunInMergeGroup().contains("demo.AppTest#shared"),
                "MergeQueueVerifier must run test when only wrong task passed: " + mqWrong.conflictReasons());

        // Untagged pass must also be rejected
        Path untaggedWitness = tmp.resolve("pr-untagged");
        Files.createDirectories(untaggedWitness);
        Files.writeString(untaggedWitness.resolve("u.jsonl"),
                witness("demo.AppTest#shared", List.of("H:demo/AppTest", "M:demo/AppTest#shared()V")));
        MergeQueueVerifier.PrAttestation attUntagged = AxiomMain.runAttest(
                repo, golden, untaggedWitness, "PR-untagged", "base", "android", tmp.resolve("untagged.axp"), manifest);
        assertFalse(attUntagged.passedTests().contains("demo.AppTest#shared"),
                "Untagged pass must NOT satisfy narrowed task B attestation");
    }

    @Test
    void sourceJarOwnManifestClassPathMultiReleaseAndLegacyRecorderBlockNarrowing() throws Exception {
        Path repo = tmp.resolve("repo-src-guards");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));
        Path manifest = tmp.resolve("sg.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));

        // 1. Source JAR itself has unchanged `Class-Path: extra.jar` -> MUST block narrowing (Astra P0 #1)!
        byte[] cpManifest = "Manifest-Version: 1.0\nClass-Path: extra.jar\n\n".getBytes(StandardCharsets.UTF_8);
        writeJar(coreJar, orderedMap("META-INF/MANIFEST.MF", cpManifest, "demo/Core.class", coreV1));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        Path wCapable = tmp.resolve("w-cap");
        Files.createDirectories(wCapable);
        Files.writeString(wCapable.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));
        Path gCp = tmp.resolve("g-src-cp.axg");
        AxiomMain.runSnapshot(repo, wCapable, gCp, "android", null, true, manifest);

        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap(
                "META-INF/MANIFEST.MF", cpManifest, "demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult resCp = AxiomMain.computeSelection(repo, gCp, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), resCp.toRun(),
                "Source JAR with Class-Path manifest must block narrowing");
        assertFalse(resCp.taskChanges().values().iterator().next().narrowed());

        // 1b. Lowercase `META-INF/manifest.mf` with Class-Path (JDK JarFile treats manifest case-insensitively!)
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        writeJar(coreJar, orderedMap("META-INF/manifest.mf", cpManifest, "demo/Core.class", coreV1));
        Path gLowerMf = tmp.resolve("g-lower-mf.axg");
        AxiomMain.runSnapshot(repo, wCapable, gLowerMf, "android", null, true, manifest);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap(
                "META-INF/manifest.mf", cpManifest, "demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult resLowerMf = AxiomMain.computeSelection(repo, gLowerMf, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), resLowerMf.toRun(),
                "Case-insensitive META-INF/manifest.mf with Class-Path must block narrowing");
        assertFalse(resLowerMf.taskChanges().values().iterator().next().narrowed());

        // 2. Source JAR itself is Multi-Release with META-INF/versions/17/demo/CoreKt.class -> MUST block narrowing!
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        byte[] mrManifest = "Manifest-Version: 1.0\nMulti-Release: true\n\n".getBytes(StandardCharsets.UTF_8);
        writeJar(coreJar, orderedMap(
                "META-INF/MANIFEST.MF", mrManifest,
                "demo/Core.class", coreV1,
                "META-INF/versions/17/demo/CoreKt.class", coreKt));
        Path gMr = tmp.resolve("g-src-mr.axg");
        AxiomMain.runSnapshot(repo, wCapable, gMr, "android", null, true, manifest);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap(
                "META-INF/MANIFEST.MF", mrManifest,
                "demo/Core.class", coreV1,
                "demo/CoreKt.class", coreKt,
                "META-INF/versions/17/demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult resMr = AxiomMain.computeSelection(repo, gMr, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), resMr.toRun(),
                "Source JAR with Multi-Release versioned entry must block narrowing");
        assertFalse(resMr.taskChanges().values().iterator().next().narrowed());

        // 3. Old recorder witness (missing "rec_v") re-snapshotted by new CLI -> MUST block narrowing (Astra P0 #4)!
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        Path wLegacy = tmp.resolve("w-legacy");
        Files.createDirectories(wLegacy);
        Files.writeString(wLegacy.resolve("app.jsonl"),
                witnessLegacy("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));
        Path gLegacy = tmp.resolve("g-legacy.axg");
        AxiomMain.runSnapshot(repo, wLegacy, gLegacy, "android", null, true, manifest);

        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult resLegacy = AxiomMain.computeSelection(repo, gLegacy, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), resLegacy.toRun(),
                "Legacy witnesses without rec_v >= 2 must block narrowing");
        TaskEnvironmentAnalysis.TaskChangeDetail legDetail = resLegacy.taskChanges().values().iterator().next();
        assertFalse(legDetail.narrowed());
        assertTrue(legDetail.narrowingStatus().contains("older recorder"), legDetail.narrowingStatus());
        // Diagnostics STILL explain the JAR inventory addition!
        assertEquals(List.of("demo/CoreKt"), legDetail.changes().get(0).addedClasses(),
                "Expected addedClasses=[demo/CoreKt], actual detail: " + legDetail);
    }

    @Test
    void explodedScannerZipScannerJavaLambdaSubclassDuplicateEntryAndSvcLookupBlockNarrowing() throws Exception {
        Path repo = tmp.resolve("repo-p1");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));
        Path w = tmp.resolve("w-p1");
        Files.createDirectories(w);
        Files.writeString(w.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));

        // 1. Exploded ClassGraph directory on classpath (not a .jar!) -> blocks narrowing (Astra P1 #1)
        Path explodedScanner = tmp.resolve("exploded-cg");
        writeBytes(explodedScanner.resolve("io/github/classgraph/ClassGraph.class"), new byte[] {1, 2});
        Path mExploded = tmp.resolve("m-exploded.tsv");
        writeManifest(mExploded, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar, explodedScanner), List.of(appTestClasses))));
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        Path gExploded = tmp.resolve("g-exploded.axg");
        AxiomMain.runSnapshot(repo, w, gExploded, "android", null, true, mExploded);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult rExploded = AxiomMain.computeSelection(
                repo, gExploded, "android", AxiomRunner.readManifest(mExploded));
        assertEquals(Set.of("demo.AppTest#t1"), rExploded.toRun(), "Exploded ClassGraph dir must block narrowing");

        // 2. `.zip` archive (not `.jar`) containing scanner marker -> blocks narrowing (Astra P1 #1)
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        Path zipScanner = tmp.resolve("deps/lib-archive.zip");
        writeJar(zipScanner, Map.of("org/reflections/Reflections.class", new byte[] {1, 2}));
        Path mZip = tmp.resolve("m-zip.tsv");
        writeManifest(mZip, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar, zipScanner), List.of(appTestClasses))));
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        Path gZip = tmp.resolve("g-zip.axg");
        AxiomMain.runSnapshot(repo, w, gZip, "android", null, true, mZip);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult rZip = AxiomMain.computeSelection(
                repo, gZip, "android", AxiomRunner.readManifest(mZip));
        assertEquals(Set.of("demo.AppTest#t1"), rZip.toRun(), ".zip archive with Reflections must block narrowing");

        // 3. Java local subclass of Kotlin `Lambda` WITHOUT @kotlin.Metadata(k=3) -> blocks narrowing (Astra P1 #2)
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        Path mClean = tmp.resolve("m-clean.tsv");
        writeManifest(mClean, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        Path gClean = tmp.resolve("g-clean.axg");
        AxiomMain.runSnapshot(repo, w, gClean, "android", null, true, mClean);

        byte[] coreV2 = coreClassBytes(true, 2);
        byte[] fakeJavaLambda = javaSubclassOfKotlinLambdaWithoutMetadata(
                "demo/Core$job$1", "demo/Core", "job", "()Lkotlin/jvm/functions/Function1;");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV2);
        writeBytes(coreClasses.resolve("demo/Core$job$1.class"), fakeJavaLambda);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV2, "demo/Core$job$1.class", fakeJavaLambda));
        AxiomMain.SelectionResult rFake = AxiomMain.computeSelection(
                repo, gClean, "android", AxiomRunner.readManifest(mClean));
        assertEquals(Set.of("demo.AppTest#t1"), rFake.toRun(),
                "Java subclass of kotlin.jvm.internal.Lambda without @Metadata(k=3) must NOT narrow");

        // 4. Duplicate .class entry (occurrence > 0) in core.jar -> blocks narrowing!
        Files.deleteIfExists(coreClasses.resolve("demo/Core$job$1.class"));
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeZipWithDuplicateEntry(coreJar, "demo/Core.class", coreV1, "demo/CoreKt.class", coreKt);
        AxiomMain.SelectionResult rDup = AxiomMain.computeSelection(
                repo, gClean, "android", AxiomRunner.readManifest(mClean));
        assertEquals(Set.of("demo.AppTest#t1"), rDup.toRun(),
                "Duplicate .class entry in module JAR must NOT narrow");

        // 5. Baseline with SVC: lookup -> blocks narrowing (Astra P1 #3)
        Files.deleteIfExists(coreClasses.resolve("demo/CoreKt.class"));
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        Path wSvc = tmp.resolve("w-svc");
        Files.createDirectories(wSvc);
        Files.writeString(wSvc.resolve("app.jsonl"),
                "{\"test\":\"demo.AppTest#t1\",\"passed\":true,\"sealed\":true,\"rec_v\":2,"
                        + "\"atoms\":[\"H:demo/AppTest\",\"M:demo/AppTest#t1()V\"],"
                        + "\"taints\":[],\"lookups\":[\"SVC|demo.MyService||AppTest#t1\"],\"duration_us\":100}\n");
        Path gSvc = tmp.resolve("g-svc.axg");
        AxiomMain.runSnapshot(repo, wSvc, gSvc, "android", null, true, mClean);
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        AxiomMain.SelectionResult rSvc = AxiomMain.computeSelection(
                repo, gSvc, "android", AxiomRunner.readManifest(mClean));
        assertEquals(Set.of("demo.AppTest#t1"), rSvc.toRun(),
                "Baseline with SVC: lookup must block narrowing");
        assertTrue(rSvc.taskChanges().values().iterator().next().narrowingStatus().contains("ServiceLoader"));
    }

    @Test
    void verboseDiagnosticsReportCategoriesInventoryCountsExamplesAndTaskOnlyCount() throws Exception {
        Path repo = tmp.resolve("repo-diag");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("usesCore", "unrelated"));

        Path manifest = tmp.resolve("diag.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("diag-w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#usesCore",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesCore()V", "H:demo/Core"))
                        + witness("demo.AppTest#unrelated",
                        List.of("H:demo/AppTest", "M:demo/AppTest#unrelated()V")));

        Path golden = tmp.resolve("diag.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Add a non-narrowable public class `demo/PublicHelper` AND change Core.class -> usesCore has H:+TASK:, unrelated has TASK: only
        byte[] coreV2 = coreClassBytes(true, 2);
        byte[] pubHelper = publicClassBytes("demo/PublicHelper");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV2);
        writeBytes(coreClasses.resolve("demo/PublicHelper.class"), pubHelper);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV2, "demo/PublicHelper.class", pubHelper));

        String verboseOut = captureStdout(() -> {
            int code = AxiomMain.runCli(
                    "select", "--repo", repo.toString(), "--golden", golden.toString(),
                    "--manifest", manifest.toString(), "--target", "android", "--verbose");
            assertEquals(0, code);
        });
        assertTrue(verboseOut.contains("JAR_INVENTORY"), "Expected JAR_INVENTORY category in:\n" + verboseOut);
        assertTrue(verboseOut.contains("classes.jar"), "Expected changed JAR path in:\n" + verboseOut);
        assertTrue(verboseOut.contains("+1 added: demo/PublicHelper"), "Expected added count & sample in:\n" + verboseOut);
        assertTrue(verboseOut.contains("solely by TASK: 1"), "Expected task-only test count=1 in:\n" + verboseOut);
        assertTrue(verboseOut.contains("also matched other reasons: 1"), "Expected other-reason count=1 in:\n" + verboseOut);

        // Also test manifest edit vs resource edit vs CBYTES mismatch produce distinct categories
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        Files.deleteIfExists(coreClasses.resolve("demo/PublicHelper.class"));
        writeJar(coreJar, orderedMap(
                "demo/Core.class", coreV1,
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: 2.0\n\n".getBytes(StandardCharsets.UTF_8)));
        AxiomMain.SelectionResult mfRes = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_MANIFEST,
                mfRes.taskChanges().values().iterator().next().changes().get(0).category());

        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/config.txt", "abc".getBytes(StandardCharsets.UTF_8)));
        AxiomMain.SelectionResult resEdit = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_RESOURCES,
                resEdit.taskChanges().values().iterator().next().changes().get(0).category());

        writeJar(coreJar, Map.of("demo/Core.class", new byte[] {1, 2, 3, 4}));
        AxiomMain.SelectionResult cbytesEdit = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_UNVERIFIED_BYTES,
                cbytesEdit.taskChanges().values().iterator().next().changes().get(0).category());
    }

    @Test
    void corruptMissingOldMetadataAndDeltaChunkShrinkageFailClosedOrRoundTripCleanly() throws Exception {
        Path repo = tmp.resolve("repo-meta");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));

        Path manifest = tmp.resolve("meta.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("meta-w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));

        Path golden = tmp.resolve("meta.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
        assertTrue(store.atoms().keySet().stream().anyMatch(TaskEnvironments::isTaskMetadataAtom),
                "Snapshot must emit TENV_ metadata atoms");

        // Prepare narrowed edit (CoreKt.class)
        byte[] coreKt = privateConstFileFacadeBytes("demo/CoreKt", "NONCE", "x");
        writeBytes(coreClasses.resolve("demo/CoreKt.class"), coreKt);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/CoreKt.class", coreKt));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 1. Old v0.6.0 golden (strip all TENV_* atoms) -> fails closed with NO_BASELINE_METADATA!
        Map<String, String> strippedAtoms = new TreeMap<>(store.atoms());
        strippedAtoms.keySet().removeIf(TaskEnvironments::isTaskMetadataAtom);
        Path oldGoldenAxb = tmp.resolve("old-v060.axb");
        AxiomBinaryStore.writeBinary(oldGoldenAxb, new AxiomMain.GoldenStore(strippedAtoms, store.tests()));
        AxiomMain.SelectionResult oldRes = AxiomMain.computeSelection(repo, oldGoldenAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), oldRes.toRun(), "Missing metadata must fail closed");
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.NO_BASELINE_METADATA,
                oldRes.taskChanges().values().iterator().next().changes().get(0).category());

        // 2. Corrupt TENV_ENTRY chunk -> fails closed (conservative selection)!
        Map<String, String> corruptAtoms = new TreeMap<>(store.atoms());
        for (String k : List.copyOf(corruptAtoms.keySet())) {
            if (k.startsWith(TaskEnvironments.TENV_ENTRY_PREFIX)) {
                corruptAtoms.put(k, "v1:1:10:deadbeefdeadbeefdeadbeefdeadbeef:CORRUPT!!!");
            }
        }
        Path corruptAxb = tmp.resolve("corrupt.axb");
        AxiomBinaryStore.writeBinary(corruptAxb, new AxiomMain.GoldenStore(corruptAtoms, store.tests()));
        AxiomMain.SelectionResult corruptRes = AxiomMain.computeSelection(repo, corruptAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), corruptRes.toRun(), "Corrupt entry metadata must fail closed");
        assertFalse(corruptRes.taskChanges().values().iterator().next().narrowed());

        // 3. AXB readAtomHashes (used by APKSim) skips TENV_* metadata atoms cleanly
        Path validAxb = tmp.resolve("valid.axb");
        AxiomBinaryStore.writeBinary(validAxb, store);
        Map<String, String> apksimHashes = AxiomBinaryStore.readAtomHashes(validAxb);
        assertFalse(apksimHashes.keySet().stream().anyMatch(TaskEnvironments::isTaskMetadataAtom),
                "readAtomHashes must skip TENV_* metadata atoms");

        // 4. Delta round trip (before -> after with CoreKt, then shrinking back) preserves metadata integrity
        Path goldenAfter = tmp.resolve("meta-after.axg");
        AxiomMain.runSnapshot(repo, witnessDir, goldenAfter, "android", null, true, manifest);
        AxiomMain.GoldenStore afterStore = AxiomMain.readGolden(goldenAfter);
        AxiomBinaryStore.CommitDelta delta = AxiomBinaryStore.computeDelta("sha1", "sha2", store, afterStore);
        Path deltaFile = tmp.resolve("d.axd");
        AxiomBinaryStore.writeDelta(deltaFile, delta);
        AxiomMain.GoldenStore applied = AxiomBinaryStore.applyDelta(store, AxiomBinaryStore.readDelta(deltaFile));
        Path appliedAxb = tmp.resolve("applied.axb");
        AxiomBinaryStore.writeBinary(appliedAxb, applied);
        // Against appliedAxb (which already has CoreKt), current working tree has 0 changes!
        AxiomMain.SelectionResult afterDelta = AxiomMain.computeSelection(repo, appliedAxb, "android", rows);
        assertTrue(afterDelta.toRun().isEmpty());
        assertTrue(afterDelta.changedAtoms().isEmpty());
    }

    @Test
    void executableLoadClassResourcesMethodHandleAndArchiveEnumerationProbes() throws Exception {
        // DynamicAtoms normalizes object array descriptors from Class.forName("[Ldemo.CoreKt;")
        DynamicAtoms.RepoIndex idx = new DynamicAtoms.RepoIndex(tmp);
        DynamicAtoms.Resolution arrRes = DynamicAtoms.resolve(
                new DynamicAtoms.Lookup("CLASS", "[Ldemo.CoreKt;", "", "Test#t"), idx);
        assertNull(arrRes.unsealedReason());
        assertEquals(List.of("H:demo/CoreKt"), arrRes.atoms());

        DynamicAtoms.Resolution multiDim = DynamicAtoms.resolve(
                new DynamicAtoms.Lookup("CLASS", "[[Ldemo.Core$job$1;", "", "Test#t"), idx);
        assertEquals(List.of("H:demo/Core$job$1"), multiDim.atoms());

        DynamicAtoms.Resolution primArr = DynamicAtoms.resolve(
                new DynamicAtoms.Lookup("CLASS", "[I", "", "Test#t"), idx);
        assertNull(primArr.unsealedReason());
        assertTrue(primArr.atoms().isEmpty());

        // Build & EXECUTE transformed bytecode exercising:
        // 1) custom ClassLoader subclass `MyLoader` (name does NOT end in ClassLoader) calling loadClass
        //    AND overriding getResource(String) via super.getResource(name) (INVOKESPECIAL, no StackOverflowError!)
        // 2) ClassLoader.resources("demo/CoreKt.class"), URLClassLoader.findResource, Module.getResourceAsStream
        // 3) Class::forName invokedynamic method reference
        // 4) JarFile.stream(), JarFile.getJarEntry(), ZipFile.getInputStream(new ZipEntry(...)), ZipFile subclass
        // 5) Interface-dispatched ClassLoader.loadClass (and non-ClassLoader impl -> no false taint/lookup)
        byte[] loaderApiBytes = loaderApiInterfaceBytes("demo/LoaderApi");
        byte[] myLoaderRaw = customLoaderSubclassBytes("demo/MyLoader", "demo/LoaderApi");
        byte[] fakeLoaderApiBytes = nonLoaderApiImplBytes("demo/FakeLoaderApi", "demo/LoaderApi");
        byte[] myZipBytes = customZipSubclassBytes("demo/MyZip");
        byte[] myFileBytes = customFileSubclassBytes("demo/MyFile");
        byte[] callerBytes = probeCallerBytes(
                "demo/ProbeCaller", "demo/MyLoader", "demo/LoaderApi", "demo/MyZip", "demo/MyFile");

        Path dummyJar = tmp.resolve("dummy.jar");
        writeJar(dummyJar, Map.of("a.txt", new byte[] {1}));

        AxiomClassTransformer xform = new AxiomClassTransformer(List.of("demo/"), false);
        // Custom loader that exposes MyLoader, MyZip & MyFile bytecode to AxiomClassTransformer's superclass lookup
        ClassLoader probeLoader = new ClassLoader(TaskEnvironmentNarrowingTest.class.getClassLoader()) {
            @Override
            public java.io.InputStream getResourceAsStream(String name) {
                if ("demo/MyLoader.class".equals(name)) return new java.io.ByteArrayInputStream(myLoaderRaw);
                if ("demo/MyZip.class".equals(name)) return new java.io.ByteArrayInputStream(myZipBytes);
                if ("demo/MyFile.class".equals(name)) return new java.io.ByteArrayInputStream(myFileBytes);
                return super.getResourceAsStream(name);
            }

            Class<?> define(String fqcn, byte[] bytes) {
                return defineClass(fqcn, bytes, 0, bytes.length);
            }
        };
        byte[] transformedMyLoader = xform.transform(probeLoader, "demo/MyLoader", null, null, myLoaderRaw);
        assertNotNull(transformedMyLoader);
        byte[] transformedCaller = xform.transform(probeLoader, "demo/ProbeCaller", null, null, callerBytes);
        assertNotNull(transformedCaller);

        var defineMethod = probeLoader.getClass().getDeclaredMethod("define", String.class, byte[].class);
        Class<?> loaderApiCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.LoaderApi", loaderApiBytes);
        Class<?> myLoaderCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.MyLoader", transformedMyLoader);
        Class<?> fakeLoaderApiCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.FakeLoaderApi", fakeLoaderApiBytes);
        Class<?> myZipCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.MyZip", myZipBytes);
        Class<?> myFileCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.MyFile", myFileBytes);
        Class<?> callerCls = (Class<?>) defineMethod.invoke(probeLoader, "demo.ProbeCaller", transformedCaller);
        Object myLoaderInstance = myLoaderCls.getDeclaredConstructor().newInstance();
        Object fakeLoaderApiInstance = fakeLoaderApiCls.getDeclaredConstructor().newInstance();

        Path witnessFile = tmp.resolve("exec-probes.jsonl");
        AxiomProbes.reset();
        AxiomProbes.configureOutput(witnessFile);
        try {
            // Unregistered capability (0) must NOT emit rec_v (protects older agent with newer axiom-boot.jar)
            AxiomProbes.configureRecorderCapability(0);
            AxiomProbes.beginTest("demo.ProbeCaller#tUnregistered");
            AxiomProbes.endTest("demo.ProbeCaller#tUnregistered", true, 50L);

            // Explicitly register v2 capability as AxiomAgent does when unfiltered
            AxiomProbes.configureRecorderCapability(AxiomProbes.RECORDER_CAPABILITY_VERSION);

            // Case 1: MyLoader.loadClass("demo.NonExistent")
            AxiomProbes.beginTest("demo.ProbeCaller#tLoad");
            try {
                callerCls.getMethod("callMyLoader", myLoaderCls, String.class)
                        .invoke(null, myLoaderInstance, "demo.NonExistent");
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tLoad", true, 100L);

            // Case 2: ClassLoader.resources("demo/NonExistent.class")
            AxiomProbes.beginTest("demo.ProbeCaller#tResources");
            callerCls.getMethod("callResources", ClassLoader.class, String.class)
                    .invoke(null, myLoaderInstance, "demo/NonExistent.class");
            AxiomProbes.endTest("demo.ProbeCaller#tResources", true, 100L);

            // Case 3: Class::forName method reference
            AxiomProbes.beginTest("demo.ProbeCaller#tMethodRef");
            callerCls.getMethod("callClassForNameRef").invoke(null);
            AxiomProbes.endTest("demo.ProbeCaller#tMethodRef", true, 100L);

            // Case 4: JarFile.stream(), JarFile.getJarEntry(), ZipFile.getInputStream(new ZipEntry), ZipFile subclass
            AxiomProbes.beginTest("demo.ProbeCaller#tJarStream");
            try (JarFile jf = new JarFile(dummyJar.toFile())) {
                callerCls.getMethod("callJarStream", JarFile.class).invoke(null, jf);
            }
            AxiomProbes.endTest("demo.ProbeCaller#tJarStream", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tJarGetEntry");
            try (JarFile jf = new JarFile(dummyJar.toFile())) {
                callerCls.getMethod("callJarGetEntry", JarFile.class, String.class).invoke(null, jf, "demo/CoreKt.class");
            }
            AxiomProbes.endTest("demo.ProbeCaller#tJarGetEntry", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tZipGetInputStream");
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(dummyJar.toFile())) {
                callerCls.getMethod("callZipGetInputStream", java.util.zip.ZipFile.class, String.class)
                        .invoke(null, zf, "demo/CoreKt.class");
            }
            AxiomProbes.endTest("demo.ProbeCaller#tZipGetInputStream", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tZipSubclass");
            try (java.util.zip.ZipFile myZip = (java.util.zip.ZipFile) myZipCls
                    .getDeclaredConstructor(File.class).newInstance(dummyJar.toFile())) {
                callerCls.getMethod("callMyZipGetEntry", myZipCls, String.class)
                        .invoke(null, myZip, "demo/CoreKt.class");
            }
            AxiomProbes.endTest("demo.ProbeCaller#tZipSubclass", true, 100L);

            // Case 5: URLClassLoader.findResource and Module.getResourceAsStream
            AxiomProbes.beginTest("demo.ProbeCaller#tUrlFindResource");
            try (java.net.URLClassLoader ucl = new java.net.URLClassLoader(
                    new java.net.URL[] {dummyJar.toUri().toURL()}, null)) {
                callerCls.getMethod("callUrlFindResource", java.net.URLClassLoader.class, String.class)
                        .invoke(null, ucl, "demo/CoreKt.class");
            }
            AxiomProbes.endTest("demo.ProbeCaller#tUrlFindResource", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tModuleResource");
            callerCls.getMethod("callModuleGetResource", Module.class, String.class)
                    .invoke(null, TaskEnvironmentNarrowingTest.class.getModule(), "demo/CoreKt.class");
            AxiomProbes.endTest("demo.ProbeCaller#tModuleResource", true, 100L);

            // Case 6: INVOKEINTERFACE on ClassLoader subclass (recorded) vs non-ClassLoader impl (sealed, no lookup)
            AxiomProbes.beginTest("demo.ProbeCaller#tInterfaceLoader");
            try {
                callerCls.getMethod("callInterfaceLoad", loaderApiCls, String.class)
                        .invoke(null, myLoaderInstance, "demo.ViaInterface");
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tInterfaceLoader", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tInterfaceNonLoader");
            callerCls.getMethod("callInterfaceLoad", loaderApiCls, String.class)
                    .invoke(null, fakeLoaderApiInstance, "demo.NotAClassLoader");
            AxiomProbes.endTest("demo.ProbeCaller#tInterfaceNonLoader", true, 100L);

            // Case 7: Instrumented stateful ClassLoader override calling super.getResource(name)
            // Must execute getResource EXACTLY ONCE (not twice!) and taint without recursing.
            AxiomProbes.beginTest("demo.ProbeCaller#tSuperGetResource");
            callerCls.getMethod("callSuperOverrideGetResource", ClassLoader.class, String.class)
                    .invoke(null, myLoaderInstance, "demo/CoreKt.class");
            AxiomProbes.endTest("demo.ProbeCaller#tSuperGetResource", true, 100L);
            int getResourceCalls = myLoaderCls.getField("getResourceCalls").getInt(myLoaderInstance);
            assertEquals(1, getResourceCalls,
                    "Stateful ClassLoader.getResource override must execute exactly once, not twice");

            // Case 8: jar: URL openStream() on .class entry -> tainted; on non-class resource -> stays sealed
            AxiomProbes.beginTest("demo.ProbeCaller#tJarUrlClass");
            try {
                java.net.URL jarClassUrl = new java.net.URL("jar:" + dummyJar.toUri() + "!/demo/CoreKt.class");
                callerCls.getMethod("callUrlOpenStream", java.net.URL.class).invoke(null, jarClassUrl);
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tJarUrlClass", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tJarUrlResource");
            java.net.URL jarResUrl = new java.net.URL("jar:" + dummyJar.toUri() + "!/a.txt");
            try (java.io.InputStream in = (java.io.InputStream) callerCls.getMethod("callUrlOpenStream", java.net.URL.class)
                    .invoke(null, jarResUrl)) {
                assertNotNull(in);
            }
            AxiomProbes.endTest("demo.ProbeCaller#tJarUrlResource", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tUrlConnConnect");
            try {
                java.net.URLConnection conn = new java.net.URL("jar:" + dummyJar.toUri() + "!/demo/CoreKt.class")
                        .openConnection();
                callerCls.getMethod("callUrlConnConnect", java.net.URLConnection.class).invoke(null, conn);
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tUrlConnConnect", true, 100L);

            // Case 9: MethodType.fromMethodDescriptorString("(Ldemo/CoreKt;)V", loader)
            AxiomProbes.beginTest("demo.ProbeCaller#tMethodTypeDesc");
            try {
                callerCls.getMethod("callMethodTypeDesc", String.class, ClassLoader.class)
                        .invoke(null, "(Ldemo/CoreKt;)V", myLoaderInstance);
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tMethodTypeDesc", true, 100L);

            // Case 10: jar:.../a.txt + getHeaderField("content-length") -> taints (exposes enclosing JAR size)
            AxiomProbes.beginTest("demo.ProbeCaller#tJarHeaderMeta");
            java.net.URLConnection jarMetaConn = new java.net.URL("jar:" + dummyJar.toUri() + "!/a.txt")
                    .openConnection();
            callerCls.getMethod("callUrlConnHeaderField", java.net.URLConnection.class, String.class)
                    .invoke(null, jarMetaConn, "content-length");
            AxiomProbes.endTest("demo.ProbeCaller#tJarHeaderMeta", true, 100L);

            // Case 11: file:.../dummy.jar + openStream() (raw JAR read, e.g. CodeSource.getLocation().openStream())
            AxiomProbes.beginTest("demo.ProbeCaller#tRawJarFileUrl");
            try (java.io.InputStream in = (java.io.InputStream) callerCls.getMethod("callUrlOpenStream", java.net.URL.class)
                    .invoke(null, dummyJar.toUri().toURL())) {
                assertNotNull(in);
            }
            AxiomProbes.endTest("demo.ProbeCaller#tRawJarFileUrl", true, 100L);

            // Case 12: Reflective Method.invoke on ClassLoader#loadClass (tainted) vs String#length (sealed)
            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveLoadClass");
            java.lang.reflect.Method loadClassMethod = ClassLoader.class.getMethod("loadClass", String.class);
            try {
                callerCls.getMethod("callReflectiveInvoke",
                                java.lang.reflect.Method.class, Object.class, Object[].class)
                        .invoke(null, loadClassMethod, myLoaderInstance, new Object[] {"demo.CoreKt"});
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveLoadClass", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveBenign");
            java.lang.reflect.Method strLenMethod = String.class.getMethod("length");
            Object lenResult = callerCls.getMethod("callReflectiveInvoke",
                            java.lang.reflect.Method.class, Object.class, Object[].class)
                    .invoke(null, strLenMethod, "hello", new Object[0]);
            assertEquals(5, lenResult);
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveBenign", true, 100L);

            // Case 13: Custom URLConnection overriding getURL() with a throwing/counting override
            // Must NOT invoke getURL() in the probe, must allow connect() to run, and must taint!
            java.util.concurrent.atomic.AtomicInteger getUrlCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger connectCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.net.URLConnection customConn = new java.net.URLConnection(new java.net.URL("https://example.invalid/")) {
                @Override
                public java.net.URL getURL() {
                    getUrlCalls.incrementAndGet();
                    throw new IllegalStateException("probe must never call overridden getURL()");
                }

                @Override
                public void connect() {
                    connectCalls.incrementAndGet();
                }
            };
            AxiomProbes.beginTest("demo.ProbeCaller#tCustomUrlConn");
            callerCls.getMethod("callUrlConnConnect", java.net.URLConnection.class).invoke(null, customConn);
            AxiomProbes.endTest("demo.ProbeCaller#tCustomUrlConn", true, 100L);
            assertEquals(0, getUrlCalls.get(), "Probe must not invoke overridden URLConnection.getURL()");
            assertEquals(1, connectCalls.get(), "Original URLConnection.connect() must execute once");

            // Case 14: Reflective interface dispatch on ClassLoader (tainted) vs non-ClassLoader (sealed)
            java.lang.reflect.Method ifaceLoadMethod = loaderApiCls.getMethod("loadClass", String.class);
            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveIfaceLoader");
            try {
                callerCls.getMethod("callReflectiveInvoke",
                                java.lang.reflect.Method.class, Object.class, Object[].class)
                        .invoke(null, ifaceLoadMethod, myLoaderInstance, new Object[] {"demo.CoreKt"});
            } catch (Exception ignored) {}
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveIfaceLoader", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveIfaceNonLoader");
            callerCls.getMethod("callReflectiveInvoke",
                            java.lang.reflect.Method.class, Object.class, Object[].class)
                    .invoke(null, ifaceLoadMethod, fakeLoaderApiInstance, new Object[] {"demo.NotAClassLoader"});
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveIfaceNonLoader", true, 100L);

            // Case 15: Files.size(jarPath) and File.length() on .jar (tainted) vs plain .txt (sealed)
            Path plainTxt = tmp.resolve("plain.txt");
            Files.writeString(plainTxt, "hello");
            AxiomProbes.beginTest("demo.ProbeCaller#tFilesSizeJar");
            long jarSz = (Long) callerCls.getMethod("callFilesSize", Path.class).invoke(null, dummyJar);
            assertTrue(jarSz > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tFilesSizeJar", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tFileLengthJar");
            long jarLen = (Long) callerCls.getMethod("callFileLength", File.class).invoke(null, dummyJar.toFile());
            assertTrue(jarLen > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tFileLengthJar", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tFilesSizeTxt");
            long txtSz = (Long) callerCls.getMethod("callFilesSize", Path.class).invoke(null, plainTxt);
            assertEquals(5L, txtSz);
            AxiomProbes.endTest("demo.ProbeCaller#tFilesSizeTxt", true, 100L);

            // Case 16: Non-ASCII + percent-encoded jar URL must not throw ArrayIndexOutOfBoundsException
            AxiomProbes.beginTest("demo.ProbeCaller#tJarUrlUnicodePercent");
            java.net.URL unicodeJarUrl = new java.net.URL("jar:" + dummyJar.toUri() + "!/漢字%41x");
            AxiomProbes.taintIfArchiveUrl(unicodeJarUrl, false, "ARCHIVE_ENUMERATION:unicode");
            AxiomProbes.endTest("demo.ProbeCaller#tJarUrlUnicodePercent", true, 100L);

            // Case 17: URLConnection subclass with unrelated method referencing an absent optional type
            // (getDeclaredMethods() throws NoClassDefFoundError) -> connect() must succeed & taint!
            byte[] missingDepConnBytes = urlConnWithMissingDepBytes("demo/MissingDepUrlConn");
            Class<?> missingDepConnCls = (Class<?>) defineMethod.invoke(
                    probeLoader, "demo.MissingDepUrlConn", missingDepConnBytes);
            java.net.URLConnection missingDepConn = (java.net.URLConnection) missingDepConnCls
                    .getDeclaredConstructor(java.net.URL.class)
                    .newInstance(new java.net.URL("https://example.invalid/"));
            AxiomProbes.beginTest("demo.ProbeCaller#tMissingDepUrlConn");
            callerCls.getMethod("callUrlConnConnect", java.net.URLConnection.class).invoke(null, missingDepConn);
            AxiomProbes.endTest("demo.ProbeCaller#tMissingDepUrlConn", true, 100L);
            assertEquals(1, missingDepConnCls.getField("connectedCount").getInt(missingDepConn),
                    "connect() must still execute even when getDeclaredMethods() throws NoClassDefFoundError");

            // Case 18: Files.copy(jar, OutputStream), Files.getFileAttributeView(jar, ...),
            // FileChannel.open(jar), AsynchronousFileChannel.open(jar, Set, Executor), direct RandomAccessFile
            AxiomProbes.beginTest("demo.ProbeCaller#tFilesCopyJar");
            long copied = (Long) callerCls.getMethod("callFilesCopy", Path.class, java.io.OutputStream.class)
                    .invoke(null, dummyJar, java.io.OutputStream.nullOutputStream());
            assertTrue(copied > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tFilesCopyJar", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tAttrViewJar");
            long attrSz = (Long) callerCls.getMethod("callFileAttrViewSize", Path.class).invoke(null, dummyJar);
            assertTrue(attrSz > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tAttrViewJar", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tAsyncChannelJar");
            long asyncSz = (Long) callerCls.getMethod("callAsyncChannelSize", Path.class).invoke(null, dummyJar);
            assertTrue(asyncSz > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tAsyncChannelJar", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tDirectRafJar");
            long rafLen = (Long) callerCls.getMethod("callDirectRandomAccessFile", File.class)
                    .invoke(null, dummyJar.toFile());
            assertTrue(rafLen > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tDirectRafJar", true, 100L);

            // Case 19: Reflective Constructor.newInstance on RandomAccessFile (tainted) vs StringBuilder (sealed)
            java.lang.reflect.Constructor<?> rafCtor = java.io.RandomAccessFile.class.getConstructor(File.class, String.class);
            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveRafCtor");
            try (java.io.RandomAccessFile raf = (java.io.RandomAccessFile) callerCls
                    .getMethod("callReflectiveCtor", java.lang.reflect.Constructor.class, Object[].class)
                    .invoke(null, rafCtor, new Object[] {dummyJar.toFile(), "r"})) {
                assertTrue(raf.length() > 0);
            }
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveRafCtor", true, 100L);

            java.lang.reflect.Constructor<?> sbCtor = StringBuilder.class.getConstructor(String.class);
            AxiomProbes.beginTest("demo.ProbeCaller#tReflectiveBenignCtor");
            Object sb = callerCls.getMethod("callReflectiveCtor", java.lang.reflect.Constructor.class, Object[].class)
                    .invoke(null, sbCtor, new Object[] {"ok"});
            assertEquals("ok", sb.toString());
            AxiomProbes.endTest("demo.ProbeCaller#tReflectiveBenignCtor", true, 100L);

            // Case 20: Custom File subclass overriding getPath() & length() -> probe must NOT call getPath(), must taint!
            java.util.concurrent.atomic.AtomicInteger getPathCalls = new java.util.concurrent.atomic.AtomicInteger();
            File customFile = new File(plainTxt.toString()) {
                @Override
                public String getPath() {
                    getPathCalls.incrementAndGet();
                    throw new IllegalStateException("probe must not call overridden File.getPath()");
                }

                @Override
                public long length() {
                    return 42L;
                }
            };
            AxiomProbes.beginTest("demo.ProbeCaller#tCustomFileSubclass");
            long customLen = (Long) callerCls.getMethod("callFileLength", File.class).invoke(null, customFile);
            assertEquals(42L, customLen);
            AxiomProbes.endTest("demo.ProbeCaller#tCustomFileSubclass", true, 100L);
            assertEquals(0, getPathCalls.get(), "Probe must not invoke overridden File.getPath()");

            // Case 21: Subclass-owned INVOKEVIRTUAL demo/MyFile.length()J (bytecode names subclass, not java/io/File)
            Object myFileInstance = myFileCls.getDeclaredConstructor(String.class).newInstance(dummyJar.toString());
            AxiomProbes.beginTest("demo.ProbeCaller#tMyFileSubclassLength");
            long myFileLen = (Long) callerCls.getMethod("callMyFileLength", myFileCls).invoke(null, myFileInstance);
            assertTrue(myFileLen > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tMyFileSubclassLength", true, 100L);

            // Case 22: Files.find and Files.walkFileTree (expose BasicFileAttributes.size/lastModifiedTime)
            AxiomProbes.beginTest("demo.ProbeCaller#tFilesFind");
            long foundCnt = (Long) callerCls.getMethod("callFilesFind", Path.class).invoke(null, tmp);
            assertTrue(foundCnt >= 1);
            AxiomProbes.endTest("demo.ProbeCaller#tFilesFind", true, 100L);

            AxiomProbes.beginTest("demo.ProbeCaller#tFilesWalkTree");
            callerCls.getMethod("callFilesWalkTree", Path.class, java.nio.file.FileVisitor.class)
                    .invoke(null, tmp, new java.nio.file.SimpleFileVisitor<Path>() {});
            AxiomProbes.endTest("demo.ProbeCaller#tFilesWalkTree", true, 100L);

            // Case 23: LDC CONSTANT_MethodHandle (RandomAccessFile.<init>) + MethodHandle.invokeExact
            AxiomProbes.beginTest("demo.ProbeCaller#tLdcCtorHandle");
            long ldcRafLen = (Long) callerCls.getMethod("callLdcRafCtor", File.class).invoke(null, dummyJar.toFile());
            assertTrue(ldcRafLen > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tLdcCtorHandle", true, 100L);

            // Case 24: recordFileRead on custom File subclass must taint without invoking toPath()/getPath()
            AxiomProbes.beginTest("demo.ProbeCaller#tRecordFileReadCustomFile");
            AxiomProbes.recordFileRead(customFile, "demo/ProbeCaller#read");
            AxiomProbes.endTest("demo.ProbeCaller#tRecordFileReadCustomFile", true, 100L);
            assertEquals(0, getPathCalls.get(), "recordFileRead must not invoke overridden File.getPath()");

            // Case 25: Files.readAllBytes on a .jar under java.io.tmpdir must still taint (not exempted as scratch)
            AxiomProbes.beginTest("demo.ProbeCaller#tReadAllBytesTmpJar");
            byte[] rawJarBytes = (byte[]) callerCls.getMethod("callFilesReadAllBytes", Path.class)
                    .invoke(null, dummyJar);
            assertTrue(rawJarBytes.length > 0);
            AxiomProbes.endTest("demo.ProbeCaller#tReadAllBytesTmpJar", true, 100L);

            // Case 26: Deeply nested DAG ConstantDynamic (9 levels x 3 shared refs) must NOT trigger
            // MethodTooLargeException, must emit a single taint, and must execute cleanly
            AxiomProbes.beginTest("demo.ProbeCaller#tDeepCondy");
            Object condyResult = callerCls.getMethod("callDeepCondy").invoke(null);
            assertNotNull(condyResult);
            AxiomProbes.endTest("demo.ProbeCaller#tDeepCondy", true, 100L);
        } finally {
            AxiomProbes.configureRecorderCapability(0);
            AxiomProbes.reset();
        }

        List<String> lines = Files.readAllLines(witnessFile, StandardCharsets.UTF_8);
        assertFalse(lines.get(0).contains("\"rec_v\""), "Unregistered capability must omit rec_v: " + lines.get(0));
        String jsonl = String.join("\n", lines);
        assertTrue(jsonl.contains("\"rec_v\":" + AxiomProbes.RECORDER_CAPABILITY_VERSION),
                "Registered v2 witness JSONL must include rec_v: " + jsonl);
        assertTrue(jsonl.contains("CLASS|demo.NonExistent|"),
                "MyLoader.loadClass must record CLASS lookup: " + jsonl);
        assertTrue(jsonl.contains("CLASSPATH_RESOURCE_LOOKUP") || jsonl.contains("RES|demo/NonExistent.class|"),
                "ClassLoader.resources must record/taint lookup: " + jsonl);
        assertTrue(jsonl.contains("REFLECTION_METHOD_HANDLE:java/lang/Class#forName"),
                "Class::forName method ref must taint: " + jsonl);
        assertTrue(jsonl.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callJarStream"),
                "JarFile.stream() must taint: " + jsonl);
        assertTrue(jsonl.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callJarGetEntry"),
                "JarFile.getJarEntry() must taint: " + jsonl);
        assertTrue(jsonl.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callZipGetInputStream"),
                "ZipFile.getInputStream(new ZipEntry) must taint: " + jsonl);
        assertTrue(jsonl.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callMyZipGetEntry"),
                "ZipFile subclass getEntry must taint: " + jsonl);
        assertTrue(jsonl.contains("CLASSPATH_RESOURCE_LOOKUP:demo/ProbeCaller#callUrlFindResource"),
                "URLClassLoader.findResource must taint: " + jsonl);
        assertTrue(jsonl.contains("CLASSPATH_RESOURCE_LOOKUP:demo/ProbeCaller#callModuleGetResource"),
                "Module.getResourceAsStream must taint: " + jsonl);
        assertTrue(jsonl.contains("CLASS|demo.ViaInterface|"),
                "Interface-dispatched ClassLoader.loadClass must record CLASS lookup: " + jsonl);
        String nonLoaderLine = lines.stream().filter(l -> l.contains("tInterfaceNonLoader")).findFirst().orElseThrow();
        assertTrue(nonLoaderLine.contains("\"sealed\":true") && !nonLoaderLine.contains("demo.NotAClassLoader"),
                "Non-ClassLoader interface impl must stay sealed with no lookup: " + nonLoaderLine);
        String superLine = lines.stream().filter(l -> l.contains("tSuperGetResource")).findFirst().orElseThrow();
        assertTrue(superLine.contains("CLASSPATH_RESOURCE_LOOKUP:demo/MyLoader#getResource"),
                "super.getResource(name) must taint conservatively without recursing: " + superLine);
        String jarUrlClassLine = lines.stream().filter(l -> l.contains("tJarUrlClass")).findFirst().orElseThrow();
        assertTrue(jarUrlClassLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlOpenStream"),
                "jar: URL openStream on .class entry must taint: " + jarUrlClassLine);
        String jarUrlResLine = lines.stream().filter(l -> l.contains("tJarUrlResource")).findFirst().orElseThrow();
        assertTrue(jarUrlResLine.contains("\"sealed\":true"),
                "jar: URL openStream on non-class resource must stay sealed: " + jarUrlResLine);
        String urlConnLine = lines.stream().filter(l -> l.contains("tUrlConnConnect")).findFirst().orElseThrow();
        assertTrue(urlConnLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlConnConnect"),
                "URLConnection.connect() on jar .class URL must taint: " + urlConnLine);
        String mtLine = lines.stream().filter(l -> l.contains("tMethodTypeDesc")).findFirst().orElseThrow();
        assertTrue(mtLine.contains("REFLECTION_CLASS_LOAD:demo/ProbeCaller#callMethodTypeDesc"),
                "MethodType.fromMethodDescriptorString must taint: " + mtLine);
        String jarMetaLine = lines.stream().filter(l -> l.contains("tJarHeaderMeta")).findFirst().orElseThrow();
        assertTrue(jarMetaLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlConnHeaderField"),
                "jar: URLConnection header metadata read must taint even on non-class entry: " + jarMetaLine);
        String rawJarLine = lines.stream().filter(l -> l.contains("tRawJarFileUrl")).findFirst().orElseThrow();
        assertTrue(rawJarLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlOpenStream"),
                "file: URL openStream on .jar archive must taint: " + rawJarLine);
        String reflLoadLine = lines.stream().filter(l -> l.contains("tReflectiveLoadClass")).findFirst().orElseThrow();
        assertTrue(reflLoadLine.contains("REFLECTION_LOOKUP_METHOD:java.lang.ClassLoader#loadClass"),
                "Method.invoke on ClassLoader#loadClass must taint: " + reflLoadLine);
        String reflBenignLine = lines.stream().filter(l -> l.contains("tReflectiveBenign")).findFirst().orElseThrow();
        assertTrue(reflBenignLine.contains("\"sealed\":true"),
                "Method.invoke on benign String#length must stay sealed: " + reflBenignLine);
        String customConnLine = lines.stream().filter(l -> l.contains("tCustomUrlConn")).findFirst().orElseThrow();
        assertTrue(customConnLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlConnConnect"),
                "Custom URLConnection overriding getURL() must taint without calling getURL(): " + customConnLine);
        String reflIfaceLine = lines.stream().filter(l -> l.contains("tReflectiveIfaceLoader")).findFirst().orElseThrow();
        assertTrue(reflIfaceLine.contains("REFLECTION_LOOKUP_METHOD:demo.MyLoader#loadClass"),
                "Reflective interface Method.invoke on ClassLoader receiver must taint: " + reflIfaceLine);
        String reflIfaceNonLine = lines.stream().filter(l -> l.contains("tReflectiveIfaceNonLoader")).findFirst().orElseThrow();
        assertTrue(reflIfaceNonLine.contains("\"sealed\":true"),
                "Reflective interface Method.invoke on non-ClassLoader receiver must stay sealed: " + reflIfaceNonLine);
        String filesSizeJarLine = lines.stream().filter(l -> l.contains("tFilesSizeJar")).findFirst().orElseThrow();
        assertTrue(filesSizeJarLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFilesSize"),
                "Files.size(jarPath) must taint: " + filesSizeJarLine);
        String fileLenJarLine = lines.stream().filter(l -> l.contains("tFileLengthJar")).findFirst().orElseThrow();
        assertTrue(fileLenJarLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFileLength"),
                "File.length() on .jar must taint: " + fileLenJarLine);
        String filesSizeTxtLine = lines.stream().filter(l -> l.contains("tFilesSizeTxt")).findFirst().orElseThrow();
        assertTrue(filesSizeTxtLine.contains("\"sealed\":true"),
                "Files.size(plainTxt) must stay sealed: " + filesSizeTxtLine);
        String unicodeLine = lines.stream().filter(l -> l.contains("tJarUrlUnicodePercent")).findFirst().orElseThrow();
        assertTrue(unicodeLine.contains("\"sealed\":true"),
                "Non-ASCII percent-encoded non-class jar URL must decode cleanly without throwing: " + unicodeLine);
        String missingDepLine = lines.stream().filter(l -> l.contains("tMissingDepUrlConn")).findFirst().orElseThrow();
        assertTrue(missingDepLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callUrlConnConnect"),
                "URLConnection with missing optional dep in unrelated method must taint without throwing: " + missingDepLine);
        String copyJarLine = lines.stream().filter(l -> l.contains("tFilesCopyJar")).findFirst().orElseThrow();
        assertTrue(copyJarLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFilesCopy"),
                "Files.copy(jar, OutputStream) must taint: " + copyJarLine);
        String attrViewLine = lines.stream().filter(l -> l.contains("tAttrViewJar")).findFirst().orElseThrow();
        assertTrue(attrViewLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFileAttrViewSize"),
                "Files.getFileAttributeView(jar, ...) must taint: " + attrViewLine);
        String asyncChLine = lines.stream().filter(l -> l.contains("tAsyncChannelJar")).findFirst().orElseThrow();
        assertTrue(asyncChLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callAsyncChannelSize"),
                "AsynchronousFileChannel.open(jar, Set, Executor, ...) must taint: " + asyncChLine);
        String directRafLine = lines.stream().filter(l -> l.contains("tDirectRafJar")).findFirst().orElseThrow();
        assertTrue(directRafLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callDirectRandomAccessFile"),
                "Direct new RandomAccessFile(jar, r) must taint: " + directRafLine);
        String reflRafLine = lines.stream().filter(l -> l.contains("tReflectiveRafCtor")).findFirst().orElseThrow();
        assertTrue(reflRafLine.contains("REFLECTION_LOOKUP_CTOR:java.io.RandomAccessFile"),
                "Reflective RandomAccessFile Constructor.newInstance must taint: " + reflRafLine);
        String reflBenignCtorLine = lines.stream().filter(l -> l.contains("tReflectiveBenignCtor")).findFirst().orElseThrow();
        assertTrue(reflBenignCtorLine.contains("\"sealed\":true"),
                "Reflective benign StringBuilder Constructor.newInstance must stay sealed: " + reflBenignCtorLine);
        String customFileLine = lines.stream().filter(l -> l.contains("tCustomFileSubclass")).findFirst().orElseThrow();
        assertTrue(customFileLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFileLength"),
                "Custom File subclass must taint without invoking getPath(): " + customFileLine);
        String myFileLenLine = lines.stream().filter(l -> l.contains("tMyFileSubclassLength")).findFirst().orElseThrow();
        assertTrue(myFileLenLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callMyFileLength"),
                "Subclass-owned MyFile.length() must taint: " + myFileLenLine);
        String findLine = lines.stream().filter(l -> l.contains("tFilesFind")).findFirst().orElseThrow();
        assertTrue(findLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFilesFind"),
                "Files.find must taint: " + findLine);
        String walkTreeLine = lines.stream().filter(l -> l.contains("tFilesWalkTree")).findFirst().orElseThrow();
        assertTrue(walkTreeLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFilesWalkTree"),
                "Files.walkFileTree must taint: " + walkTreeLine);
        String ldcCtorLine = lines.stream().filter(l -> l.contains("tLdcCtorHandle")).findFirst().orElseThrow();
        assertTrue(ldcCtorLine.contains("REFLECTION_METHOD_HANDLE:java/io/RandomAccessFile#<init>"),
                "LDC CONSTANT_MethodHandle for RandomAccessFile.<init> must taint: " + ldcCtorLine);
        String recCustomFileLine = lines.stream().filter(l -> l.contains("tRecordFileReadCustomFile")).findFirst().orElseThrow();
        assertTrue(recCustomFileLine.contains("FILESYSTEM_READ:demo/ProbeCaller#read"),
                "recordFileRead on custom File subclass must taint without calling overrides: " + recCustomFileLine);
        String tmpJarReadLine = lines.stream().filter(l -> l.contains("tReadAllBytesTmpJar")).findFirst().orElseThrow();
        assertTrue(tmpJarReadLine.contains("ARCHIVE_ENUMERATION:demo/ProbeCaller#callFilesReadAllBytes"),
                "Files.readAllBytes on a .jar under java.io.tmpdir must taint: " + tmpJarReadLine);
        String deepCondyLine = lines.stream().filter(l -> l.contains("tDeepCondy")).findFirst().orElseThrow();
        assertTrue(deepCondyLine.contains("REFLECTION_METHOD_HANDLE:CONSTANT_DYNAMIC_DEPTH:demo/ProbeCaller#callDeepCondy"),
                "Deeply nested ConstantDynamic (> depth 8) must fail closed with taint: " + deepCondyLine);
    }

    @Test
    void multiChunkDeltaShrinkageDuplicateEntryRemovalAndClassesDirDiagnostics() throws Exception {
        Path repo = tmp.resolve("repo-extra");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");

        byte[] coreV1 = coreClassBytes(false, 2);
        byte[] extraCls = publicClassBytes("demo/Removable");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeBytes(coreClasses.resolve("demo/Removable.class"), extraCls);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/Removable.class", extraCls));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));

        Path manifest = tmp.resolve("extra.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Path witnessDir = tmp.resolve("extra-w");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#t1", List.of("H:demo/AppTest", "M:demo/AppTest#t1()V")));

        Path golden = tmp.resolve("extra.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 1. Removing a class from module JAR -> conservative + reports `-1 removed: demo/Removable`
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        AxiomMain.SelectionResult removedRes = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), removedRes.toRun());
        TaskEnvironmentAnalysis.TaskChangeDetail remDetail = removedRes.taskChanges().values().iterator().next();
        assertFalse(remDetail.narrowed());
        assertEquals(List.of("demo/Removable"), remDetail.changes().get(0).removedClasses());

        // 2. Adding a class to REPO_CLASSES_DIR -> conservative + reports CLASSES_DIR_INVENTORY
        writeJar(coreJar, orderedMap("demo/Core.class", coreV1, "demo/Removable.class", extraCls));
        byte[] testFacade = privateConstFileFacadeBytes("demo/TestFacadeKt", "K", "v");
        writeBytes(appTestClasses.resolve("demo/TestFacadeKt.class"), testFacade);
        AxiomMain.SelectionResult dirRes = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("demo.AppTest#t1"), dirRes.toRun(),
                "REPO_CLASSES_DIR addition must stay conservative");
        TaskEnvironmentAnalysis.TaskChangeDetail dirDetail = dirRes.taskChanges().values().iterator().next();
        assertFalse(dirDetail.narrowed());
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.CLASSES_DIR_INVENTORY, dirDetail.changes().get(0).category());
        assertEquals(List.of("demo/TestFacadeKt"), dirDetail.changes().get(0).addedClasses());
        Files.deleteIfExists(appTestClasses.resolve("demo/TestFacadeKt.class"));

        // 3. Multi-chunk metadata encoding, end-to-end decode via computeSelection, & chunk shrinkage
        TreeMap<String, Integer> hugeInv = new TreeMap<>();
        for (int i = 0; i < 6000; i++) {
            hugeInv.put("com/example/very/long/package/segment/number" + (i % 97) + "/GeneratedClassName_" + i + "_" + Integer.toHexString(i * 0x9E3779B9), 1);
        }
        String hugeDigest = TaskEnvironments.hashInventory(hugeInv);
        Map<String, String> hugeMeta = TaskEnvironmentAnalysis.encodeAllMetadata(
                Map.of(), Map.of("core/classes.jar", new TaskEnvironmentAnalysis.EntrySnapshot(hugeDigest, hugeInv)));
        assertTrue(hugeMeta.size() >= 2, "Expected multi-chunk metadata (>= 2 chunks), got " + hugeMeta.size());

        TreeMap<String, Integer> smallInv = new TreeMap<>();
        smallInv.put("demo/Core", 1);
        String smallDigest = TaskEnvironments.hashInventory(smallInv);
        Map<String, String> smallMeta = TaskEnvironmentAnalysis.encodeAllMetadata(
                Map.of(), Map.of("core/classes.jar", new TaskEnvironmentAnalysis.EntrySnapshot(smallDigest, smallInv)));
        assertEquals(1, smallMeta.size());

        AxiomMain.GoldenStore storeHuge = new AxiomMain.GoldenStore(hugeMeta, Map.of());
        AxiomMain.GoldenStore storeSmall = new AxiomMain.GoldenStore(smallMeta, Map.of());
        AxiomBinaryStore.CommitDelta shrinkDelta = AxiomBinaryStore.computeDelta("s1", "s2", storeHuge, storeSmall);
        AxiomMain.GoldenStore shrunk = AxiomBinaryStore.applyDelta(storeHuge, shrinkDelta);
        assertEquals(smallMeta, shrunk.atoms(), "Tail chunks must be removed cleanly on delta shrinkage");
    }

    // ---- Bytecode & fixture helpers ---------------------------------------------------------

    private static byte[] coreClassBytes(boolean withJobMethod, int unusedReturn) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                "demo/Core", null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor val = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "value", "()I", null, null);
        val.visitCode();
        val.visitInsn(Opcodes.ICONST_1);
        val.visitInsn(Opcodes.IRETURN);
        val.visitMaxs(1, 1);
        val.visitEnd();

        MethodVisitor unused = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "unused", "()I", null, null);
        unused.visitCode();
        unused.visitIntInsn(Opcodes.BIPUSH, unusedReturn);
        unused.visitInsn(Opcodes.IRETURN);
        unused.visitMaxs(1, 1);
        unused.visitEnd();

        if (withJobMethod) {
            MethodVisitor job = cw.visitMethod(
                    Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "job", "()Lkotlin/jvm/functions/Function1;", null, null);
            job.visitCode();
            job.visitInsn(Opcodes.ACONST_NULL);
            job.visitInsn(Opcodes.ARETURN);
            job.visitMaxs(1, 1);
            job.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** Exact shape kotlinc 2.x emits for `private const val <fieldName> = "<value>"`. */
    private static byte[] privateConstFileFacadeBytes(String internalName, String fieldName, String value) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object", null);
        AnnotationVisitor meta = cw.visitAnnotation("Lkotlin/Metadata;", true);
        meta.visit("k", 2);
        meta.visitEnd();
        FieldVisitor fv = cw.visitField(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                fieldName, "Ljava/lang/String;", null, value);
        fv.visitAnnotation("Lorg/jetbrains/annotations/NotNull;", false).visitEnd();
        fv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** Exact shape kotlinc 2.x emits for a suspend lambda enclosed by owner#method. */
    private static byte[] suspendLambdaBytes(String internalName, String outerOwner, String outerName, String outerDesc) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "kotlin/coroutines/jvm/internal/SuspendLambda",
                new String[] {"kotlin/jvm/functions/Function1"});
        cw.visitOuterClass(outerOwner, outerName, outerDesc);
        AnnotationVisitor meta = cw.visitAnnotation("Lkotlin/Metadata;", true);
        meta.visit("k", 3);
        meta.visitEnd();
        cw.visitAnnotation("Lkotlin/coroutines/jvm/internal/DebugMetadata;", true).visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
                "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] publicClassBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "hi", "()I", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void writeTestClass(Path dir, String internalName, List<String> methods) throws IOException {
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
        writeBytes(dir.resolve(internalName + ".class"), cw.toByteArray());
    }

    private static void writeBytes(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    private static Path writeJar(Path jarFile, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                jos.putNextEntry(new JarEntry(e.getKey()));
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarFile;
    }

    private static void packDirIntoJar(Path dir, Path jarFile) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                entries.put(dir.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
            }
        }
        writeJar(jarFile, entries);
    }

    private static void cleanDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            List<Path> all = walk.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : all) Files.deleteIfExists(p);
        }
    }

    private static void compileKotlin(String kotlinc, Path ktFile, Path outDir) throws Exception {
        Files.createDirectories(outDir);
        Process p = new ProcessBuilder(kotlinc, ktFile.toString(), "-d", outDir.toString())
                .redirectErrorStream(true)
                .start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "kotlinc failed:\n" + output);
    }

    private static String findOnPath(String cmd) {
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                Path candidate = Path.of(dir, cmd);
                if (Files.isExecutable(candidate)) return candidate.toString();
            }
        }
        Path brew = Path.of("/opt/homebrew/bin", cmd);
        return Files.isExecutable(brew) ? brew.toString() : null;
    }

    private static Map<String, byte[]> orderedMap(Object... kv) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (byte[]) kv[i + 1]);
        }
        return m;
    }

    private static byte[] javaSubclassOfKotlinLambdaWithoutMetadata(
            String internalName, String outerOwner, String outerName, String outerDesc) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "kotlin/jvm/internal/Lambda",
                new String[] {"kotlin/jvm/functions/Function1"});
        cw.visitOuterClass(outerOwner, outerName, outerDesc);
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] loaderApiInterfaceBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                internalName, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", null,
                new String[] {"java/lang/ClassNotFoundException"}).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] nonLoaderApiImplBytes(String internalName, String ifaceInternal) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object",
                new String[] {ifaceInternal});
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", null, null);
        m.visitCode();
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(1, 2);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] customLoaderSubclassBytes(String internalName, String ifaceInternal) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/ClassLoader",
                new String[] {ifaceInternal});
        cw.visitField(Opcodes.ACC_PUBLIC, "getResourceCalls", "I", null, null).visitEnd();
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/ClassLoader", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        // Stateful override getResource(String) incrementing getResourceCalls and calling super.getResource(name)
        MethodVisitor gr = cw.visitMethod(Opcodes.ACC_PUBLIC, "getResource",
                "(Ljava/lang/String;)Ljava/net/URL;", null, null);
        gr.visitCode();
        gr.visitVarInsn(Opcodes.ALOAD, 0);
        gr.visitInsn(Opcodes.DUP);
        gr.visitFieldInsn(Opcodes.GETFIELD, internalName, "getResourceCalls", "I");
        gr.visitInsn(Opcodes.ICONST_1);
        gr.visitInsn(Opcodes.IADD);
        gr.visitFieldInsn(Opcodes.PUTFIELD, internalName, "getResourceCalls", "I");
        gr.visitVarInsn(Opcodes.ALOAD, 0);
        gr.visitVarInsn(Opcodes.ALOAD, 1);
        gr.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/ClassLoader", "getResource",
                "(Ljava/lang/String;)Ljava/net/URL;", false);
        gr.visitInsn(Opcodes.ARETURN);
        gr.visitMaxs(3, 2);
        gr.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] customZipSubclassBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/util/zip/ZipFile", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/io/File;)V", null,
                new String[] {"java/io/IOException"});
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/zip/ZipFile", "<init>", "(Ljava/io/File;)V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(2, 2);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] customFileSubclassBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/io/File", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(2, 2);
        init.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] probeCallerBytes(
            String internalName, String myLoaderInternal, String loaderApiInternal,
            String myZipInternal, String myFileInternal) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);

        // callMyLoader(MyLoader, String) -> Class
        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callMyLoader",
                "(L" + myLoaderInternal + ";Ljava/lang/String;)Ljava/lang/Class;", null,
                new String[] {"java/lang/ClassNotFoundException"});
        m1.visitCode();
        m1.visitVarInsn(Opcodes.ALOAD, 0);
        m1.visitVarInsn(Opcodes.ALOAD, 1);
        m1.visitMethodInsn(Opcodes.INVOKEVIRTUAL, myLoaderInternal, "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        m1.visitInsn(Opcodes.ARETURN);
        m1.visitMaxs(0, 0);
        m1.visitEnd();

        // callResources(ClassLoader, String) -> long
        MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callResources",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)J", null, null);
        m2.visitCode();
        m2.visitVarInsn(Opcodes.ALOAD, 0);
        m2.visitVarInsn(Opcodes.ALOAD, 1);
        m2.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "resources",
                "(Ljava/lang/String;)Ljava/util/stream/Stream;", false);
        m2.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "count", "()J", true);
        m2.visitInsn(Opcodes.LRETURN);
        m2.visitMaxs(0, 0);
        m2.visitEnd();

        // callClassForNameRef() -> Object (invokedynamic referencing Class::forName)
        MethodVisitor m3 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callClassForNameRef",
                "()Ljava/lang/Object;", null, null);
        m3.visitCode();
        Handle bsm = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                        + "Ljava/lang/invoke/CallSite;", false);
        Handle target = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/Class", "forName",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        m3.visitInvokeDynamicInsn("apply", "()Ljava/util/function/Function;", bsm,
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"),
                target,
                Type.getMethodType("(Ljava/lang/String;)Ljava/lang/Class;"));
        m3.visitInsn(Opcodes.ARETURN);
        m3.visitMaxs(0, 0);
        m3.visitEnd();

        // callJarStream(JarFile) -> long
        MethodVisitor m4 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callJarStream",
                "(Ljava/util/jar/JarFile;)J", null, null);
        m4.visitCode();
        m4.visitVarInsn(Opcodes.ALOAD, 0);
        m4.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/jar/JarFile", "stream",
                "()Ljava/util/stream/Stream;", false);
        m4.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "count", "()J", true);
        m4.visitInsn(Opcodes.LRETURN);
        m4.visitMaxs(0, 0);
        m4.visitEnd();

        // callJarGetEntry(JarFile, String) -> Object
        MethodVisitor m5 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callJarGetEntry",
                "(Ljava/util/jar/JarFile;Ljava/lang/String;)Ljava/lang/Object;", null, null);
        m5.visitCode();
        m5.visitVarInsn(Opcodes.ALOAD, 0);
        m5.visitVarInsn(Opcodes.ALOAD, 1);
        m5.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/jar/JarFile", "getJarEntry",
                "(Ljava/lang/String;)Ljava/util/jar/JarEntry;", false);
        m5.visitInsn(Opcodes.ARETURN);
        m5.visitMaxs(0, 0);
        m5.visitEnd();

        // callZipGetInputStream(ZipFile, String) -> InputStream
        MethodVisitor m6 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callZipGetInputStream",
                "(Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/io/InputStream;", null,
                new String[] {"java/io/IOException"});
        m6.visitCode();
        m6.visitVarInsn(Opcodes.ALOAD, 0);
        m6.visitTypeInsn(Opcodes.NEW, "java/util/zip/ZipEntry");
        m6.visitInsn(Opcodes.DUP);
        m6.visitVarInsn(Opcodes.ALOAD, 1);
        m6.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/zip/ZipEntry", "<init>", "(Ljava/lang/String;)V", false);
        m6.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/zip/ZipFile", "getInputStream",
                "(Ljava/util/zip/ZipEntry;)Ljava/io/InputStream;", false);
        m6.visitInsn(Opcodes.ARETURN);
        m6.visitMaxs(0, 0);
        m6.visitEnd();

        // callMyZipGetEntry(MyZip, String) -> Object
        MethodVisitor m7 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callMyZipGetEntry",
                "(L" + myZipInternal + ";Ljava/lang/String;)Ljava/lang/Object;", null, null);
        m7.visitCode();
        m7.visitVarInsn(Opcodes.ALOAD, 0);
        m7.visitVarInsn(Opcodes.ALOAD, 1);
        m7.visitMethodInsn(Opcodes.INVOKEVIRTUAL, myZipInternal, "getEntry",
                "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;", false);
        m7.visitInsn(Opcodes.ARETURN);
        m7.visitMaxs(0, 0);
        m7.visitEnd();

        // callUrlFindResource(URLClassLoader, String) -> URL
        MethodVisitor m8 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callUrlFindResource",
                "(Ljava/net/URLClassLoader;Ljava/lang/String;)Ljava/net/URL;", null, null);
        m8.visitCode();
        m8.visitVarInsn(Opcodes.ALOAD, 0);
        m8.visitVarInsn(Opcodes.ALOAD, 1);
        m8.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URLClassLoader", "findResource",
                "(Ljava/lang/String;)Ljava/net/URL;", false);
        m8.visitInsn(Opcodes.ARETURN);
        m8.visitMaxs(0, 0);
        m8.visitEnd();

        // callModuleGetResource(Module, String) -> InputStream
        MethodVisitor m9 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callModuleGetResource",
                "(Ljava/lang/Module;Ljava/lang/String;)Ljava/io/InputStream;", null,
                new String[] {"java/io/IOException"});
        m9.visitCode();
        m9.visitVarInsn(Opcodes.ALOAD, 0);
        m9.visitVarInsn(Opcodes.ALOAD, 1);
        m9.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Module", "getResourceAsStream",
                "(Ljava/lang/String;)Ljava/io/InputStream;", false);
        m9.visitInsn(Opcodes.ARETURN);
        m9.visitMaxs(0, 0);
        m9.visitEnd();

        // callInterfaceLoad(LoaderApi, String) -> Class (INVOKEINTERFACE)
        MethodVisitor m10 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callInterfaceLoad",
                "(L" + loaderApiInternal + ";Ljava/lang/String;)Ljava/lang/Class;", null,
                new String[] {"java/lang/ClassNotFoundException"});
        m10.visitCode();
        m10.visitVarInsn(Opcodes.ALOAD, 0);
        m10.visitVarInsn(Opcodes.ALOAD, 1);
        m10.visitMethodInsn(Opcodes.INVOKEINTERFACE, loaderApiInternal, "loadClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", true);
        m10.visitInsn(Opcodes.ARETURN);
        m10.visitMaxs(0, 0);
        m10.visitEnd();

        // callSuperOverrideGetResource(ClassLoader, String) -> URL
        MethodVisitor m11 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callSuperOverrideGetResource",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/net/URL;", null, null);
        m11.visitCode();
        m11.visitVarInsn(Opcodes.ALOAD, 0);
        m11.visitVarInsn(Opcodes.ALOAD, 1);
        m11.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "getResource",
                "(Ljava/lang/String;)Ljava/net/URL;", false);
        m11.visitInsn(Opcodes.ARETURN);
        m11.visitMaxs(0, 0);
        m11.visitEnd();

        // callUrlOpenStream(URL) -> InputStream
        MethodVisitor m12 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callUrlOpenStream",
                "(Ljava/net/URL;)Ljava/io/InputStream;", null, new String[] {"java/io/IOException"});
        m12.visitCode();
        m12.visitVarInsn(Opcodes.ALOAD, 0);
        m12.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URL", "openStream",
                "()Ljava/io/InputStream;", false);
        m12.visitInsn(Opcodes.ARETURN);
        m12.visitMaxs(0, 0);
        m12.visitEnd();

        // callUrlConnConnect(URLConnection) -> void
        MethodVisitor m13 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callUrlConnConnect",
                "(Ljava/net/URLConnection;)V", null, new String[] {"java/io/IOException"});
        m13.visitCode();
        m13.visitVarInsn(Opcodes.ALOAD, 0);
        m13.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URLConnection", "connect", "()V", false);
        m13.visitInsn(Opcodes.RETURN);
        m13.visitMaxs(0, 0);
        m13.visitEnd();

        // callMethodTypeDesc(String, ClassLoader) -> MethodType
        MethodVisitor m14 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callMethodTypeDesc",
                "(Ljava/lang/String;Ljava/lang/ClassLoader;)Ljava/lang/invoke/MethodType;", null, null);
        m14.visitCode();
        m14.visitVarInsn(Opcodes.ALOAD, 0);
        m14.visitVarInsn(Opcodes.ALOAD, 1);
        m14.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodType", "fromMethodDescriptorString",
                "(Ljava/lang/String;Ljava/lang/ClassLoader;)Ljava/lang/invoke/MethodType;", false);
        m14.visitInsn(Opcodes.ARETURN);
        m14.visitMaxs(0, 0);
        m14.visitEnd();

        // callUrlConnHeaderField(URLConnection, String) -> String
        MethodVisitor m15 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callUrlConnHeaderField",
                "(Ljava/net/URLConnection;Ljava/lang/String;)Ljava/lang/String;", null, null);
        m15.visitCode();
        m15.visitVarInsn(Opcodes.ALOAD, 0);
        m15.visitVarInsn(Opcodes.ALOAD, 1);
        m15.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/net/URLConnection", "getHeaderField",
                "(Ljava/lang/String;)Ljava/lang/String;", false);
        m15.visitInsn(Opcodes.ARETURN);
        m15.visitMaxs(0, 0);
        m15.visitEnd();

        // callReflectiveInvoke(Method, Object, Object[]) -> Object
        MethodVisitor m16 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callReflectiveInvoke",
                "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", null,
                new String[] {"java/lang/Exception"});
        m16.visitCode();
        m16.visitVarInsn(Opcodes.ALOAD, 0);
        m16.visitVarInsn(Opcodes.ALOAD, 1);
        m16.visitVarInsn(Opcodes.ALOAD, 2);
        m16.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        m16.visitInsn(Opcodes.ARETURN);
        m16.visitMaxs(0, 0);
        m16.visitEnd();

        // callFilesSize(Path) -> long
        MethodVisitor m17 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFilesSize",
                "(Ljava/nio/file/Path;)J", null, new String[] {"java/io/IOException"});
        m17.visitCode();
        m17.visitVarInsn(Opcodes.ALOAD, 0);
        m17.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "size",
                "(Ljava/nio/file/Path;)J", false);
        m17.visitInsn(Opcodes.LRETURN);
        m17.visitMaxs(0, 0);
        m17.visitEnd();

        // callFileLength(File) -> long
        MethodVisitor m18 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFileLength",
                "(Ljava/io/File;)J", null, null);
        m18.visitCode();
        m18.visitVarInsn(Opcodes.ALOAD, 0);
        m18.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/File", "length", "()J", false);
        m18.visitInsn(Opcodes.LRETURN);
        m18.visitMaxs(0, 0);
        m18.visitEnd();

        // callFilesCopy(Path, OutputStream) -> long (1 extra arg)
        MethodVisitor m19 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFilesCopy",
                "(Ljava/nio/file/Path;Ljava/io/OutputStream;)J", null, new String[] {"java/io/IOException"});
        m19.visitCode();
        m19.visitVarInsn(Opcodes.ALOAD, 0);
        m19.visitVarInsn(Opcodes.ALOAD, 1);
        m19.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "copy",
                "(Ljava/nio/file/Path;Ljava/io/OutputStream;)J", false);
        m19.visitInsn(Opcodes.LRETURN);
        m19.visitMaxs(0, 0);
        m19.visitEnd();

        // callFileAttrViewSize(Path) -> long (2 extra args)
        MethodVisitor m20 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFileAttrViewSize",
                "(Ljava/nio/file/Path;)J", null, new String[] {"java/io/IOException"});
        m20.visitCode();
        m20.visitVarInsn(Opcodes.ALOAD, 0);
        m20.visitLdcInsn(Type.getObjectType("java/nio/file/attribute/BasicFileAttributeView"));
        m20.visitInsn(Opcodes.ICONST_0);
        m20.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/LinkOption");
        m20.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "getFileAttributeView",
                "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileAttributeView;", false);
        m20.visitTypeInsn(Opcodes.CHECKCAST, "java/nio/file/attribute/BasicFileAttributeView");
        m20.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/nio/file/attribute/BasicFileAttributeView", "readAttributes",
                "()Ljava/nio/file/attribute/BasicFileAttributes;", true);
        m20.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/nio/file/attribute/BasicFileAttributes", "size", "()J", true);
        m20.visitInsn(Opcodes.LRETURN);
        m20.visitMaxs(0, 0);
        m20.visitEnd();

        // callAsyncChannelSize(Path) -> long (3 extra args: Path, Set, ExecutorService, FileAttribute[])
        MethodVisitor m21 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callAsyncChannelSize",
                "(Ljava/nio/file/Path;)J", null, new String[] {"java/io/IOException"});
        m21.visitCode();
        m21.visitVarInsn(Opcodes.ALOAD, 0);
        m21.visitFieldInsn(Opcodes.GETSTATIC, "java/nio/file/StandardOpenOption", "READ", "Ljava/nio/file/StandardOpenOption;");
        m21.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Set", "of", "(Ljava/lang/Object;)Ljava/util/Set;", true);
        m21.visitInsn(Opcodes.ACONST_NULL);
        m21.visitInsn(Opcodes.ICONST_0);
        m21.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/attribute/FileAttribute");
        m21.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/channels/AsynchronousFileChannel", "open",
                "(Ljava/nio/file/Path;Ljava/util/Set;Ljava/util/concurrent/ExecutorService;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/AsynchronousFileChannel;", false);
        m21.visitVarInsn(Opcodes.ASTORE, 1);
        m21.visitVarInsn(Opcodes.ALOAD, 1);
        m21.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/channels/AsynchronousFileChannel", "size", "()J", false);
        m21.visitVarInsn(Opcodes.LSTORE, 2);
        m21.visitVarInsn(Opcodes.ALOAD, 1);
        m21.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/channels/AsynchronousFileChannel", "close", "()V", false);
        m21.visitVarInsn(Opcodes.LLOAD, 2);
        m21.visitInsn(Opcodes.LRETURN);
        m21.visitMaxs(0, 0);
        m21.visitEnd();

        // callDirectRandomAccessFile(File) -> long
        MethodVisitor m22 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callDirectRandomAccessFile",
                "(Ljava/io/File;)J", null, new String[] {"java/io/IOException"});
        m22.visitCode();
        m22.visitTypeInsn(Opcodes.NEW, "java/io/RandomAccessFile");
        m22.visitInsn(Opcodes.DUP);
        m22.visitVarInsn(Opcodes.ALOAD, 0);
        m22.visitLdcInsn("r");
        m22.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/RandomAccessFile", "<init>", "(Ljava/io/File;Ljava/lang/String;)V", false);
        m22.visitVarInsn(Opcodes.ASTORE, 1);
        m22.visitVarInsn(Opcodes.ALOAD, 1);
        m22.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/RandomAccessFile", "length", "()J", false);
        m22.visitVarInsn(Opcodes.LSTORE, 2);
        m22.visitVarInsn(Opcodes.ALOAD, 1);
        m22.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/RandomAccessFile", "close", "()V", false);
        m22.visitVarInsn(Opcodes.LLOAD, 2);
        m22.visitInsn(Opcodes.LRETURN);
        m22.visitMaxs(0, 0);
        m22.visitEnd();

        // callReflectiveCtor(Constructor, Object[]) -> Object
        MethodVisitor m23 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callReflectiveCtor",
                "(Ljava/lang/reflect/Constructor;[Ljava/lang/Object;)Ljava/lang/Object;", null,
                new String[] {"java/lang/Exception"});
        m23.visitCode();
        m23.visitVarInsn(Opcodes.ALOAD, 0);
        m23.visitVarInsn(Opcodes.ALOAD, 1);
        m23.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Constructor", "newInstance",
                "([Ljava/lang/Object;)Ljava/lang/Object;", false);
        m23.visitInsn(Opcodes.ARETURN);
        m23.visitMaxs(0, 0);
        m23.visitEnd();

        // callMyFileLength(MyFile) -> long (INVOKEVIRTUAL with subclass owner, NOT java/io/File)
        MethodVisitor m24 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callMyFileLength",
                "(L" + myFileInternal + ";)J", null, null);
        m24.visitCode();
        m24.visitVarInsn(Opcodes.ALOAD, 0);
        m24.visitMethodInsn(Opcodes.INVOKEVIRTUAL, myFileInternal, "length", "()J", false);
        m24.visitInsn(Opcodes.LRETURN);
        m24.visitMaxs(0, 0);
        m24.visitEnd();

        // callFilesFind(Path) -> long
        MethodVisitor m25 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFilesFind",
                "(Ljava/nio/file/Path;)J", null, new String[] {"java/io/IOException"});
        m25.visitCode();
        m25.visitVarInsn(Opcodes.ALOAD, 0);
        m25.visitInsn(Opcodes.ICONST_1);
        Handle findBsm = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                        + "Ljava/lang/invoke/CallSite;", false);
        Handle alwaysTrue = new Handle(Opcodes.H_INVOKESTATIC, internalName, "matchAny",
                "(Ljava/nio/file/Path;Ljava/nio/file/attribute/BasicFileAttributes;)Z", false);
        m25.visitInvokeDynamicInsn("test", "()Ljava/util/function/BiPredicate;", findBsm,
                Type.getMethodType("(Ljava/lang/Object;Ljava/lang/Object;)Z"),
                alwaysTrue,
                Type.getMethodType("(Ljava/nio/file/Path;Ljava/nio/file/attribute/BasicFileAttributes;)Z"));
        m25.visitInsn(Opcodes.ICONST_0);
        m25.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/FileVisitOption");
        m25.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "find",
                "(Ljava/nio/file/Path;ILjava/util/function/BiPredicate;[Ljava/nio/file/FileVisitOption;)Ljava/util/stream/Stream;", false);
        m25.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "count", "()J", true);
        m25.visitInsn(Opcodes.LRETURN);
        m25.visitMaxs(0, 0);
        m25.visitEnd();

        MethodVisitor matchAny = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "matchAny",
                "(Ljava/nio/file/Path;Ljava/nio/file/attribute/BasicFileAttributes;)Z", null, null);
        matchAny.visitCode();
        matchAny.visitInsn(Opcodes.ICONST_1);
        matchAny.visitInsn(Opcodes.IRETURN);
        matchAny.visitMaxs(0, 0);
        matchAny.visitEnd();

        // callFilesWalkTree(Path, FileVisitor) -> Path
        MethodVisitor m26 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFilesWalkTree",
                "(Ljava/nio/file/Path;Ljava/nio/file/FileVisitor;)Ljava/nio/file/Path;", null,
                new String[] {"java/io/IOException"});
        m26.visitCode();
        m26.visitVarInsn(Opcodes.ALOAD, 0);
        m26.visitVarInsn(Opcodes.ALOAD, 1);
        m26.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "walkFileTree",
                "(Ljava/nio/file/Path;Ljava/nio/file/FileVisitor;)Ljava/nio/file/Path;", false);
        m26.visitInsn(Opcodes.ARETURN);
        m26.visitMaxs(0, 0);
        m26.visitEnd();

        // callLdcRafCtor(File) -> long (LDC CONSTANT_MethodHandle + invokeExact)
        MethodVisitor m27 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callLdcRafCtor",
                "(Ljava/io/File;)J", null, new String[] {"java/lang/Throwable"});
        m27.visitCode();
        m27.visitLdcInsn(new Handle(Opcodes.H_NEWINVOKESPECIAL, "java/io/RandomAccessFile", "<init>",
                "(Ljava/io/File;Ljava/lang/String;)V", false));
        m27.visitVarInsn(Opcodes.ALOAD, 0);
        m27.visitLdcInsn("r");
        m27.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(Ljava/io/File;Ljava/lang/String;)Ljava/io/RandomAccessFile;", false);
        m27.visitVarInsn(Opcodes.ASTORE, 1);
        m27.visitVarInsn(Opcodes.ALOAD, 1);
        m27.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/RandomAccessFile", "length", "()J", false);
        m27.visitVarInsn(Opcodes.LSTORE, 2);
        m27.visitVarInsn(Opcodes.ALOAD, 1);
        m27.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/RandomAccessFile", "close", "()V", false);
        m27.visitVarInsn(Opcodes.LLOAD, 2);
        m27.visitInsn(Opcodes.LRETURN);
        m27.visitMaxs(0, 0);
        m27.visitEnd();

        // callFilesReadAllBytes(Path) -> byte[]
        MethodVisitor m28 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callFilesReadAllBytes",
                "(Ljava/nio/file/Path;)[B", null, new String[] {"java/io/IOException"});
        m28.visitCode();
        m28.visitVarInsn(Opcodes.ALOAD, 0);
        m28.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "readAllBytes",
                "(Ljava/nio/file/Path;)[B", false);
        m28.visitInsn(Opcodes.ARETURN);
        m28.visitMaxs(0, 0);
        m28.visitEnd();

        // condyPass(Lookup, String, Class, Object, Object, Object) -> Object (bootstrap for shared-DAG ConstantDynamic)
        MethodVisitor condyBsmMethod = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "condyPass",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                null, null);
        condyBsmMethod.visitCode();
        condyBsmMethod.visitVarInsn(Opcodes.ALOAD, 3);
        condyBsmMethod.visitInsn(Opcodes.ARETURN);
        condyBsmMethod.visitMaxs(0, 0);
        condyBsmMethod.visitEnd();

        // callDeepCondy() -> Object (9-level 3-way shared-DAG ConstantDynamic wrapping a sensitive handle)
        MethodVisitor m29 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "callDeepCondy",
                "()Ljava/lang/Object;", null, null);
        m29.visitCode();
        Handle condyBsm = new Handle(Opcodes.H_INVOKESTATIC, internalName, "condyPass",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        Object nested = new Handle(Opcodes.H_NEWINVOKESPECIAL, "java/io/RandomAccessFile", "<init>",
                "(Ljava/io/File;Ljava/lang/String;)V", false);
        for (int i = 0; i < 9; i++) {
            nested = new org.objectweb.asm.ConstantDynamic(
                    "c" + i, "Ljava/lang/Object;", condyBsm, nested, nested, nested);
        }
        m29.visitLdcInsn(nested);
        m29.visitInsn(Opcodes.ARETURN);
        m29.visitMaxs(0, 0);
        m29.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] urlConnWithMissingDepBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/net/URLConnection", null);
        cw.visitField(Opcodes.ACC_PUBLIC, "connectedCount", "I", null, null).visitEnd();
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/net/URL;)V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/net/URLConnection", "<init>", "(Ljava/net/URL;)V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(2, 2);
        init.visitEnd();
        MethodVisitor conn = cw.visitMethod(Opcodes.ACC_PUBLIC, "connect", "()V", null, null);
        conn.visitCode();
        conn.visitVarInsn(Opcodes.ALOAD, 0);
        conn.visitInsn(Opcodes.DUP);
        conn.visitFieldInsn(Opcodes.GETFIELD, internalName, "connectedCount", "I");
        conn.visitInsn(Opcodes.ICONST_1);
        conn.visitInsn(Opcodes.IADD);
        conn.visitFieldInsn(Opcodes.PUTFIELD, internalName, "connectedCount", "I");
        conn.visitInsn(Opcodes.RETURN);
        conn.visitMaxs(3, 1);
        conn.visitEnd();
        // Unrelated method referencing an absent optional dependency type so getDeclaredMethods() throws NoClassDefFoundError
        MethodVisitor opt = cw.visitMethod(Opcodes.ACC_PUBLIC, "optionalFeature",
                "()Ldemo/DoesNotExistOptionalDep;", null, null);
        opt.visitCode();
        opt.visitInsn(Opcodes.ACONST_NULL);
        opt.visitInsn(Opcodes.ARETURN);
        opt.visitMaxs(1, 1);
        opt.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void writeZipWithDuplicateEntry(
            Path jarFile, String name1, byte[] b1, String dupName, byte[] bDup) throws IOException {
        Files.createDirectories(jarFile.getParent());
        // Raw ZipOutputStream rejects duplicate entry names directly; build a valid ZIP with two identical names
        // using a two-entry JarOutputStream? ZipOutputStream throws ZipException on duplicate entry names,
        // so write two distinct entries in a minimal valid ZIP or construct raw ZIP bytes.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(name1));
            zos.write(b1);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry(dupName));
            zos.write(bDup);
            zos.closeEntry();
            // Add a placeholder entry of the exact same length, then patch its name to dupName in the bytes!
            String placeholder = "x" + dupName.substring(1);
            zos.putNextEntry(new ZipEntry(placeholder));
            zos.write(bDup);
            zos.closeEntry();
        }
        byte[] raw = baos.toByteArray();
        byte[] from = ("x" + dupName.substring(1)).getBytes(StandardCharsets.UTF_8);
        byte[] to = dupName.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i <= raw.length - from.length; i++) {
            boolean match = true;
            for (int j = 0; j < from.length; j++) {
                if (raw[i + j] != from[j]) { match = false; break; }
            }
            if (match) {
                System.arraycopy(to, 0, raw, i, to.length);
            }
        }
        Files.write(jarFile, raw);
    }

    private static String witness(String testId, List<String> atoms) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"test\":\"").append(testId).append("\",\"passed\":true,\"sealed\":true,\"rec_v\":")
                .append(AxiomProbes.RECORDER_CAPABILITY_VERSION).append(",\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(atoms.get(i)).append('"');
        }
        sb.append("],\"taints\":[],\"lookups\":[],\"duration_us\":100}\n");
        return sb.toString();
    }

    private static String witnessLegacy(String testId, List<String> atoms) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"test\":\"").append(testId).append("\",\"passed\":true,\"sealed\":true,\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(atoms.get(i)).append('"');
        }
        sb.append("],\"taints\":[],\"lookups\":[],\"duration_us\":100}\n");
        return sb.toString();
    }

    private static String witnessTagged(String testId, Path taskDir, String taskName, List<String> atoms) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"test\":\"").append(testId)
                .append("\",\"task_dir\":\"").append(taskDir.toString().replace("\\", "\\\\"))
                .append("\",\"task_name\":\"").append(taskName)
                .append("\",\"passed\":true,\"sealed\":true,\"rec_v\":")
                .append(AxiomProbes.RECORDER_CAPABILITY_VERSION).append(",\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(atoms.get(i)).append('"');
        }
        sb.append("],\"taints\":[],\"lookups\":[],\"duration_us\":100}\n");
        return sb.toString();
    }

    private static String row(String mod, String task, Path modDir, List<Path> cp, List<Path> testClassesDirs) {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                modDir, null, List.of("-ea"), testClassesDirs, 0L, modDir.resolve("build/tmp/" + task));
        String cpStr = String.join(File.pathSeparator, cp.stream().map(Path::toString).toList());
        String spB64 = Base64.getEncoder().encodeToString("".getBytes(StandardCharsets.UTF_8));
        return mod + "\t" + task + "\t" + modDir + "\t" + cpStr + "\t" + spB64 + "\t2g\t" + launch.encode();
    }

    private static void writeManifest(Path manifest, List<String> rows) throws IOException {
        Files.writeString(manifest, String.join("\n", rows) + "\n", StandardCharsets.UTF_8);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String captureStdout(ThrowingRunnable action) throws Exception {
        PrintStream orig = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            action.run();
        } finally {
            System.setOut(orig);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }
}
