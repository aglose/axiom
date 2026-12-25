package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.apksim.ApksimBridge;
import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.merge.MergeQueueVerifier;
import dev.axiom.select.Stage1Selector;
import dev.axiom.store.AxiomBinaryStore;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Regression suite locking in every bug uncovered during the 672-module / 31,571-test internal
 * monorepo trial (`v0.2.1`).
 */
class V021RegressionTest {

    @Test
    void androidTargetHashesFlavoredAndAgp9BuiltInKotlinAndJavaClasses(@TempDir Path temp) throws Exception {
        // Flavored Android variant (homeDebug), AGP 9 built_in_kotlinc, and Java main must ALL be hashed!
        Path flavored = temp.resolve("home/feature/build/tmp/kotlin-classes/homeDebug/com/demo");
        Path agp9 = temp.resolve("shared/lib/build/intermediates/built_in_kotlinc/prodDebug/compileProdDebugKotlin/classes/com/demo");
        Path javaMain = temp.resolve("shared/java-lib/build/classes/java/main/com/demo");
        Path desktopIgnored = temp.resolve("shared/kmp/build/classes/kotlin/desktop/main/com/demo");
        Files.createDirectories(flavored);
        Files.createDirectories(agp9);
        Files.createDirectories(javaMain);
        Files.createDirectories(desktopIgnored);

        Files.write(flavored.resolve("FlavoredVm.class"), makeClass("com/demo/FlavoredVm", 1));
        Files.write(agp9.resolve("Agp9Service.class"), makeClass("com/demo/Agp9Service", 2));
        Files.write(javaMain.resolve("JavaUtil.class"), makeClass("com/demo/JavaUtil", 3));
        Files.write(desktopIgnored.resolve("DesktopOnly.class"), makeClass("com/demo/DesktopOnly", 4));

        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(temp, "android");
        assertEquals(3, stats.classFileCount(), "Must hash flavored, AGP9 built_in_kotlinc, and Java classes");
        assertTrue(stats.atoms().containsKey("M:com/demo/FlavoredVm#run()I"));
        assertTrue(stats.atoms().containsKey("M:com/demo/Agp9Service#run()I"));
        assertTrue(stats.atoms().containsKey("M:com/demo/JavaUtil#run()I"));
        assertFalse(stats.atoms().containsKey("M:com/demo/DesktopOnly#run()I"), "Desktop KMP target must stay excluded");
    }

    @Test
    void computeDeltaIgnoresDurationJitterAndCompressesDictV2(@TempDir Path temp) throws Exception {
        AxiomMain.GoldenStore before = new AxiomMain.GoldenStore(
                Map.of("M:com/demo/A#run()I", "h1", "M:com/demo/B#run()I", "h2"),
                Map.of(
                        "ATest#t1", new AxiomMain.WitnessRecord("ATest#t1", true, true, 1000L, List.of("M:com/demo/A#run()I")),
                        "BTest#t2", new AxiomMain.WitnessRecord("BTest#t2", true, true, 2000L, List.of("M:com/demo/B#run()I"))));
        // Same atoms & pass/seal state, only durationUs jittered + M:A hash changed!
        AxiomMain.GoldenStore after = new AxiomMain.GoldenStore(
                Map.of("M:com/demo/A#run()I", "h1_v2", "M:com/demo/B#run()I", "h2"),
                Map.of(
                        "ATest#t1", new AxiomMain.WitnessRecord("ATest#t1", true, true, 1450L, List.of("M:com/demo/A#run()I")),
                        "BTest#t2", new AxiomMain.WitnessRecord("BTest#t2", true, true, 2999L, List.of("M:com/demo/B#run()I"))));

        AxiomBinaryStore.CommitDelta delta = AxiomBinaryStore.computeDelta("sha0", "sha1", before, after);
        assertEquals(1, delta.upsertedAtoms().size());
        assertTrue(delta.updatedTests().isEmpty(), "Duration-only jitter must NOT emit 31,553 unchanged tests into .axd!");

        Path axd = temp.resolve("tiny.axd");
        AxiomBinaryStore.writeDelta(axd, delta);
        assertTrue(Files.size(axd) < 512, "Delta for 1-atom change must be <512 bytes, was " + Files.size(axd));
        AxiomBinaryStore.CommitDelta reloaded = AxiomBinaryStore.readDelta(axd);
        assertEquals("h1_v2", AxiomBinaryStore.applyDelta(before, reloaded).atoms().get("M:com/demo/A#run()I"));
    }

