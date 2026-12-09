package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.select.Stage1Selector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Regression suite for all v0.3.0 architectural upgrades. */
class V030RegressionTest {

    @Test
    void parseTestSpecSupportsStandardAndJUnitPlatformUniqueIds() {
        AxiomRunner.TestSpec std = AxiomRunner.parseTestSpec("com.example.FooTest#bar", 500L);
        assertNotNull(std);
        assertEquals("com.example.FooTest", std.className());
        assertEquals("bar", std.methodName());

        String uid = "[engine:junit-vintage]/[runner:com.example.ArchTest]/[test:noCycles]";
        AxiomRunner.TestSpec vintage = AxiomRunner.parseTestSpec(uid, 500L);
        assertNotNull(vintage);
        assertEquals("com.example.ArchTest", vintage.className());
        assertEquals(uid, vintage.uniqueId());
        assertEquals(uid, vintage.id());
    }

    @Test
    void axiomRunnerFailsClosedWhenZeroRequestedTestsMatchManifest(@TempDir Path temp) throws Exception {
        Path emptyManifest = temp.resolve("empty-classpaths.tsv");
        Files.writeString(emptyManifest, ":app\ttestDebugUnitTest\t" + temp + "\t\t\n");
        assertThrows(
                IllegalStateException.class,
                () -> AxiomRunner.run(emptyManifest, List.of("com.example.MissingTest#t1"), null, 2),
                "Empty manifest matching 0 requested tests must fail loudly, never silently exit 0");
    }

    @Test
    void stage1AutoStripsLeadingCompositeDirectoryPrefixFromMonorepoDiff(@TempDir Path temp) throws Exception {
        Path compositeRoot = temp.resolve("subapp");
        Files.createDirectories(compositeRoot.resolve("feature-a/src/main/kotlin/com/demo"));
        Files.createDirectories(compositeRoot.resolve("feature-b/src/main/kotlin/com/demo"));
        Files.writeString(compositeRoot.resolve("settings.gradle.kts"), "include(\":feature-a\", \":feature-b\")\n");
        Files.writeString(compositeRoot.resolve("feature-a/build.gradle.kts"), "\n");
        Files.writeString(compositeRoot.resolve("feature-b/build.gradle.kts"), "\n");

        Stage1Selector.WorkspaceGraph g = Stage1Selector.parseWorkspace(compositeRoot);
        // Diff paths from monorepo root start with `subapp/...` while --repo points at `subapp`
        Stage1Selector.Stage1Plan plan = Stage1Selector.plan(
                compositeRoot,
                g,
                null,
                Map.of("subapp/feature-a/src/main/kotlin/com/demo/A.kt", "+        val x = 2\n"));
        assertEquals(Set.of(":feature-a"), plan.modulesToCompile());
        assertEquals(Set.of(":feature-b"), plan.modulesSkipped());
    }

    @Test
    void androidTargetFilterDoesNotExcludePackagesNamedJsOrNative(@TempDir Path temp) throws Exception {
        Path jsPkg = temp.resolve("mod/build/tmp/kotlin-classes/debug/com/example/js");
        Path nativePkg = temp.resolve("mod/build/tmp/kotlin-classes/debug/com/example/native");
        Path kmpJsTarget = temp.resolve("mod/build/classes/kotlin/js/main/com/example");
        Files.createDirectories(jsPkg);
        Files.createDirectories(nativePkg);
        Files.createDirectories(kmpJsTarget);

        Files.write(jsPkg.resolve("JsBridge.class"), makeClass("com/example/js/JsBridge"));
        Files.write(nativePkg.resolve("NativeBridge.class"), makeClass("com/example/native/NativeBridge"));
        Files.write(kmpJsTarget.resolve("WebOnly.class"), makeClass("com/example/WebOnly"));

        AxiomCanonicalHasher.HashStats stats = AxiomCanonicalHasher.hashRepositoryWithStats(temp, "android");
        assertEquals(2, stats.classFileCount());
        assertTrue(stats.atoms().containsKey("M:com/example/js/JsBridge#ok()I"));
        assertTrue(stats.atoms().containsKey("M:com/example/native/NativeBridge#ok()I"));
        assertFalse(stats.atoms().containsKey("M:com/example/WebOnly#ok()I"));
    }

    private static byte[] makeClass(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "ok", "()I", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
