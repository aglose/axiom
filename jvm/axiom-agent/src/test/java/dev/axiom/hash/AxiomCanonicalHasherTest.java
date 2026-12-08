package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class AxiomCanonicalHasherTest {

    @Test
    void lineNumberEditsProduceIdenticalMethodHash() {
        byte[] v1 = generateSampleClass("com/example/Calc", 42, 10, false);
        byte[] v2 = generateSampleClass("com/example/Calc", 42, 99, false);

        Map<String, String> h1 = new HashMap<>();
        Map<String, String> h2 = new HashMap<>();
        AxiomCanonicalHasher.hashClassBytes(v1, h1);
        AxiomCanonicalHasher.hashClassBytes(v2, h2);

        assertEquals(h1.get("M:com/example/Calc#compute()I"), h2.get("M:com/example/Calc#compute()I"));
        assertEquals(h1.get("H:com/example/Calc"), h2.get("H:com/example/Calc"));
    }

    @Test
    void methodBodyChangeMutatesOnlyThatMethodAtom() {
        byte[] v1 = generateSampleClass("com/example/Calc", 42, 10, false);
        byte[] v2 = generateSampleClass("com/example/Calc", 43, 10, false);

        Map<String, String> h1 = new HashMap<>();
        Map<String, String> h2 = new HashMap<>();
        AxiomCanonicalHasher.hashClassBytes(v1, h1);
        AxiomCanonicalHasher.hashClassBytes(v2, h2);

        assertNotEquals(h1.get("M:com/example/Calc#compute()I"), h2.get("M:com/example/Calc#compute()I"));
        assertEquals(h1.get("H:com/example/Calc"), h2.get("H:com/example/Calc"));
    }

    @Test
    void addingSubclassOverrideMutatesHierarchyVtableHash() {
        byte[] baseSub = generateSampleClass("com/example/SubRepo", 1, 10, false);
        byte[] withOverride = generateSampleClass("com/example/SubRepo", 1, 10, true);

        Map<String, String> h1 = new HashMap<>();
        Map<String, String> h2 = new HashMap<>();
        AxiomCanonicalHasher.hashClassBytes(baseSub, h1);
        AxiomCanonicalHasher.hashClassBytes(withOverride, h2);

        assertNotEquals(h1.get("H:com/example/SubRepo"), h2.get("H:com/example/SubRepo"));
    }

    private static byte[] generateSampleClass(String name, int returnVal, int lineNum, boolean addExtraOverride) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "compute", "()I", null, null);
        mv.visitCode();
        Label l0 = new Label();
        mv.visitLabel(l0);
        mv.visitLineNumber(lineNum, l0);
        mv.visitIntInsn(Opcodes.BIPUSH, returnVal);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();

        if (addExtraOverride) {
            MethodVisitor ov = cw.visitMethod(Opcodes.ACC_PUBLIC, "fetch", "()V", null, null);
            ov.visitCode();
            ov.visitInsn(Opcodes.RETURN);
            ov.visitMaxs(0, 1);
            ov.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }
}
