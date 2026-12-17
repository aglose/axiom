package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.OfflineInstrumentationAccessGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression suite for issue #34: off-classpath JaCoCo/transform class copies must not invalidate
 * unchanged test tasks when the manifest proves which bytes are loaded, while stale copies must
 * never mask real edits, genuinely instrumented/transformed runtimes must stay conservative, and
 * unverified-byte diagnostics must name the conflicting loose output paths.
 */
class JacocoCoverageCopiesTest {

    @TempDir
    Path tmp;

    private static final String CORE_V1 = """
            package demo;
            public class Core {
                public int value() { return 1; }
            }
            """;

    private static final String CORE_V2 = """
            package demo;
            public class Core {
                public int value() { return 2; }
            }
            """;

    private static final String CORE_ANON_V1 = """
            package demo;
            import java.util.function.IntSupplier;
            public class Core {
                public int value() {
                    IntSupplier s = new IntSupplier() {
                        @Override public int getAsInt() { return 1; }
                    };
                    return s.getAsInt();
                }
            }
            """;

    private static final String FIXTURE_TEST = """
            package app;
            import org.junit.Test;
            public class FixtureTest {
                @Test public void unrelated() { if (1 + 1 != 2) throw new AssertionError(); }
                @Test public void usesCore() { if (new demo.Core().value() != 1) throw new AssertionError(); }
            }
            """;

