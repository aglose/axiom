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

    @Test
    void constantPoolStringsThatOverflowTheInstructionLengthStillChangeTheHash() {
        for (String prefix : java.util.List.of("x".repeat(65_534), "中".repeat(21_844))) {
            assertNotEquals(constantHash(prefix + "a"), constantHash(prefix + "b"));
        }
    }

    private static String constantHash(String value) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "Rates", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "table", "()Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitLdcInsn(value);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        Map<String, String> atoms = new HashMap<>();
        AxiomCanonicalHasher.hashClassBytes(cw.toByteArray(), atoms);
        return atoms.get("M:Rates#table()Ljava/lang/String;");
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

    /** The path of the checkout says nothing about the files in it. */
    @org.junit.jupiter.api.Test
    void aCheckoutBelowADirectoryCalledBuildIsHashedLikeAnyOther(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
            throws Exception {
        java.util.List<java.util.Map<String, String>> atoms = new java.util.ArrayList<>();
        for (String checkout : java.util.List.of("plain/shop", "build/shop")) {
            java.nio.file.Path repo = temp.toRealPath().resolve(checkout);
            for (String file : java.util.List.of("app/src/main/res/raw/prices.json", "app/src/main/assets/rates.json",
                    "app/build/intermediates/assets/copy.json", "app/src/commonMain/composeResources/files/table.json")) {
                java.nio.file.Files.createDirectories(repo.resolve(file).getParent());
                java.nio.file.Files.writeString(repo.resolve(file), "{}");
            }
            java.nio.file.Files.createDirectories(repo.resolve("app/src/main/res/values"));
            java.nio.file.Files.writeString(repo.resolve("app/src/main/res/values/strings.xml"),
                    "<resources><string name=\"total\">Total</string></resources>");
            java.nio.file.Files.writeString(repo.resolve("app/src/main/AndroidManifest.xml"), "<manifest/>");
            atoms.add(AxiomCanonicalHasher.hashRepository(repo));
        }
        org.junit.jupiter.api.Assertions.assertFalse(atoms.get(0).isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(atoms.get(0), atoms.get(1));
    }
}
