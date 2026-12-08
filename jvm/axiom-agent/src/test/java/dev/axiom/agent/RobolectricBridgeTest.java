package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Verifies Axiom's Robolectric {@code SandboxClassLoader} bridge:
 * <ul>
 *   <li>Synthetic {@code $$robo$$*} trampolines are skipped while canonical methods record exact {@code M:} atoms.</li>
 *   <li>Classes loaded in a {@code *SandboxClassLoader} record {@code ENV:robolectric} so {@code AndroidManifest.xml} changes invalidate them.</li>
 *   <li>{@code GETSTATIC} on Android {@code R$string} records key-level {@code R:android:string:<key>} atoms.</li>
 * </ul>
 */
class RobolectricBridgeTest {

    /** Simulates Robolectric's SandboxClassLoader class name and isolated delegation. */
    private static final class FakeSandboxClassLoader extends ClassLoader {
        FakeSandboxClassLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    @Test
    void sandboxClassLoaderRecordsCanonicalMethodsAndAndroidRKeysAndSkipsRoboTrampolines(@TempDir Path temp) throws Exception {
        byte[] rStringBytes = makeRStringClass("com/demo/R$string", "welcome_title", 0x7f010001);
        byte[] roboAppClass = makeRoboInstrumentedActivity("com/demo/LoginHelper", "com/demo/R$string", "welcome_title");

        AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/"), false);
        FakeSandboxClassLoader sandbox = new FakeSandboxClassLoader(AxiomProbes.class.getClassLoader());

        byte[] instR = transformer.transform(sandbox, "com/demo/R$string", null, null, rStringBytes);
        byte[] instApp = transformer.transform(sandbox, "com/demo/LoginHelper", null, null, roboAppClass);

        sandbox.define("com.demo.R$string", instR != null ? instR : rStringBytes);
        Class<?> helperCls = sandbox.define("com.demo.LoginHelper", instApp);

        Path witnessFile = temp.resolve("robo.jsonl");
        AxiomProbes.configureOutput(witnessFile);
        AxiomProbes.beginTest("com.demo.LoginRoboTest#readsWelcomeString");
        Object instance = helperCls.getDeclaredConstructor().newInstance();
        int resId = (int) helperCls.getMethod("titleResId").invoke(instance);
        AxiomProbes.endTest("com.demo.LoginRoboTest#readsWelcomeString", true, 500L);

        assertEquals(0x7f010001, resId);
        String json = Files.readString(witnessFile, StandardCharsets.UTF_8);

        assertTrue(json.contains("M:com/demo/LoginHelper#titleResId()I"), "Canonical method atom must be recorded");
        assertTrue(json.contains("H:com/demo/LoginHelper"), "Hierarchy atom must be recorded");
        assertTrue(json.contains("R:android:string:welcome_title"), "Android R$string key atom must be recorded");
        assertTrue(json.contains("ENV:robolectric"), "SandboxClassLoader must record ENV:robolectric");
        assertFalse(json.contains("$$robo$$"), "Synthetic $$robo$$ trampolines must NOT pollute witness atoms");
    }

    @Test
    void androidManifestEditInvalidatesRobolectricTestButSkipsPureJvmTest(@TempDir Path temp) throws Exception {
        Path repo = temp.resolve("repo");
        Path manifest = repo.resolve("app/src/main/AndroidManifest.xml");
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, "<manifest package=\"com.demo\"><application android:name=\".App\"/></manifest>");

        Path witnessDir = temp.resolve("w");
        Files.createDirectories(witnessDir);
        Files.writeString(
                witnessDir.resolve("tests.jsonl"),
                "{\"test\":\"com.demo.RoboTest#launches\",\"passed\":true,\"duration_us\":100,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"ENV:robolectric\",\"H:com/demo/App\"]}\n"
                        + "{\"test\":\"com.demo.PureJvmTest#math\",\"passed\":true,\"duration_us\":5,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/Math#add(II)I\"]}\n");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessDir, golden, "android");

        // Edit AndroidManifest.xml
        Files.writeString(manifest, "<manifest package=\"com.demo\"><uses-permission android:name=\"android.permission.INTERNET\"/><application android:name=\".App\"/></manifest>");

        AxiomMain.SelectionResult sel = AxiomMain.computeSelection(repo, golden, "android");
        assertEquals(java.util.Set.of("com.demo.RoboTest#launches"), sel.toRun());
        assertEquals(java.util.Set.of("com.demo.PureJvmTest#math"), sel.toSkip());
    }

    private static byte[] makeRStringClass(String name, String fieldName, int value) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, fieldName, "I", null, null).visitEnd();
        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitLdcInsn(value);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, name, fieldName, "I");
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(1, 0);
        clinit.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] makeRoboInstrumentedActivity(String name, String rClass, String rField) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        // Canonical trampoline method that delegates to Robolectric's synthetic $$robo$$ method
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "titleResId", "()I", null, null);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, name, "$$robo$$LoginHelper$titleResId", "()I", false);
        m.visitInsn(Opcodes.IRETURN);
        m.visitMaxs(1, 1);
        m.visitEnd();

        // Synthetic $$robo$$ body that reads R$string.welcome_title
        MethodVisitor roboBody = cw.visitMethod(Opcodes.ACC_PUBLIC, "$$robo$$LoginHelper$titleResId", "()I", null, null);
        roboBody.visitCode();
        roboBody.visitFieldInsn(Opcodes.GETSTATIC, rClass, rField, "I");
        roboBody.visitInsn(Opcodes.IRETURN);
        roboBody.visitMaxs(1, 1);
        roboBody.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }
}
