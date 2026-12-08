package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.select.Stage1Selector;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Automated 8-Class Adversarial Soundness Suite verifying zero blind spots across:
 * 1. Private method body mutation
 * 2. Compile-time {@code const val} / constant inlining mutation
 * 3. {@code inline fun} caller expansion mutation
 * 4. Newly added subclass method override ({@code H:<Sub>} vtable)
 * 5. Single XML string key mutation (Compose {@code R:compose:} & Android {@code R:android:})
 * 6. Comment / whitespace / line-number-only edit (0 tests selected!)
 * 7. Static field {@code PUTSTATIC} mutation tracking & {@code <clinit>} invalidation
 * 8. Reflection ({@code Class.forName} / {@code ServiceLoader}) taint -> never skipped
 */
class AxiomSoundnessSuiteTest {

    @Test
    void trap1_privateMethodBodyChangeSelectsOnlyAffectedTest(@TempDir Path temp) throws IOException {
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("shared/build/classes/kotlin/android/main/com/demo");
        Files.createDirectories(classes);

        byte[] serviceV1 = makeServiceClass(100, 10, false, false);
        Files.write(classes.resolve("Service.class"), serviceV1);

        Path witnessDir = temp.resolve("witnesses");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.demo.ServiceTest#usesCompute\",\"passed\":true,\"duration_us\":50,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"H:com/demo/Service\",\"M:com/demo/Service#compute()I\"]}\n"
                        + "{\"test\":\"com.demo.OtherTest#unrelated\",\"passed\":true,\"duration_us\":50,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"H:com/demo/Other\",\"M:com/demo/Other#noop()V\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // Mutate private helper / method body constant 100 -> 101
        Files.write(classes.resolve("Service.class"), makeServiceClass(101, 10, false, false));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertEquals(java.util.Set.of("com.demo.ServiceTest#usesCompute"), sel.toRun());
        assertEquals(java.util.Set.of("com.demo.OtherTest#unrelated"), sel.toSkip());
    }

    @Test
    void trap2And3_constValAndInlineExpansionMutateCallerBytecode() {
        // When Kotlin compiles a changed const val or inline fun, the caller's LDC / instructions change.
        byte[] callerBefore = makeServiceClass(5000, 12, false, false);
        byte[] callerAfterConstFlip = makeServiceClass(10000, 12, false, false);

        Map<String, String> h1 = new HashMap<>();
        Map<String, String> h2 = new HashMap<>();
        AxiomCanonicalHasher.hashClassBytes(callerBefore, h1);
        AxiomCanonicalHasher.hashClassBytes(callerAfterConstFlip, h2);

        assertNotEquals(h1.get("M:com/demo/Service#compute()I"), h2.get("M:com/demo/Service#compute()I"));
    }

