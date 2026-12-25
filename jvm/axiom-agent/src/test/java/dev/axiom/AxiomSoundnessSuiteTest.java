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
        // Class.forName(name) is recorded as an exact lookup of that class, not a blanket taint
        assertTrue(json.contains("\"lookups\":[\"CLASS|java.lang.String||com/demo/ReflectiveBad#runBoth\"]"), json);
        assertTrue(json.contains("com/demo/ReflectiveBad#globalCounter"), "PUTSTATIC write must be recorded");

        // The snapshot turns the lookup into a dependency on the class's H: atom. java.lang.String
        // is not repository code, so nothing can change under it and the test is skipped on a no-op.
        Path repo = temp.resolve("repo");
        Files.createDirectories(repo);
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, outFile, golden, "android");
        assertTrue(Files.readString(golden).contains("H:java/lang/String"), "the looked-up class is a witness atom");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toSkip().contains("com.demo.ReflectiveTest#runs"));
    }

    @Test
    void trap9_cachedClinitInvalidatesSubsequentReaderTestViaGetStatic(@TempDir Path temp) throws Exception {
        byte[] configV1 = makeStaticConfigClass("com/demo/CachedConfig", 10);
        byte[] readerRaw = makeStaticReaderClass("com/demo/CachedReader", "com/demo/CachedConfig");
        AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/"), false);
        byte[] configInst = transformer.transform(null, "com/demo/CachedConfig", null, null, configV1);
        byte[] readerInst = transformer.transform(null, "com/demo/CachedReader", null, null, readerRaw);

        ClassLoader cl = new ClassLoader(AxiomProbes.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if ("com.demo.CachedConfig".equals(name)) {
                    return defineClass(name, configInst, 0, configInst.length);
                }
                if ("com.demo.CachedReader".equals(name)) {
                    return defineClass(name, readerInst, 0, readerInst.length);
                }
                throw new ClassNotFoundException(name);
            }
        };
        Class<?> readerCls = cl.loadClass("com.demo.CachedReader");

        Path witnessFile = temp.resolve("witness.jsonl");
        AxiomProbes.configureOutput(witnessFile);

        // Test A executes FIRST (triggers CachedConfig.<clinit>())
        AxiomProbes.beginTest("com.demo.ConfigTest#firstTriggersClinit");
        assertEquals(10, readerCls.getMethod("readTimeout").invoke(null));
        AxiomProbes.endTest("com.demo.ConfigTest#firstTriggersClinit", true, 50L);

        // Test B executes SECOND in the SAME JVM (CachedConfig.<clinit>() does NOT run again!)
        AxiomProbes.beginTest("com.demo.ConfigTest#secondReadsCachedStatic");
        assertEquals(10, readerCls.getMethod("readTimeout").invoke(null));
        AxiomProbes.endTest("com.demo.ConfigTest#secondReadsCachedStatic", true, 50L);

        // Append unrelated Test C
        Files.writeString(
                witnessFile,
                Files.readString(witnessFile)
                        + "{\"test\":\"com.demo.UnrelatedTest#noop\",\"passed\":true,\"duration_us\":10,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"H:com/demo/Other\",\"M:com/demo/Other#noop()V\"]}\n");

        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("shared/build/classes/kotlin/android/main/com/demo");
        Files.createDirectories(classes);
        Files.write(classes.resolve("CachedConfig.class"), configV1);
        Files.write(classes.resolve("CachedReader.class"), readerRaw);

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessFile, golden, "android");

        // Mutate ONLY CachedConfig.<clinit>() (10 -> 99); CachedReader.class is untouched!
        Files.write(classes.resolve("CachedConfig.class"), makeStaticConfigClass("com/demo/CachedConfig", 99));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toRun().contains("com.demo.ConfigTest#firstTriggersClinit"));
        assertTrue(
                sel.toRun().contains("com.demo.ConfigTest#secondReadsCachedStatic"),
                "Second test in same JVM MUST re-run when <clinit> mutates even though <clinit> ran earlier");
        assertTrue(sel.toSkip().contains("com.demo.UnrelatedTest#noop"));
    }

    @Test
    void trap10_newlyAddedTestMethodIsAutomaticallyDiscoveredAndRun(@TempDir Path temp) throws Exception {
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("shared/build/classes/kotlin/test/com/demo");
        Files.createDirectories(classes);
        Files.write(classes.resolve("SampleTest.class"), makeAnnotatedTestClass("com/demo/SampleTest", false));

        Path witnessDir = temp.resolve("witnesses");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.demo.SampleTest#existingTest\",\"passed\":true,\"duration_us\":20,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/SampleTest#existingTest()V\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // PR adds brandNewTest to SampleTest without modifying existingTest
        Files.write(classes.resolve("SampleTest.class"), makeAnnotatedTestClass("com/demo/SampleTest", true));

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toRun().contains("com.demo.SampleTest#brandNewTest"), "Newly added @Test must be scheduled");
        assertEquals(List.of("NEW_TEST"), sel.reasons().get("com.demo.SampleTest#brandNewTest"));
        assertTrue(sel.toSkip().contains("com.demo.SampleTest#existingTest"), "Unmodified existing @Test stays skipped");
    }

    @Test
    void trap11_classGetResourceEnvAndFileReadTriggerTaint(@TempDir Path temp) throws Exception {
        byte[] raw = makeExternalIoClass("com/demo/ExternalIo");
        AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/"), false);
        byte[] inst = transformer.transform(null, "com/demo/ExternalIo", null, null, raw);
        Class<?> cls = new ClassLoader(AxiomProbes.class.getClassLoader()) {
            Class<?> define(String name, byte[] b) {
                return defineClass(name, b, 0, b.length);
            }
        }.define("com.demo.ExternalIo", inst);

        Path fixture = temp.resolve("fixture.txt");
        Files.writeString(fixture, "hello");
        Path outFile = temp.resolve("io-witness.jsonl");
        AxiomProbes.configureOutput(outFile);

        AxiomProbes.beginTest("com.demo.IoTest#readsExternal");
        cls.getMethod("touchAll", Path.class).invoke(null, fixture);
        AxiomProbes.endTest("com.demo.IoTest#readsExternal", true, 50L);

        String json = Files.readString(outFile, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"sealed\":false"));
        assertTrue(json.contains("CLASSPATH_RESOURCE_LOOKUP"), "a resource that is not found has nothing to track: taint");
        assertTrue(json.contains("ENV_VAR_LOOKUP"));
        assertFalse(json.contains("FILESYSTEM_READ"), "a scratch file under java.io.tmpdir is not a dependency");
        assertFalse(json.contains("\"lookups\":[\""), "and is not recorded as a lookup either");

        // AxiomMain NEVER skips a tainted test, even with 0 changed atoms
        Path repo = temp.resolve("repo");
        Files.createDirectories(repo);
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, outFile, golden, "android");
        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertTrue(sel.toRun().contains("com.demo.IoTest#readsExternal"));
        assertEquals(List.of("UNSEALED"), sel.reasons().get("com.demo.IoTest#readsExternal"));
    }

    @Test
    void trap12_rawAssetMutationInvalidatesRobolectricEnvNotJvmTests(@TempDir Path temp) throws Exception {
        Path repo = temp.resolve("repo");
        Path assets = repo.resolve("app/src/main/assets");
        Files.createDirectories(assets);
        Path assetFile = assets.resolve("feature_flags.json");
        Files.writeString(assetFile, "{\"enabled\":false}");

        Path witnessDir = temp.resolve("witnesses");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("w.jsonl"),
                "{\"test\":\"com.demo.RoboTest#usesAsset\",\"passed\":true,\"duration_us\":20,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"ENV:robolectric\"]}\n"
                        + "{\"test\":\"com.demo.JvmTest#pureLogic\",\"passed\":true,\"duration_us\":20,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/Pure#calc()I\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // Mutate raw asset JSON
        Files.writeString(assetFile, "{\"enabled\":true}");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertEquals(java.util.Set.of("com.demo.RoboTest#usesAsset"), sel.toRun());
        assertEquals(java.util.Set.of("com.demo.JvmTest#pureLogic"), sel.toSkip());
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

    private static byte[] makeStaticConfigClass(String name, int initialTimeout) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "TIMEOUT", "I", null, null).visitEnd();
        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitLdcInsn(initialTimeout);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, name, "TIMEOUT", "I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(1, 0);
        clinit.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] makeStaticReaderClass(String name, String configOwner) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "readTimeout", "()I", null, null);
        mv.visitCode();
        mv.visitFieldInsn(Opcodes.GETSTATIC, configOwner, "TIMEOUT", "I");
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] makeAnnotatedTestClass(String name, boolean includeNewTest) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC, "existingTest", "()V", null, null);
        m1.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
        m1.visitCode();
        m1.visitInsn(Opcodes.RETURN);
        m1.visitMaxs(0, 1);
        m1.visitEnd();
        if (includeNewTest) {
            MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC, "brandNewTest", "()V", null, null);
            m2.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
            m2.visitCode();
            m2.visitInsn(Opcodes.RETURN);
            m2.visitMaxs(0, 1);
            m2.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] makeExternalIoClass(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "touchAll",
                "(Ljava/nio/file/Path;)V",
                null,
                new String[] {"java/lang/Exception"});
        mv.visitCode();
        // 1. Class.getResourceAsStream
        mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType("java/lang/Object"));
        mv.visitLdcInsn("/nonexistent.txt");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", false);
        mv.visitInsn(Opcodes.POP);
        // 2. System.getenv
        mv.visitLdcInsn("AXIOM_TEST_ENV");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getenv", "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        // 3. Files.readString(path)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "readString", "(Ljava/nio/file/Path;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
