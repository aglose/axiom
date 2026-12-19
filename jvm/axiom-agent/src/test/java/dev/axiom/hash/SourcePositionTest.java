package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** A line added above a composable moves its code in the file and changes nothing it does. */
class SourcePositionTest {
    private static final String COMPOSER = "androidx/compose/runtime/ComposerKt";

    @Test
    void movedComposableKeepsItsAtoms() {
        assertEquals(atoms(composable(10, 7, "Hello")), atoms(composable(12, 7, "Hello")));
    }

    @Test
    void whatTheComposableDoesStillCounts() {
        Map<String, String> before = atoms(composable(10, 7, "Hello"));
        assertNotEquals(before, atoms(composable(10, 8, "Hello")), "the key of its group");
        assertNotEquals(before, atoms(composable(10, 7, "Goodbye")), "the text it shows");
    }

    @Test
    void movedSuspendLambdaKeepsItsAtoms() {
        assertEquals(atoms(suspendLambda(10, true)), atoms(suspendLambda(12, true)));
        assertNotEquals(atoms(suspendLambda(10, true)), atoms(suspendLambda(10, false)), "another annotation");
    }

    private static Map<String, String> atoms(byte[] bytecode) {
        Map<String, String> atoms = new TreeMap<>();
        AxiomCanonicalHasher.hashClassBytes(bytecode, atoms);
        return atoms;
    }

    /** What the Kotlin and Compose compilers emit for a composable on {@code line} of its file. */
    private static byte[] composable(int line, int key, String text) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "app/CardKt", null, "java/lang/Object", null);
        AnnotationVisitor map = cw.visitAnnotation("Lkotlin/jvm/internal/SourceDebugExtension;", false);
        AnnotationVisitor lines = map.visitArray("value");
        lines.visit(null, "SMAP\nCard.kt\n*L\n1#1," + line + ":1\n");
        lines.visitEnd();
        map.visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "Card",
                "(Landroidx/compose/runtime/Composer;I)V", null, null);
        AnnotationVisitor meta = mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", true);
        meta.visit("key", key);
        meta.visit("startOffset", line * 40);
        meta.visitEnd();
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitLdcInsn("C(Card)" + line + "@300L16:Card.kt#6tbt7u");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, COMPOSER, "sourceInformation",
                "(Landroidx/compose/runtime/Composer;Ljava/lang/String;)V", false);
        mv.visitLdcInsn(key);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitLdcInsn("app.Card (Card.kt:" + line + ")");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, COMPOSER, "traceEventStart", "(IIILjava/lang/String;)V", false);
        mv.visitLdcInsn(text);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "app/TextKt", "Text", "(Ljava/lang/String;)V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(4, 2);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] suspendLambda(int line, boolean otherAnnotation) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL, "app/CardKt$load$1", null, "java/lang/Object", null);
        AnnotationVisitor meta = cw.visitAnnotation("Lkotlin/coroutines/jvm/internal/DebugMetadata;", true);
        meta.visit("f", "Card.kt");
        meta.visit("l", new int[] {line});
        meta.visitEnd();
        if (otherAnnotation) cw.visitAnnotation("Lapp/Marker;", true).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