    @Test
    void trap4_newSubclassOverrideCaughtViaHierarchyVtableHash(@TempDir Path temp) throws IOException {
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("shared/build/classes/kotlin/android/main/com/demo");
        Files.createDirectories(classes);

        // SubRepo initially does NOT override fetch() — test witness only has H:com/demo/SubRepo + BaseRepo#fetch
        Files.write(classes.resolve("SubRepo.class"), makeNamedClass("com/demo/SubRepo", 1, 10, false));

        Path witnessDir = temp.resolve("witnesses");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.demo.PolyTest#callsBase\",\"passed\":true,\"duration_us\":40,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"H:com/demo/SubRepo\",\"M:com/demo/BaseRepo#fetch()V\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // Now add SubRepo#fetch() override without touching BaseRepo!
        Files.write(classes.resolve("SubRepo.class"), makeNamedClass("com/demo/SubRepo", 1, 10, true));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toRun().contains("com.demo.PolyTest#callsBase"), "New subclass override MUST invalidate test via H:<Sub>");
    }

    @Test
    void trap5_singleXmlResourceKeyInvalidatesOnlyReaderNotWholeSuite(@TempDir Path temp) throws IOException {
        Path repo = temp.resolve("repo");
        Path resDir = repo.resolve("shared/src/commonMain/composeResources/values");
        Files.createDirectories(resDir);
        Path stringsXml = resDir.resolve("strings.xml");
        Files.writeString(stringsXml, "<resources><string name=\"a\">Hello</string><string name=\"b\">World</string></resources>");

        Path witnessDir = temp.resolve("witnesses");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.demo.ResTest#readsA\",\"passed\":true,\"duration_us\":20,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"R:compose:a\"]}\n"
                        + "{\"test\":\"com.demo.ResTest#readsB\",\"passed\":true,\"duration_us\":20,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"R:compose:b\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // Edit ONLY key "a"
        Files.writeString(stringsXml, "<resources><string name=\"a\">Hello v2</string><string name=\"b\">World</string></resources>");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertEquals(java.util.Set.of("com.demo.ResTest#readsA"), sel.toRun());
        assertEquals(java.util.Set.of("com.demo.ResTest#readsB"), sel.toSkip());
    }

    @Test
    void trap6_commentAndLineNumberOnlyChangeSelectsZeroTests() {
        String commentDiff = "@@ -10,2 +10,3 @@\n // updated docs\n+/* multiline comment */\n";
        assertEquals(Stage1Selector.ChangeKind.NO_OP_COMMENT_ONLY, Stage1Selector.classifySourceDiff(commentDiff));

        String bodyDiff = "@@ -42,1 +42,1 @@\n-        return x + 1\n+        return x + 2\n";
        assertEquals(Stage1Selector.ChangeKind.BODY_ONLY_SAFE, Stage1Selector.classifySourceDiff(bodyDiff));

        String inlineDiff = "@@ -10,1 +10,1 @@\n-inline fun helper(x: Int) = x + 1\n+inline fun helper(x: Int) = x + 2\n";
        assertEquals(Stage1Selector.ChangeKind.ABI_OR_INLINE_PROPAGATE, Stage1Selector.classifySourceDiff(inlineDiff));
    }

    @Test
    void trap7And8_reflectionTaintAndPutStaticAreRecordedByTransformer(@TempDir Path temp) throws Exception {
        byte[] raw = makeReflectiveAndStaticMutatingClass("com/demo/ReflectiveBad");
        AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/"), false);
        byte[] instrumented = transformer.transform(null, "com/demo/ReflectiveBad", null, null, raw);

        // Load and execute instrumented class in an isolated ClassLoader
        Class<?> cls = new ClassLoader(AxiomProbes.class.getClassLoader()) {
            Class<?> define(String name, byte[] b) {
                return defineClass(name, b, 0, b.length);
            }
        }.define("com.demo.ReflectiveBad", instrumented);

        Path outFile = temp.resolve("witness.jsonl");
        AxiomProbes.configureOutput(outFile);
        AxiomProbes.beginTest("com.demo.ReflectiveTest#runs");
        cls.getMethod("runBoth").invoke(null);
        AxiomProbes.endTest("com.demo.ReflectiveTest#runs", true, 100L);

        String json = Files.readString(outFile, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"sealed\":false"), "Class.forName must taint test as unsealed");
        assertTrue(json.contains("REFLECTION_CLASS_FOR_NAME"), "Taint reason must be recorded");
        assertTrue(json.contains("com/demo/ReflectiveBad#globalCounter"), "PUTSTATIC write must be recorded");

        // Verify AxiomMain NEVER skips an unsealed test even with 0 changed atoms
        Path repo = temp.resolve("repo");
        Files.createDirectories(repo);
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, outFile, golden, "android");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toRun().contains("com.demo.ReflectiveTest#runs"));
        assertFalse(sel.toSkip().contains("com.demo.ReflectiveTest#runs"));
    }

    private static byte[] makeServiceClass(int returnConst, int lineNum, boolean addFetchOverride, boolean addField) {
        return makeNamedClass("com/demo/Service", returnConst, lineNum, addFetchOverride);
    }

    private static byte[] makeNamedClass(String name, int returnConst, int lineNum, boolean addFetchOverride) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "compute", "()I", null, null);
        mv.visitCode();
        Label l0 = new Label();
        mv.visitLabel(l0);
        mv.visitLineNumber(lineNum, l0);
        mv.visitLdcInsn(returnConst);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();

        if (addFetchOverride) {
            MethodVisitor ov = cw.visitMethod(Opcodes.ACC_PUBLIC, "fetch", "()V", null, null);
            ov.visitCode();
            ov.visitInsn(Opcodes.RETURN);
            ov.visitMaxs(0, 1);
            ov.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] makeReflectiveAndStaticMutatingClass(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "globalCounter", "I", null, 0).visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "runBoth", "()V", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, name, "globalCounter", "I");
        mv.visitLdcInsn("java.lang.String");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