    @Test
    void attestationIsGzippedAndBackwardCompatible(@TempDir Path temp) throws Exception {
        Path axp = temp.resolve("pr.axp");
        MergeQueueVerifier.PrAttestation orig = new MergeQueueVerifier.PrAttestation(
                "PR-99346", "base0", Set.of("M:com/demo/A#run()I"), Set.of("ATest#t1"), Set.of());
        MergeQueueVerifier.writeAttestation(axp, orig);
        byte[] raw = Files.readAllBytes(axp);
        assertEquals((byte) 0x1F, raw[0], "Written .axp must be GZIP-compressed");
        assertEquals((byte) 0x8B, raw[1], "Written .axp must be GZIP-compressed");
        assertEquals(orig.passedTests(), MergeQueueVerifier.readAttestation(axp).passedTests());
        assertEquals(orig.deltaAtoms(), MergeQueueVerifier.readAttestation(axp).deltaAtoms());
    }

    @Test
    void leafModuleBuildGradleEditDoesNotInvalidateAllModules(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("settings.gradle.kts"), "include(\":leaf\", \":core\", \":unrelated\")\n");
        Files.createDirectories(temp.resolve("leaf"));
        Files.createDirectories(temp.resolve("core"));
        Files.createDirectories(temp.resolve("unrelated"));
        Files.writeString(temp.resolve("leaf/build.gradle.kts"), "dependencies { implementation(project(\":core\")) }\n");
        Files.writeString(temp.resolve("core/build.gradle.kts"), "\n");
        Files.writeString(temp.resolve("unrelated/build.gradle.kts"), "\n");

        Stage1Selector.WorkspaceGraph g = Stage1Selector.parseWorkspace(temp);
        // Editing leaf/build.gradle.kts must ONLY compile :leaf (NOT :core, NOT :unrelated!)
        Stage1Selector.Stage1Plan leafPlan = Stage1Selector.plan(
                temp, g, null, Map.of("leaf/build.gradle.kts", "+implementation(\"foo:bar:1.0\")\n"));
        assertEquals(Set.of(":leaf"), leafPlan.modulesToCompile());
        assertEquals(Set.of(":core", ":unrelated"), leafPlan.modulesSkipped());

        // Editing root settings.gradle.kts IS still global!
        Stage1Selector.Stage1Plan rootPlan = Stage1Selector.plan(
                temp, g, null, Map.of("settings.gradle.kts", "+include(\":new\")\n"));
        assertEquals(Set.of(":core", ":leaf", ":unrelated"), rootPlan.modulesToCompile());
    }

    @Test
    void apksimStrictBuildFilesFlagTriggersConservativeFallback(@TempDir Path temp) throws Exception {
        Path depsGz = temp.resolve("deps.json.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(depsGz))) {
            out.write("{\"classes\":[\"com/app/A\"],\"tests\":{\"ATest#t1\":[0],\"BTest#t2\":[0]}}".getBytes(StandardCharsets.UTF_8));
        }
        Path golden = temp.resolve("base.axg");
        Files.writeString(golden, "#AXIOM-GOLDEN-V3 1 0\nA\tM:com/app/A#f()V\th1\n");

        ApksimBridge.ApksimSelection strict = ApksimBridge.select(
                temp, golden, depsGz, "android", true, List.of("home/feature/build.gradle.kts"));
        assertTrue(strict.fullSuiteFallback());
        assertTrue(strict.fallbackReason().startsWith("BUILD_FILE_CHANGE:"));
        assertEquals(2, strict.selectedTests().size());
    }

    private static byte[] makeClass(String name, int v) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()I", null, null);
        mv.visitCode();
        mv.visitLdcInsn(v);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
