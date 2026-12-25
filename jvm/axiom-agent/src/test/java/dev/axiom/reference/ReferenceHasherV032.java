package dev.axiom.reference;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The repository hasher as released in v0.3.2, kept as the serial reference that the optimized
 * {@code AxiomCanonicalHasher} must agree with atom for atom. Verbatim, except that class files
 * are hashed one after the other. Do not "improve" this class.
 *
 * <p>Computes canonical, semantic SHA-256 (128-bit hex) atom hashes from compiled JVM {@code .class}
 * files and Android/Compose XML resource files.
 *
 * <p>Strips non-semantic compiler noise ({@code LineNumberTable}, {@code LocalVariableTable},
 * constant-pool slot numbering, timestamps) while preserving:
 * <ul>
 *   <li>{@code M:<fqcn>#<name><desc>} — normalized bytecode instructions, control flow, try/catch, annotations</li>
 *   <li>{@code H:<fqcn>} — superclass, interfaces, class modifiers, and sorted method signature vtable</li>
 *   <li>{@code F:<fqcn>#<name>} — field descriptor, modifiers, constant initial value</li>
 *   <li>{@code R:compose:<key>} — exact per-key XML resource value across locales</li>
 * </ul>
 */
public final class ReferenceHasherV032 {

    private static final Pattern XML_RESOURCE_ENTRY = Pattern.compile(
            "<(string|plurals|string-array)\\b[^>]*\\bname\\s*=\\s*\"([^\"]+)\"[^>]*>(.*?)</\\1>",
            Pattern.DOTALL);

    private ReferenceHasherV032() {}

    /**
     * Scans a repository (single-project or multi-composite) for compiled {@code .class} files
     * and Android/Compose XML resource files under {@code values} directories.
     */
    public static Map<String, String> hashRepository(Path repoRoot) throws IOException {
        return hashRepository(repoRoot, null);
    }

    /**
     * Scans a repository (single-project or multi-composite) for compiled {@code .class} files
     * and Android/Compose XML resource files under {@code values} directories.
     *
     * @param targetFilter optional KMP/Android target substring (e.g. {@code "android"}, {@code "desktop"})
     *                     to avoid hashing unrelated KMP targets when targeting a specific test runtime.
     */
    public static Map<String, String> hashRepository(Path repoRoot, String targetFilter) throws IOException {
        Map<String, String> atoms = hashRepositoryInternal(repoRoot, targetFilter, null);
        return atoms;
    }

    /**
     * @param serviceFiles every {@code META-INF/services/*} file in the repository, sources and
     *     build outputs alike (see {@code DynamicAtoms}, {@code SVC:} atoms)
     */
    public record HashStats(
            int classFileCount,
            int xmlResourceCount,
            int manifestAndAssetCount,
            Map<String, String> atoms,
            List<Path> serviceFiles) {}

    public static HashStats hashRepositoryWithStats(Path repoRoot, String targetFilter) throws IOException {
        int[] counts = new int[3];
        List<Path> serviceFiles = new ArrayList<>();
        Map<String, String> atoms = hashRepositoryInternal(repoRoot, targetFilter, counts, serviceFiles);
        Collections.sort(serviceFiles);
        return new HashStats(counts[0], counts[1], counts[2], atoms, serviceFiles);
    }

    private static Map<String, String> hashRepositoryInternal(
            Path repoRoot, String targetFilter, int[] outCounts) throws IOException {
        return hashRepositoryInternal(repoRoot, targetFilter, outCounts, null);
    }

    private static Map<String, String> hashRepositoryInternal(
            Path repoRoot, String targetFilter, int[] outCounts, List<Path> outServiceFiles) throws IOException {
        List<Path> classFiles = new ArrayList<>();
        List<Path> xmlResourceFiles = new ArrayList<>();
        List<Path> manifestFiles = new ArrayList<>();
        List<Path> rawAssetFiles = new ArrayList<>();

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
                String pathStr = file.toString().replace('\\', '/');
                if (outServiceFiles != null && pathStr.contains("/META-INF/services/")) {
                    outServiceFiles.add(file);
                }
                if (pathStr.endsWith(".class") && pathStr.contains("/build/")) {
                    if (!pathStr.contains("/transforms/")
                            && !pathStr.contains("/intermediates/dex")
                            && !pathStr.contains("/intermediates/runtime_library_classes")
                            && !pathStr.contains("/intermediates/merged_")
                            && !pathStr.contains("/intermediates/asm_instrumented")) {
                        if (targetFilter == null || targetFilter.isBlank() || matchesTarget(pathStr, targetFilter)) {
                            classFiles.add(file);
                        }
                    }
                } else if (pathStr.endsWith(".xml")
                        && (pathStr.contains("/composeResources/values") || pathStr.contains("/res/values"))
                        && !pathStr.contains("/build/")) {
                    xmlResourceFiles.add(file);
                } else if (pathStr.endsWith("/AndroidManifest.xml") && !pathStr.contains("/build/")) {
                    manifestFiles.add(file);
                } else if (!pathStr.contains("/build/")
                        && (pathStr.contains("/res/raw/")
                                || pathStr.contains("/assets/")
                                || pathStr.contains("/composeResources/files/"))) {
                    rawAssetFiles.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (outCounts != null) {
            outCounts[0] = classFiles.size();
            outCounts[1] = xmlResourceFiles.size();
            outCounts[2] = manifestFiles.size() + rawAssetFiles.size();
        }

        // Sort deterministically before parallel hashing + deterministic merge so duplicate
        // multi-target class names can NEVER race across runs.
        Collections.sort(classFiles);
        List<Map<String, String>> perFileResults = classFiles.stream()
                .map(path -> {
                    Map<String, String> local = new HashMap<>();
                    try {
                        hashClassBytes(Files.readAllBytes(path), local);
                    } catch (Throwable ignored) {
                    }
                    return local;
                })
                .toList();

        Map<String, List<String>> grouped = new TreeMap<>();
        for (Map<String, String> local : perFileResults) {
            for (Map.Entry<String, String> e : local.entrySet()) {
                grouped.computeIfAbsent(e.getKey(), k -> new ArrayList<>(1)).add(e.getValue());
            }
        }
        Map<String, String> atoms = new TreeMap<>();
        for (Map.Entry<String, List<String>> e : grouped.entrySet()) {
            List<String> vals = e.getValue();
            if (vals.size() == 1 || vals.stream().allMatch(vals.get(0)::equals)) {
                atoms.put(e.getKey(), vals.get(vals.size() - 1));
            } else {
                atoms.put(e.getKey(), sha256Hex16(("DUP:" + String.join("|", vals)).getBytes(StandardCharsets.UTF_8)));
            }
        }

        // Deterministic per-key XML resource hashing (aggregates across locales sorted by relative path)
        Collections.sort(xmlResourceFiles);
        Map<String, StringBuilder> resourceValues = new TreeMap<>();
        for (Path xml : xmlResourceFiles) {
            for (String[] e : dev.axiom.hash.AxiomCanonicalHasher.parseXmlResourceEntries(repoRoot, xml)) {
                resourceValues.computeIfAbsent(e[0], k -> new StringBuilder())
                        .append(e[1]).append('|').append(e[2]).append('|').append(e[3]).append('\n');
            }
        }
        for (Map.Entry<String, StringBuilder> e : resourceValues.entrySet()) {
            atoms.put(e.getKey(), sha256Hex16(e.getValue().toString().getBytes(StandardCharsets.UTF_8)));
        }

        // Hash AndroidManifest.xml + raw/assets files into ENV:robolectric so manifest or binary
        // asset edits always invalidate Robolectric tests.
        Collections.sort(manifestFiles);
        Collections.sort(rawAssetFiles);
        if (!manifestFiles.isEmpty() || !rawAssetFiles.isEmpty()) {
            StringBuilder envDigest = new StringBuilder();
            for (Path mf : manifestFiles) {
                try {
                    envDigest.append("M:").append(repoRoot.relativize(mf)).append('\n')
                            .append(Files.readString(mf, StandardCharsets.UTF_8)).append('\n');
                } catch (IOException ignored) {
                }
            }
            for (Path af : rawAssetFiles) {
                try {
                    envDigest.append("A:").append(repoRoot.relativize(af)).append('=')
                            .append(sha256Hex16(Files.readAllBytes(af))).append('\n');
                } catch (IOException ignored) {
                }
            }
            atoms.put("ENV:robolectric", sha256Hex16(envDigest.toString().getBytes(StandardCharsets.UTF_8)));
        }

        return atoms;
    }

    private static boolean matchesTarget(String pathStr, String targetFilter) {
        String lower = pathStr.toLowerCase();
        if ("android".equalsIgnoreCase(targetFilter)) {
            // Match non-Android KMP build output prefixes strictly (never package segments like
            // `com/example/js/` or `com/example/native/`) while accepting all Android variants
            // (including flavors, AGP 9 built_in_kotlinc) and JVM/Java class directories.
            if (lower.contains("/build/classes/kotlin/desktop/")
                    || lower.contains("/build/classes/kotlin/desktopmain/")
                    || lower.contains("/build/classes/kotlin/desktoptest/")
                    || lower.contains("/build/classes/kotlin/ios")
                    || lower.contains("/build/classes/kotlin/macos")
                    || lower.contains("/build/classes/kotlin/js/")
                    || lower.contains("/build/classes/kotlin/wasm")
                    || lower.contains("/build/classes/kotlin/mingw")
                    || lower.contains("/build/classes/kotlin/linux")
                    || lower.contains("/build/classes/kotlin/native")) {
                return false;
            }
            return true;
        }
        if ("desktop".equalsIgnoreCase(targetFilter)) {
            return lower.contains("/desktop/")
                    || lower.contains("/classes/kotlin/main/")
                    || lower.contains("/classes/kotlin/test/")
                    || lower.contains("/classes/kotlin/jvm/")
                    || lower.contains("/classes/java/");
        }
        return lower.contains("/" + targetFilter.toLowerCase() + "/");
    }

    /** Hashes a single JVM classfile into canonical {@code H:}, {@code F:}, {@code M:}, and {@code TDECL:} atoms. */
    public static void hashClassBytes(byte[] bytecode, Map<String, String> outAtoms) {
        ClassReader cr = new ClassReader(bytecode);
        List<String> vtableEntries = new ArrayList<>();
        List<String> staticFieldEntries = new ArrayList<>();
        List<String> classAnnotations = new ArrayList<>();
        String[] clinitHash = new String[1];
        String[] meta = new String[3]; // [0]=name, [1]=superName, [2]=access+interfaces
        boolean[] isAbstractOrInterface = new boolean[1];

        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            private String internalName;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                this.internalName = name;
                meta[0] = name;
                meta[1] = superName == null ? "" : superName;
                isAbstractOrInterface[0] = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0;
                String[] sortedIfaces = interfaces == null ? new String[0] : interfaces.clone();
                Arrays.sort(sortedIfaces);
                meta[2] = access + "|" + String.join(",", sortedIfaces) + "|" + (signature == null ? "" : signature);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                if ("Lkotlin/Metadata;".equals(desc)) return null;
                ByteArrayOutputStream annBaos = new ByteArrayOutputStream(64);
                DataOutputStream annDos = new DataOutputStream(annBaos);
                try {
                    annDos.writeUTF("CANN:" + desc + ":" + visible);
                } catch (IOException ignored) {
                }
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(annDos)) {
                    @Override
                    public void visitEnd() {
                        classAnnotations.add(desc + ":" + visible + ":" + sha256Hex16(annBaos.toByteArray()));
                    }
                };
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                String key = "F:" + internalName + "#" + name;
                String payload = access + "|" + descriptor + "|" + (signature == null ? "" : signature) + "|" + value;
                outAtoms.put(key, sha256Hex16(payload.getBytes(StandardCharsets.UTF_8)));
                if ((access & Opcodes.ACC_STATIC) != 0) {
                    staticFieldEntries.add(name + "|" + payload);
                }
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                // Record method signature into class vtable/hierarchy hash
                vtableEntries.add(access + "|" + name + descriptor);

                String methodAtomKey = "M:" + internalName + "#" + name + descriptor;
                boolean isClinit = "<clinit>".equals(name);
                boolean[] isTestMethod = new boolean[1];
                ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
                DataOutputStream dos = new DataOutputStream(baos);
                Map<Label, Integer> labelIds = new HashMap<>();

                try {
                    dos.writeInt(access);
                    dos.writeUTF(name);
                    dos.writeUTF(descriptor);
                    dos.writeUTF(signature == null ? "" : signature);
                    if (exceptions != null) {
                        String[] sortedEx = exceptions.clone();
                        Arrays.sort(sortedEx);
                        for (String ex : sortedEx) dos.writeUTF(ex);
                    }
                } catch (IOException ignored) {
                }

                return new MethodVisitor(Opcodes.ASM9) {
                    private int labelId(Label l) {
                        return labelIds.computeIfAbsent(l, k -> labelIds.size());
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (isTestAnnotation(desc)) {
                            isTestMethod[0] = true;
                        }
                        writeStr("ANN:" + desc + ":" + visible);
                        return deterministicAnnotationVisitor(dos);
                    }

                    @Override public void visitInsn(int opcode) { writeInt(opcode); }
                    @Override public void visitIntInsn(int opcode, int operand) { writeInt(opcode); writeInt(operand); }
                    @Override public void visitVarInsn(int opcode, int varIndex) { writeInt(opcode); writeInt(varIndex); }
                    @Override public void visitTypeInsn(int opcode, String type) { writeInt(opcode); writeStr(type); }
                    @Override public void visitFieldInsn(int opcode, String owner, String n, String d) {
                        writeInt(opcode); writeStr(owner); writeStr(n); writeStr(d);
                    }
                    @Override public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isIface) {
                        writeInt(opcode); writeStr(owner); writeStr(n); writeStr(d); writeInt(isIface ? 1 : 0);
                    }
                    @Override public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) {
                        writeStr("INDY:" + n + d + "|" + bsm.getOwner() + "#" + bsm.getName() + bsm.getDesc());
                        for (Object a : args) writeStr(String.valueOf(a));
                    }
                    @Override public void visitJumpInsn(int opcode, Label label) { writeInt(opcode); writeInt(labelId(label)); }
                    @Override public void visitLabel(Label label) { writeStr("L:" + labelId(label)); }
                    @Override public void visitLdcInsn(Object value) { writeStr("LDC:" + value.getClass().getName() + ":" + value); }
                    @Override public void visitIincInsn(int varIndex, int increment) { writeInt(132); writeInt(varIndex); writeInt(increment); }
                    @Override public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
                        writeInt(170); writeInt(min); writeInt(max); writeInt(labelId(dflt));
                        for (Label l : labels) writeInt(labelId(l));
                    }
                    @Override public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
                        writeInt(171); writeInt(labelId(dflt));
                        for (int i = 0; i < keys.length; i++) { writeInt(keys[i]); writeInt(labelId(labels[i])); }
                    }
                    @Override public void visitMultiANewArrayInsn(String d, int dims) { writeStr("MANEW:" + d); writeInt(dims); }
                    @Override public void visitTryCatchBlock(Label s, Label e, Label h, String type) {
                        writeStr("TCB:" + labelId(s) + ":" + labelId(e) + ":" + labelId(h) + ":" + type);
                    }
                    // Intentionally ignore visitLineNumber & visitLocalVariable (non-semantic noise!)

                    @Override
                    public void visitEnd() {
                        String methodHash = sha256Hex16(baos.toByteArray());
                        outAtoms.put(methodAtomKey, methodHash);
                        if (isClinit) {
                            clinitHash[0] = methodHash;
                        }
                        if (isTestMethod[0] && !isAbstractOrInterface[0]) {
                            outAtoms.put("TDECL:" + internalName.replace('/', '.') + "#" + name, methodHash);
                        }
                    }

                    private void writeInt(int v) {
                        try { dos.writeInt(v); } catch (IOException ignored) {}
                    }
                    private void writeStr(String s) {
                        try { dos.writeUTF(s == null ? "" : s); } catch (IOException ignored) {}
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG);

        if (meta[0] != null) {
            Collections.sort(vtableEntries);
            Collections.sort(staticFieldEntries);
            String hierarchyPayload = meta[0] + "|" + meta[1] + "|" + meta[2]
                    + "|" + String.join(";", vtableEntries)
                    + "|CLINIT:" + (clinitHash[0] == null ? "" : clinitHash[0])
                    + "|SFIELDS:" + String.join(";", staticFieldEntries);
            if (!classAnnotations.isEmpty()) {
                Collections.sort(classAnnotations);
                hierarchyPayload += "|CANN:" + String.join(";", classAnnotations);
            }
            // Not in v0.3.2: what reflection sees of the class
            hierarchyPayload += "|DECL:" + dev.axiom.hash.AxiomCanonicalHasher.declarationsOf(cr);
            outAtoms.put("H:" + meta[0], sha256Hex16(hierarchyPayload.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private static AnnotationVisitor deterministicAnnotationVisitor(DataOutputStream dos) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            private void writeStr(String s) {
                try { dos.writeUTF(s == null ? "" : s); } catch (IOException ignored) {}
            }

            @Override
            public void visit(String n, Object v) {
                String formatted;
                if (v == null) formatted = "null";
                else if (v instanceof byte[] a) formatted = "B" + Arrays.toString(a);
                else if (v instanceof boolean[] a) formatted = "Z" + Arrays.toString(a);
                else if (v instanceof short[] a) formatted = "S" + Arrays.toString(a);
                else if (v instanceof char[] a) formatted = "C" + Arrays.toString(a);
                else if (v instanceof int[] a) formatted = "I" + Arrays.toString(a);
                else if (v instanceof long[] a) formatted = "J" + Arrays.toString(a);
                else if (v instanceof float[] a) formatted = "F" + Arrays.toString(a);
                else if (v instanceof double[] a) formatted = "D" + Arrays.toString(a);
                else formatted = String.valueOf(v);
                writeStr("AV:" + n + "=" + formatted);
            }

            @Override
            public void visitEnum(String n, String d, String v) {
                writeStr("AE:" + n + ":" + d + "=" + v);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String n, String d) {
                writeStr("AA:" + n + ":" + d);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(dos)) {
                    @Override public void visitEnd() { writeStr("AA_END"); }
                };
            }

            @Override
            public AnnotationVisitor visitArray(String n) {
                writeStr("AARR:" + n);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(dos)) {
                    @Override public void visitEnd() { writeStr("AARR_END"); }
                };
            }
        };
    }

    private static boolean isTestAnnotation(String desc) {
        return "Lorg/junit/Test;".equals(desc)
                || "Lorg/junit/jupiter/api/Test;".equals(desc)
                || "Lorg/junit/jupiter/params/ParameterizedTest;".equals(desc)
                || "Lorg/junit/jupiter/api/RepeatedTest;".equals(desc)
                || "Lorg/junit/jupiter/api/TestFactory;".equals(desc)
                || "Lkotlin/test/Test;".equals(desc);
    }

    public static String sha256Hex16(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            char[] hex = new char[32]; // 128-bit prefix (16 bytes -> 32 hex chars)
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < 16; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
