package dev.axiom.hash;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Extracts a version-stable Kotlin/Java cross-module symbol &amp; inline/const reference graph
 * directly from compiled {@code .class} files with zero {@code kotlin-stdlib} or K2 API lock-in:
 * <ul>
 *   <li>Kotlin {@code inline} call sites via {@code LocalVariableTable} {@code $i$f$<name>} markers.</li>
 *   <li>Kotlin/Java {@code const val} / {@code static final} compile-time constants via {@code ConstantValue}.</li>
 *   <li>Kotlin default-parameter bridges via synthetic {@code <name>$default} methods.</li>
 *   <li>Exact class-to-class bytecode reference edges for fine-grained reverse impact analysis.</li>
 * </ul>
 */
public final class BytecodeSymbolGraph {

    private BytecodeSymbolGraph() {}

    public record Graph(
            Map<String, Set<String>> inlineCallers,
            Map<String, String> constVals,
            Set<String> defaultBridges,
            Map<String, Set<String>> reverseClassRefs) {}

    public static Graph buildFromRepo(Path repoRoot, String targetFilter) throws IOException {
        List<Path> classFiles = new ArrayList<>();
        Files.walkFileTree(repoRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (name.equals(".git") || name.equals(".gradle") || name.equals(".idea")
                        || name.equals("node_modules") || name.equals(".kotlin")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String p = file.toString();
                if (p.endsWith(".class") && p.contains("/build/")
                        && !p.contains("/transforms/")
                        && !p.contains("/intermediates/dex")
                        && !p.contains("/intermediates/runtime_library_classes")) {
                    if (targetFilter == null || targetFilter.isBlank()
                            || p.toLowerCase().contains("/" + targetFilter.toLowerCase() + "/")
                            || ("android".equalsIgnoreCase(targetFilter) && (p.contains("/androidHostTest/") || p.contains("/classes/kotlin/main/")))) {
                        classFiles.add(file);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(classFiles);

        Map<String, Set<String>> inlineCallers = new TreeMap<>();
        Map<String, String> constVals = new TreeMap<>();
        Set<String> defaultBridges = new TreeSet<>();
        Map<String, Set<String>> reverseRefs = new TreeMap<>();

        for (Path cf : classFiles) {
            try {
                analyzeClass(Files.readAllBytes(cf), inlineCallers, constVals, defaultBridges, reverseRefs);
            } catch (Throwable ignored) {
            }
        }
        return new Graph(inlineCallers, constVals, defaultBridges, reverseRefs);
    }

    public static void analyzeClass(
            byte[] bytecode,
            Map<String, Set<String>> inlineCallers,
            Map<String, String> constVals,
            Set<String> defaultBridges,
            Map<String, Set<String>> reverseRefs) {
        ClassReader cr = new ClassReader(bytecode);
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            private String currentClass;

            @Override
            public void visit(int version, int access, String name, String sig, String superName, String[] interfaces) {
                this.currentClass = name;
                addRef(superName);
                if (interfaces != null) {
                    for (String i : interfaces) addRef(i);
                }
            }

            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                if ((access & Opcodes.ACC_STATIC) != 0 && (access & Opcodes.ACC_FINAL) != 0 && value != null) {
                    constVals.put(currentClass + "#" + name, String.valueOf(value));
                }
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
                if ((access & Opcodes.ACC_SYNTHETIC) != 0 && name.endsWith("$default")) {
                    defaultBridges.add(currentClass + "#" + name.substring(0, name.length() - "$default".length()));
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String n, String d) {
                        addRef(owner);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isIface) {
                        addRef(owner);
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (!type.startsWith("[")) addRef(type);
                    }

                    @Override
                    public void visitLocalVariable(String varName, String d, String s, Label start, Label end, int idx) {
                        // Kotlin emits `$i$f$<inlineFunName>` local variables at every inline expansion site.
                        if (varName != null && varName.startsWith("$i$f$") && varName.length() > 5) {
                            String inlineName = varName.substring(5);
                            inlineCallers.computeIfAbsent(inlineName, k -> new TreeSet<>()).add(currentClass);
                        }
                    }
                };
            }

            private void addRef(String target) {
                if (target == null || target.equals(currentClass)
                        || target.startsWith("java/")
                        || target.startsWith("kotlin/")
                        || target.startsWith("kotlinx/")) {
                    return;
                }
                reverseRefs.computeIfAbsent(target, k -> new TreeSet<>()).add(currentClass);
            }
        }, 0); // Must NOT skip debug info so LocalVariableTable `$i$f$` markers are visited!
    }
}