    @Test
    void offClasspathJacocoCopyRemovalAndRestorationStayZeroSelected() throws Exception {
        Path repo = tmp.resolve("repo-repro");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path jacocoOut = repo.resolve(
                "core/build/intermediates/jacoco_instrumented_classes/debug/jacocoDebug/out");

        Map<String, byte[]> coreCompiled = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of());
        writeJar(coreJar, coreCompiled);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));

        // Offline JaCoCo copy present at snapshot, NOT on the test manifest classpath
        writeOfflineInstrumented(coreCompiled, jacocoOut);

        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, List.of(appTestClasses, coreJar, junitJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        Path packed = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 1. Coverage copy present at snapshot and selection -> 0/2
        AxiomMain.SelectionResult withCopy = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(withCopy.toRun().isEmpty(), "Expected 0 selected with coverage copy present: " + withCopy.reasons());
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), withCopy.toSkip());

        // 2. Move only the off-classpath coverage copy outside the repo -> 0/2
        Path movedAside = tmp.resolve("moved-jacoco-out");
        Files.move(jacocoOut, movedAside);
        AxiomMain.SelectionResult removed = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(removed.toRun().isEmpty(), "Removing off-classpath JaCoCo copy must select 0: " + removed.reasons());
        assertTrue(removed.taskChanges().isEmpty(), "TASK: must not change when off-classpath JaCoCo copy is removed");

        // 3. Restore original coverage copy -> 0/2
        Files.move(movedAside, jacocoOut);
        AxiomMain.SelectionResult restored = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(restored.toRun().isEmpty(), "Restoring off-classpath JaCoCo copy must select 0: " + restored.reasons());
    }

    @Test
    void offClasspathJacocoCopyAddedAfterCleanSnapshotStaysZeroSelected() throws Exception {
        Path repo = tmp.resolve("repo-reverse");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");

        Map<String, byte[]> coreCompiled = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of());
        writeJar(coreJar, coreCompiled);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));

        // Snapshot WITHOUT any coverage copy present
        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, List.of(appTestClasses, coreJar, junitJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        Path packed = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // Add AGP intermediates/jacoco_instrumented_classes copy -> 0/2
        Path agpJacoco = repo.resolve("core/build/intermediates/jacoco_instrumented_classes/debug/jacocoDebug/out");
        writeOfflineInstrumented(coreCompiled, agpJacoco);
        AxiomMain.SelectionResult afterAgp = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(afterAgp.toRun().isEmpty(), "Adding off-classpath AGP JaCoCo copy must select 0: " + afterAgp.reasons());

        // Add custom non-standard off-classpath coverage copy -> 0/2 (manifest proves it is off-classpath)
        Path customCoverage = repo.resolve("core/build/custom-coverage-out");
        writeOfflineInstrumented(coreCompiled, customCoverage);
        AxiomMain.SelectionResult afterCustom = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(afterCustom.toRun().isEmpty(), "Adding custom off-classpath JaCoCo copy must select 0: " + afterCustom.reasons());
        assertTrue(afterCustom.taskChanges().isEmpty());
    }

    @Test
    void androidDotTransformsLayoutWithAnonymousClassBothDirectionsStaysZeroSelected() throws Exception {
        Path repo = tmp.resolve("repo-transforms");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path dotTransformsOut = repo.resolve("core/build/.transforms/abc/transformed/instrumented_classes");

        Map<String, byte[]> coreCompiled = compileJava(CORE_ANON_V1, "demo/Core.java", coreClasses, List.of());
        assertTrue(coreCompiled.containsKey("demo/Core$1.class"), "Expected anonymous IntSupplier class demo/Core$1.class");
        writeJar(coreJar, coreCompiled);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));

        // Direction 1: .transforms coverage copy present at snapshot, then removed, then restored
        writeOfflineInstrumented(coreCompiled, dotTransformsOut);
        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, List.of(appTestClasses, coreJar, junitJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        Path packed = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));
        // Verify $jacocoInit was never attached to usesCore via Enclosures
        AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
        assertFalse(store.atoms().keySet().stream().anyMatch(k -> k.contains("$jacoco")),
                "Off-classpath .transforms JaCoCo atoms must not enter golden store");
        assertFalse(store.tests().get("app.FixtureTest#usesCore").atoms().stream().anyMatch(a -> a.contains("$jacoco")),
                "Off-classpath .transforms $jacocoInit must not enter witness atoms");

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        deleteRecursively(dotTransformsOut);
        AxiomMain.SelectionResult removed = AxiomMain.computeSelection(repo, packed, "android", rows);
        assertTrue(removed.toRun().isEmpty(), "Removing .transforms instrumented copy must select 0: " + removed.reasons());

        // Direction 2: snapshot clean (no .transforms), then add .transforms copy
        Path cleanGolden = tmp.resolve("clean.axg");
        AxiomMain.runSnapshot(repo, witnessDir, cleanGolden, "android", null, true, manifest);
        writeOfflineInstrumented(coreCompiled, dotTransformsOut);
        AxiomMain.SelectionResult added = AxiomMain.computeSelection(repo, cleanGolden, "android", rows);
        assertTrue(added.toRun().isEmpty(), "Adding .transforms instrumented copy must select 0: " + added.reasons());
    }

    @Test
    void staleOffClasspathJacocoCopyDoesNotMaskRealChange() throws Exception {
        Path repo = tmp.resolve("repo-stale");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path jacocoOut = repo.resolve(
                "core/build/intermediates/jacoco_instrumented_classes/debug/jacocoDebug/out");

        Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of());
        writeJar(coreJar, coreV1);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));
        writeOfflineInstrumented(coreV1, jacocoOut);

        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, List.of(appTestClasses, coreJar, junitJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Leave the original instrumented copy untouched; change Core.value() to return 2 and rebuild loose + JAR
        Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", coreClasses, List.of());
        writeJar(coreJar, coreV2);

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("app.FixtureTest#usesCore"), sel.toRun(),
                "Real Core.value() edit with stale off-classpath JaCoCo copy must select usesCore surgically: " + sel.reasons());
        assertEquals(Set.of("app.FixtureTest#unrelated"), sel.toSkip());
        assertTrue(sel.taskChanges().isEmpty(), "Normal method edit should not trigger TASK: invalidation");

        // Oracle verification: usesCore genuinely fails against the rebuilt runtime JAR while unrelated passes
        Map<String, Boolean> oracle = executeFixtureTestsDirect(List.of(appTestClasses, coreJar, junitJar()), "app.FixtureTest");
        assertEquals(Map.of("app.FixtureTest#unrelated", true, "app.FixtureTest#usesCore", false), oracle);
    }

    @Test
    void runtimeUsingInstrumentedDirectorySelectsConservativelyOnChange() throws Exception {
        Path repo = tmp.resolve("repo-rt-dir");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path jacocoOut = repo.resolve(
                "core/build/intermediates/jacoco_instrumented_classes/debug/jacocoDebug/out");

        Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of());
        writeOfflineInstrumented(coreV1, jacocoOut);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(jacocoOut, junitJar()));

        // Runtime REALLY puts jacoco_instrumented_classes on the manifest classpath (with jacoco agent runtime)
        List<Path> runtimeCp = List.of(appTestClasses, jacocoOut, junitJar(), jacocoRuntimeJar());
        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, runtimeCp);
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // Unchanged instrumented runtime -> 0/2
        AxiomMain.SelectionResult clean = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertTrue(clean.toRun().isEmpty(), "Unchanged instrumented directory runtime should select 0: " + clean.reasons());

        // Re-instrument Core with value() -> 2 into jacocoOut (even without touching coreClasses!)
        Path scratchOut = tmp.resolve("scratch-v2");
        Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", scratchOut, List.of());
        writeOfflineInstrumented(coreV2, jacocoOut);

        AxiomMain.SelectionResult changed = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), changed.toRun(),
                "Changing on-classpath instrumented directory must select conservatively");
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.FULL_CONTENT_ENTRY,
                changed.taskChanges().values().iterator().next().changes().get(0).category());
    }

    @Test
    void runtimeUsingInstrumentedBytesInsideModuleJarSelectsConservativelyWithPathDiagnostic() throws Exception {
        Path repo = tmp.resolve("repo-rt-jar");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path coreJar = repo.resolve(
                "core/build/intermediates/runtime_library_classes_jar/debug/bundleLibRuntimeToJarDebug/classes.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path offClasspathJacoco = repo.resolve(
                "core/build/intermediates/jacoco_instrumented_classes/debug/jacocoDebug/out");

        Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of());
        Map<String, byte[]> instrumentedV1 = offlineInstrument(coreV1);
        // Runtime JAR packages the INSTRUMENTED bytes, while loose core/build/classes/kotlin/debug stays uninstrumented
        writeJar(coreJar, instrumentedV1);
        writeOfflineInstrumented(coreV1, offClasspathJacoco);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));

        List<Path> runtimeCp = List.of(appTestClasses, coreJar, junitJar(), jacocoRuntimeJar());
        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, runtimeCp);
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 1. Unchanged -> 0/2; removing off-classpath dir while JAR still holds instrumented bytes -> still 0/2
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", rows).toRun().isEmpty());
        deleteRecursively(offClasspathJacoco);
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", rows).toRun().isEmpty());

        // 2. Rebuild JAR with re-instrumented v2 bytes (even without touching uninstrumented loose Core.class) -> 2/2!
        Path scratchOut = tmp.resolve("scratch-v2");
        Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", scratchOut, List.of());
        writeJar(coreJar, offlineInstrument(coreV2));

        AxiomMain.SelectionResult changed = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), changed.toRun(),
                "Changing instrumented bytes inside runtime JAR must select conservatively");
        TaskEnvironmentAnalysis.EntryChange ec = changed.taskChanges().values().iterator().next().changes().get(0);
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_UNVERIFIED_BYTES, ec.category());
        assertTrue(ec.detail().contains("core/build/classes/kotlin/debug/demo/Core.class"),
                "Diagnostic must name the conflicting loose output path, got: " + ec.detail());

        // 3. Switch runtime JAR from instrumented back to uninstrumented v1 -> 2/2 and clear diagnostic!
        writeJar(coreJar, coreV1);
        AxiomMain.SelectionResult switched = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), switched.toRun(),
                "Switching runtime JAR from instrumented to uninstrumented must select conservatively");
        TaskEnvironmentAnalysis.EntryChange switchedEc = switched.taskChanges().values().iterator().next().changes().get(0);
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_UNVERIFIED_BYTES, switchedEc.category());
        assertTrue(switchedEc.detail().contains("now match unique loose outputs at HEAD"),
                "Diagnostic must explain verification state cleared rather than falsely blaming JAR bytes, got: " + switchedEc.detail());
    }

    @Test
    void ambiguousMultiVariantDiagnosticNamesConflictingOutputPaths() throws Exception {
        Path repo = tmp.resolve("repo-multivariant");
        Path varADir = repo.resolve("core/build/classes/kotlin/variantA");
        Path varBDir = repo.resolve("core/build/classes/kotlin/variantB");
        Path coreJar = repo.resolve("core/build/libs/core.jar");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");

        Map<String, byte[]> varA = compileJava(CORE_V1, "demo/Core.java", varADir, List.of());
        Map<String, byte[]> varB = compileJava(CORE_V2, "demo/Core.java", varBDir, List.of());
        writeJar(coreJar, varA);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()));

        Path manifest = writeAppManifest(repo, tmp.resolve("classpaths.tsv"), appTestClasses, List.of(appTestClasses, coreJar, junitJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);

        // Switch JAR from variantA to variantB -> conservative selection AND verbose diagnostic names both paths!
        writeJar(coreJar, varB);
        String verboseOut = captureStdout(() -> {
            int code = AxiomMain.runCli(
                    "select", "--repo", repo.toString(), "--golden", golden.toString(),
                    "--manifest", manifest.toString(), "--target", "android", "--verbose");
            assertEquals(0, code);
        });
        assertTrue(verboseOut.contains("JAR_UNVERIFIED_BYTES"), "Expected JAR_UNVERIFIED_BYTES in:\n" + verboseOut);
        assertTrue(verboseOut.contains("core/build/classes/kotlin/variantA/demo/Core.class"),
                "Expected variantA path in verbose diagnostic:\n" + verboseOut);
        assertTrue(verboseOut.contains("core/build/classes/kotlin/variantB/demo/Core.class"),
                "Expected variantB path in verbose diagnostic:\n" + verboseOut);
        assertTrue(verboseOut.contains("matches core/build/classes/kotlin/variantB/demo/Core.class"),
                "Expected matched path in verbose diagnostic:\n" + verboseOut);
        assertTrue(verboseOut.contains("conflicts with core/build/classes/kotlin/variantA/demo/Core.class"),
                "Expected conflicting path in verbose diagnostic:\n" + verboseOut);

        // Also check clearing the multi-variant ambiguity (deleting variantA while JAR stays at variantB)
        deleteRecursively(varADir);
        AxiomMain.SelectionResult cleared = AxiomMain.computeSelection(
                repo, golden, "android", AxiomRunner.readManifest(manifest));
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), cleared.toRun());
        TaskEnvironmentAnalysis.EntryChange clearedEc = cleared.taskChanges().values().iterator().next().changes().get(0);
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.JAR_UNVERIFIED_BYTES, clearedEc.category());
        assertTrue(clearedEc.detail().contains("now match unique loose outputs at HEAD"),
                "Expected clear verification-state diagnostic when multi-variant copy removed, got: " + clearedEc.detail());
    }

    @Test
    void classesDirConflictDiagnosticNamesConflictingPathsAndOnClasspathInstrumentedClassesDirStaysConservative() throws Exception {
        Path repo = tmp.resolve("repo-classes-dir-diag");
        Path debugClasses = repo.resolve("core/build/classes/kotlin/debug");
        Path jacocoClassesDir = repo.resolve("core/build/classes/jacoco/debug");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");

        Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", debugClasses, List.of());
        writeOfflineInstrumented(coreV1, jacocoClassesDir);
        compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(jacocoClassesDir, junitJar()));

        // Manifest puts covered classes dir `core/build/classes/jacoco/debug` directly on classpath
        Path manifest = writeAppManifest(
                repo, tmp.resolve("classpaths.tsv"), appTestClasses,
                List.of(appTestClasses, jacocoClassesDir, junitJar(), jacocoRuntimeJar()));
        Path witnessDir = tmp.resolve("witnesses");
        recordFixtureTests(manifest, witnessDir, "app.FixtureTest");

        Path golden = tmp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // Unchanged -> 0/2
        assertTrue(AxiomMain.computeSelection(repo, golden, "android", rows).toRun().isEmpty());

        // Re-instrument on-classpath `core/build/classes/jacoco/debug` with v2 -> conservative 2/2 and names both paths
        Path scratchOut = tmp.resolve("scratch-v2");
        Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", scratchOut, List.of());
        writeOfflineInstrumented(coreV2, jacocoClassesDir);

        AxiomMain.SelectionResult changed = AxiomMain.computeSelection(repo, golden, "android", rows);
        assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), changed.toRun(),
                "Changing on-classpath instrumented classes dir must select conservatively");
        TaskEnvironmentAnalysis.EntryChange ec = changed.taskChanges().values().iterator().next().changes().get(0);
        assertEquals(TaskEnvironmentAnalysis.ChangeCategory.CLASSES_DIR_UNVERIFIED_BYTES, ec.category());
        assertTrue(ec.detail().contains("core/build/classes/jacoco/debug/demo/Core.class"),
                "Diagnostic must name on-classpath instrumented path, got: " + ec.detail());
        assertTrue(ec.detail().contains("core/build/classes/kotlin/debug/demo/Core.class"),
                "Diagnostic must name conflicting uninstrumented path, got: " + ec.detail());
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private static Map<String, byte[]> compileJava(
            String source, String relSourcePath, Path outDir, List<Path> classpath) throws Exception {
        Path srcRoot = Files.createTempDirectory("axiom-javac-src");
        try {
            Path srcFile = srcRoot.resolve(relSourcePath);
            Files.createDirectories(srcFile.getParent());
            Files.writeString(srcFile, source, StandardCharsets.UTF_8);
            Files.createDirectories(outDir);

            List<String> args = new ArrayList<>();
            args.add("--release");
            args.add("17");
            args.add("-g:none");
            args.add("-proc:none");
            if (!classpath.isEmpty()) {
                args.add("-classpath");
                args.add(String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()));
            }
            args.add("-d");
            args.add(outDir.toString());
            args.add(srcFile.toString());

            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int rc = ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new));
            assertEquals(0, rc, "javac failed: " + err.toString(StandardCharsets.UTF_8));

            Map<String, byte[]> compiled = new TreeMap<>();
            try (Stream<Path> walk = Files.walk(outDir)) {
                for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String rel = outDir.relativize(p).toString().replace(File.separatorChar, '/');
                    if (rel.endsWith(".class")) {
                        compiled.put(rel, Files.readAllBytes(p));
                    }
                }
            }
            return compiled;
        } finally {
            deleteRecursively(srcRoot);
        }
    }

    private static Map<String, byte[]> offlineInstrument(Map<String, byte[]> classes) throws IOException {
        Instrumenter instrumenter = new Instrumenter(new OfflineInstrumentationAccessGenerator());
        Map<String, byte[]> out = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            String name = e.getKey();
            String className = name.endsWith(".class") ? name.substring(0, name.length() - 6) : name;
            out.put(name, instrumenter.instrument(e.getValue(), className));
        }
        return out;
    }

    private static void writeOfflineInstrumented(Map<String, byte[]> classes, Path outDir) throws IOException {
        for (Map.Entry<String, byte[]> e : offlineInstrument(classes).entrySet()) {
            Path target = outDir.resolve(e.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, e.getValue());
        }
    }

    private static Path writeJar(Path jarFile, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                JarEntry entry = new JarEntry(e.getKey());
                entry.setTime(0);
                jos.putNextEntry(entry);
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarFile;
    }

    private static Path writeAppManifest(
            Path repo, Path manifestFile, Path testClassesDir, List<Path> classpath) throws IOException {
        Path appDir = repo.resolve("app");
        Files.createDirectories(appDir);
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                appDir, null, List.of("-ea"), List.of(testClassesDir), 0L, appDir.resolve("build/tmp/testDebugUnitTest"));
        String cpStr = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        String row = ":app\ttestDebugUnitTest\t" + appDir + "\t" + cpStr + "\t\t2g\t" + launch.encode() + "\n";
        Files.writeString(manifestFile, row, StandardCharsets.UTF_8);
        return manifestFile;
    }

    private static void recordFixtureTests(Path manifest, Path witnessDir, String testClassName) throws Exception {
        Files.createDirectories(witnessDir);
        for (AxiomRunner.ModuleClasspath task : AxiomRunner.readManifest(manifest).values()) {
            AxiomProbes.reset();
            AxiomProbes.configureTask(task.moduleDir().toString(), task.taskName());
            AxiomProbes.configureRecorderCapability(AxiomProbes.RECORDER_CAPABILITY_VERSION);
            Path output = witnessDir.resolve("app.jsonl");
            AxiomProbes.configureOutput(output);
            try (RecordingLoader loader = new RecordingLoader(task.urls())) {
                Class<?> testCls = loader.loadClass(testClassName);
                for (Method m : testCls.getDeclaredMethods()) {
                    if (!m.isAnnotationPresent(org.junit.Test.class)) continue;
                    String id = testCls.getName() + "#" + m.getName();
                    Object instance = testCls.getConstructor().newInstance();
                    boolean passed = false;
                    AxiomProbes.beginTest(id);
                    try {
                        m.invoke(instance);
                        passed = true;
                    } finally {
                        AxiomProbes.endTest(id, passed, 1L);
                    }
                    assertTrue(passed, "Fixture test must pass during recording: " + id);
                }
            } finally {
                AxiomProbes.configureRecorderCapability(0);
                AxiomProbes.configureTask(null, null);
                AxiomProbes.reset();
            }
        }
    }

    private static Map<String, Boolean> executeFixtureTestsDirect(List<Path> cp, String testClassName) throws Exception {
        URL[] urls = new URL[cp.size()];
        for (int i = 0; i < cp.size(); i++) urls[i] = cp.get(i).toUri().toURL();
        Map<String, Boolean> results = new TreeMap<>();
        try (URLClassLoader loader = new URLClassLoader(urls, JacocoCoverageCopiesTest.class.getClassLoader())) {
            Class<?> testCls = loader.loadClass(testClassName);
            for (Method m : testCls.getDeclaredMethods()) {
                if (!m.isAnnotationPresent(org.junit.Test.class)) continue;
                String id = testCls.getName() + "#" + m.getName();
                Object instance = testCls.getConstructor().newInstance();
                try {
                    m.invoke(instance);
                    results.put(id, true);
                } catch (InvocationTargetException e) {
                    results.put(id, false);
                }
            }
        }
        return results;
    }

    private static final class RecordingLoader extends URLClassLoader {
        private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("app/", "demo/"), true);

        RecordingLoader(List<URL> urls) {
            super(urls.toArray(URL[]::new), JacocoCoverageCopiesTest.class.getClassLoader());
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            String internal = name.replace('.', '/');
            URL url = findResource(internal + ".class");
            if (url == null) throw new ClassNotFoundException(name);
            try {
                var conn = url.openConnection();
                conn.setUseCaches(false);
                try (var in = conn.getInputStream()) {
                    byte[] raw = in.readAllBytes();
                    byte[] transformed = transformer.transform(this, internal, null, null, raw);
                    byte[] toDefine = transformed != null ? transformed : raw;
                    assertNotNull(toDefine);
                    return defineClass(name, toDefine, 0, toDefine.length);
                }
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    private static Path junitJar() throws Exception {
        return Path.of(org.junit.Test.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path jacocoRuntimeJar() throws Exception {
        return Path.of(org.jacoco.agent.rt.RT.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String captureStdout(ThrowingRunnable action) throws Exception {
        PrintStream prev = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(prev);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
