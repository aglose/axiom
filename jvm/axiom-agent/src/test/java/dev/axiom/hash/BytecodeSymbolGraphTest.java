package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class BytecodeSymbolGraphTest {

    @Test
    void extractsInlineCallSitesConstValsAndDefaultBridges() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/demo/Caller", null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "TIMEOUT_MS", "I", null, 5000).visitEnd();

        // Synthetic $default bridge for Kotlin default parameter
        MethodVisitor def = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "greet$default", "(Ljava/lang/String;I)V", null, null);
        def.visitCode();
        def.visitInsn(Opcodes.RETURN);
        def.visitMaxs(0, 2);
        def.visitEnd();

        // Method containing Kotlin `$i$f$measureTime` inline expansion local variable
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "runWork", "()V", null, null);
        mv.visitCode();
        Label start = new Label();
        Label end = new Label();
        mv.visitLabel(start);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitLabel(end);
        mv.visitLocalVariable("$i$f$measureTime", "I", null, start, end, 1);
        mv.visitMaxs(0, 2);
        mv.visitEnd();
        cw.visitEnd();

        Map<String, Set<String>> inlineCallers = new TreeMap<>();
        Map<String, String> constVals = new TreeMap<>();
        Set<String> defaultBridges = new TreeSet<>();
        Map<String, Set<String>> reverseRefs = new TreeMap<>();

        BytecodeSymbolGraph.analyzeClass(cw.toByteArray(), inlineCallers, constVals, defaultBridges, reverseRefs);

        assertEquals(Set.of("com/demo/Caller"), inlineCallers.get("measureTime"));
        assertEquals("5000", constVals.get("com/demo/Caller#TIMEOUT_MS"));
        assertTrue(defaultBridges.contains("com/demo/Caller#greet"));
    }
}
