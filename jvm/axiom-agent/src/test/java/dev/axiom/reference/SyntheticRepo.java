package dev.axiom.reference;

import dev.axiom.boot.AxiomProbes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * A small repository that has every shape the hasher and the selection treat specially: build
 * variants that define the same class differently, overloaded test methods, class names that
 * sort in surprising places, class files that are cut off or not class files at all, every kind
 * of instruction and constant, resources, manifests, assets, service files and lookups.
 */
public final class SyntheticRepo {

    public final Path root;
    public final Path witnessDir;
    /** Test ids of the witnesses, as recorded. */
    public final List<String> testIds = new ArrayList<>();

    private SyntheticRepo(Path root, Path witnessDir) {
        this.root = root;
        this.witnessDir = witnessDir;
    }

    public static final String[] MODULES = {"app", "core/model", "feature/login"};
    /** Class names per module; chosen for how they sort, not for how they read. */
    public static final String[] CLASS_NAMES = {
        "com/demo/Foo", "com/demo/Foo$Bar", "com/demo/Foo$Bar$1", "com/demo/FooBar", "com/demo/Foo#Odd", "com/demo/Foo!",
        "com/demo/a/Deep", "com/demo/a", "Zed", "com/demo/Ünïcode", "com/demo/中文", "com/demo/Foo-Kt"
    };

    public static SyntheticRepo create(Path dir, long seed) throws IOException {
        Path root = Files.createDirectories(dir.resolve("repo"));
        SyntheticRepo repo = new SyntheticRepo(root, dir.resolve("witness"));
        for (int m = 0; m < MODULES.length; m++) {
            String module = MODULES[m];
            for (int c = 0; c < CLASS_NAMES.length; c++) {
                String name = CLASS_NAMES[c].replace("com/demo", "com/demo/m" + m);
                // the same class in several variants and targets: the last path wins
                write(root.resolve(module + "/build/tmp/kotlin-classes/debug/" + name + ".class"), mainClass(name, seed + c, 0));
                if (c % 2 == 0) {
                    write(root.resolve(module + "/build/tmp/kotlin-classes/release/" + name + ".class"), mainClass(name, seed + c, 1));
                }
                if (c % 3 == 0) {
                    write(root.resolve(module + "/build/classes/kotlin/desktop/main/" + name + ".class"), mainClass(name, seed + c, 2));
                }
                if (c % 4 == 0) {
                    write(root.resolve(module + "/build/classes/java/main/" + name + ".class"), mainClass(name, seed + c, 3));
                }
            }
            for (int t = 0; t < 4; t++) {
                String name = "com/demo/m" + m + "/Some" + t + "Test";
                write(root.resolve(module + "/build/tmp/kotlin-classes/debugUnitTest/" + name + ".class"), testClass(name, seed + t, 4, false));
            }
            write(root.resolve(module + "/build/tmp/kotlin-classes/debugUnitTest/com/demo/m" + m + "/AbstractBaseTest.class"),
                    testClass("com/demo/m" + m + "/AbstractBaseTest", seed, 2, true));

            // not class files, half class files, class files the hasher must not look at
            byte[] whole = mainClass("com/demo/m" + m + "/CutOff", seed, 0);
            write(root.resolve(module + "/build/tmp/kotlin-classes/debug/com/demo/m" + m + "/CutOff.class"), Arrays.copyOf(whole, whole.length * 2 / 3));
            write(root.resolve(module + "/build/tmp/kotlin-classes/debug/com/demo/m" + m + "/Garbage.class"), "not a class file".getBytes(StandardCharsets.UTF_8));
            write(root.resolve(module + "/build/tmp/kotlin-classes/debug/com/demo/m" + m + "/Empty.class"), new byte[0]);
            write(root.resolve(module + "/build/intermediates/dex/debug/com/demo/Dexed.class"), mainClass("com/demo/Dexed", seed, 0));
            write(root.resolve(module + "/build/intermediates/transforms/x/com/demo/Transformed.class"), mainClass("com/demo/Transformed", seed, 0));
            write(root.resolve(module + "/src/main/java/com/demo/NotInBuild.class"), mainClass("com/demo/NotInBuild", seed, 0));
            write(root.resolve(module + "/node_modules/pkg/build/Skipped.class"), mainClass("com/demo/Skipped", seed, 0));
            write(root.resolve(module + "/.gradle/build/Skipped.class"), mainClass("com/demo/Skipped2", seed, 0));
            Files.createDirectories(root.resolve(module + "/build/tmp/kotlin-classes/debug/com/demo/Directory.class"));

            // resources
            write(root.resolve(module + "/src/main/res/values/strings.xml"),
                    "<resources>\n  <string name=\"title_" + m + "\">Title " + m + "</string>\n  <string name=\"shared\">Shared " + m + "</string>\n"
                            + "  <plurals name=\"items\"><item quantity=\"one\">%d item</item><item quantity=\"other\">%d items</item></plurals>\n"
                            + "  <string-array name=\"choices\"><item>a</item><item>b</item></string-array>\n</resources>\n");
            write(root.resolve(module + "/src/main/res/values-de/strings.xml"),
                    "<resources>\n  <string name=\"title_" + m + "\">Titel " + m + "</string>\n  <string name=\"shared\">Geteilt über " + m + "</string>\n</resources>\n");
            write(root.resolve(module + "/src/commonMain/composeResources/values/strings.xml"),
                    "<resources><string name=\"compose_" + m + "\">Compose " + m + "</string><string name=\"shared\">x</string></resources>\n");
            write(root.resolve(module + "/build/generated/res/values/generated.xml"), "<resources><string name=\"gen\">not hashed</string></resources>\n");
            write(root.resolve(module + "/src/main/AndroidManifest.xml"), "<manifest package=\"com.demo.m" + m + "\"/>\n");
            write(root.resolve(module + "/src/main/assets/config.json"), "{\"module\":" + m + "}\n");
            write(root.resolve(module + "/src/main/res/raw/blob.bin"), new byte[] {1, 2, 3, (byte) m});
            // looked up by tests: a file, a classpath resource (source and processed copy), a service
            write(root.resolve(module + "/src/test/resources/fixtures/m" + m + "/data.json"), "{\"fixture\":" + m + "}\n");
            write(root.resolve(module + "/build/resources/test/fixtures/m" + m + "/data.json"), "{\"fixture\":" + m + "}\n");
            write(root.resolve(module + "/src/main/resources/META-INF/services/com.demo.spi.Plugin"),
                    "# providers\ncom.demo.m" + m + ".Foo\ncom.demo.m" + m + ".FooBar # trailing comment\norg.elsewhere.NotHere\n");
            write(root.resolve(module + "/build/resources/main/META-INF/services/com.demo.spi.Plugin"),
                    "# providers\ncom.demo.m" + m + ".Foo\ncom.demo.m" + m + ".FooBar # trailing comment\norg.elsewhere.NotHere\n");
            write(root.resolve(module + "/src/main/kotlin/com/demo/Foo.kt"), "class Foo\n");
            write(root.resolve(module + "/build.gradle.kts"), "plugins { }\n");
        }
        write(root.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        write(root.resolve("AndroidManifest.xml"), "<manifest/>\n");
        repo.writeWitnesses(seed);
        return repo;
    }

    // ---- witnesses ------------------------------------------------------------------------

    private void writeWitnesses(long seed) throws IOException {
        Random r = new Random(seed * 31 + 7);
        Path repoReal = root.toRealPath();
        StringBuilder[] files = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        for (int m = 0; m < MODULES.length; m++) {
            String pkg = "com/demo/m" + m;
            for (int t = 0; t < 4; t++) {
                String cls = pkg + "/Some" + t + "Test";
                for (int j = 0; j < 4; j++) {
                    String method = j == 3 ? "overloaded" : "test" + j;
                    String id = cls.replace('/', '.') + "#" + method;
                    if (!testIds.contains(id)) testIds.add(id);
                    List<String> atoms = new ArrayList<>();
                    atoms.add("H:" + cls);
                    atoms.add("M:" + cls + "#" + method + "()V");
                    int touched = r.nextInt(6);
                    for (int k = 0; k < touched; k++) {
                        String target = CLASS_NAMES[r.nextInt(CLASS_NAMES.length)].replace("com/demo", "com/demo/m" + r.nextInt(MODULES.length));
                        atoms.add("H:" + target);
                        atoms.add("M:" + target + "#method" + r.nextInt(3) + "(ILjava/lang/String;)I");
                        if (r.nextBoolean()) atoms.add("F:" + target + "#counter");
                    }
                    if (r.nextInt(4) == 0) atoms.add("H:org/library/External" + r.nextInt(5));
                    if (r.nextInt(4) == 0) atoms.add("ENV:robolectric");
                    if (r.nextInt(4) == 0) atoms.add("R:android:string:title_" + m);
                    if (r.nextInt(5) == 0) atoms.add("R:compose:compose_" + m);
                    if (r.nextInt(3) == 0 && !atoms.isEmpty()) atoms.add(atoms.get(0)); // recorded twice
                    boolean noAtoms = r.nextInt(12) == 0;
                    List<String> lookups = new ArrayList<>();
                    List<String> taints = new ArrayList<>();
                    String site = cls + "#" + method;
                    switch (r.nextInt(9)) {
                        case 0 -> lookups.add(lookup("FILE", repoReal.resolve(MODULES[m] + "/src/test/resources/fixtures/m" + m + "/data.json").toString(), "", site));
                        case 1 -> lookups.add(lookup("RES", "fixtures/m" + m + "/data.json",
                                repoReal.resolve(MODULES[m] + "/build/resources/test/fixtures/m" + m + "/data.json").toUri().toString(), site));
                        case 2 -> lookups.add(lookup("SVC", "com.demo.spi.Plugin",
                                repoReal.resolve(MODULES[m] + "/build/resources/main/META-INF/services/com.demo.spi.Plugin").toUri().toString(), site));
                        case 3 -> lookups.add(lookup("CLASS", pkg.replace('/', '.') + ".FooBar", "", site));
                        case 4 -> lookups.add(lookup("FILE", "/definitely/not/in/the/repo.txt", "", site));
                        case 5 -> taints.add("REFLECTION_CLASS_FOR_NAME:" + site);
                        default -> { }
                    }
                    boolean passed = r.nextInt(10) != 0;
                    StringBuilder line = new StringBuilder();
                    line.append("{\"test\":\"").append(id).append("\",\"passed\":").append(passed)
                            .append(",\"duration_us\":").append(100 + r.nextInt(5000));
                    if (r.nextInt(8) != 0) line.append(",\"sealed\":").append(taints.isEmpty()); // else: an old recorder
                    line.append(",\"taints\":").append(json(taints)).append(",\"static_writes\":[],\"lookups\":").append(json(lookups))
                            .append(",\"atoms\":").append(json(noAtoms ? List.of() : atoms)).append("}\n");
                    // a test may be recorded in several files (shards, retries): its witnesses are merged
                    files[r.nextInt(files.length)].append(line);
                    if (r.nextInt(4) == 0) {
                        files[r.nextInt(files.length)].append("{\"test\":\"").append(id).append("\",\"passed\":true,\"duration_us\":")
                                .append(9000 + r.nextInt(1000)).append(",\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[],\"atoms\":[\"H:")
                                .append(pkg).append("/Foo\"]}\n\n");
                    }
                }
            }
        }
        write(witnessDir.resolve("b/shard.jsonl"), files[0].toString());
        write(witnessDir.resolve("a/shard.jsonl"), files[1].toString());
        write(witnessDir.resolve("a/retry/shard.jsonl"), files[2].toString());
        write(witnessDir.resolve("a/notes.txt"), "{\"test\":\"not.A#witness\"}\n");
    }

    private static String lookup(String kind, String target, String urls, String site) {
        return kind + "|" + AxiomProbes.encodeField(target) + "|" + AxiomProbes.encodeField(urls) + "|" + AxiomProbes.encodeField(site);
    }

    private static String json(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            sb.append(i > 0 ? "," : "").append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    // ---- class files ----------------------------------------------------------------------

    /** @param variant 0 is the base; other values change a body, add a method or change a constant */
    public static byte[] mainClass(String name, long seed, int variant) {
        Random r = new Random(seed * 1_000_003L + name.hashCode());
        ClassWriter cw = new ClassWriter(0);
        boolean isInterface = name.endsWith("$Bar");
        cw.visit(Opcodes.V17, isInterface ? Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE : Opcodes.ACC_PUBLIC,
                name, r.nextBoolean() ? "Ljava/lang/Object;Ljava/lang/Comparable<Ljava/lang/String;>;" : null, "java/lang/Object",
                r.nextBoolean() ? new String[] {"java/lang/Runnable", "java/io/Closeable"} : null);
        AnnotationVisitor meta = cw.visitAnnotation("Lkotlin/Metadata;", true);
        meta.visit("mv", new int[] {1, 9, 0});
        meta.visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "counter", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "counter", "J", null, null).visitEnd(); // same name, another type: legal in a class file
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "LIMIT", "I", null, 100 + (variant == 3 ? 1 : 0)).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "NAME", "Ljava/lang/String;", "Ljava/lang/String;", "näme|" + name).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "BIG", "J", null, 1L << 40).visitEnd();
        cw.visitField(Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "RATIO", "D", null, 0.25d).visitEnd();
        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(1, 1);
        clinit.visitEnd();
        for (int j = 0; j < 3; j++) {
            method(cw, name, Opcodes.ACC_PUBLIC, "method" + j, "(ILjava/lang/String;)I", r, variant == 1 && j == 0, false);
        }
        if (variant == 2) method(cw, name, Opcodes.ACC_PUBLIC, "onlyInThisVariant", "()V", r, false, false);
        MethodVisitor abs = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "abstractOne", "(J)V", "<T:Ljava/lang/Object;>(J)V",
                new String[] {"java/lang/IllegalStateException", "java/io/IOException"});
        abs.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** A test class: three test methods, two overloads that share one {@code TDECL:} atom, one helper. */
    public static byte[] testClass(String name, long seed, int tests, boolean isAbstract) {
        Random r = new Random(seed * 7_919L + name.hashCode());
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | (isAbstract ? Opcodes.ACC_ABSTRACT : 0), name, null, "java/lang/Object", null);
        String[] annotations = {"Lorg/junit/Test;", "Lorg/junit/jupiter/api/Test;", "Lkotlin/test/Test;", "Lorg/junit/jupiter/params/ParameterizedTest;"};
        for (int j = 0; j < tests - 1; j++) {
            method(cw, name, Opcodes.ACC_PUBLIC, "test" + j, "()V", r, false, true, annotations[j % annotations.length]);
        }
        method(cw, name, Opcodes.ACC_PUBLIC, "overloaded", "()V", r, false, true, "Lorg/junit/Test;");
        method(cw, name, Opcodes.ACC_PUBLIC, "overloaded", "(I)V", r, false, true, "Lorg/junit/jupiter/api/RepeatedTest;");
        method(cw, name, Opcodes.ACC_PRIVATE, "helper", "()V", r, false, false);
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** A test class with one more test method than {@link #testClass}, to stand for a new test. */
    public static byte[] testClassWithNewTest(String name, long seed, int tests) {
        Random r = new Random(seed * 7_919L + name.hashCode());
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        for (int j = 0; j < tests; j++) {
            method(cw, name, Opcodes.ACC_PUBLIC, "brandNew" + j, "()V", r, false, true, "Lorg/junit/Test;");
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void method(ClassWriter cw, String owner, int access, String name, String desc, Random r, boolean changed, boolean test) {
        method(cw, owner, access, name, desc, r, changed, test, "Lorg/junit/Test;");
    }

    /** Not runnable, not even verifiable: the hasher only reads the instructions. Every visit method it has is used. */
    private static void method(
            ClassWriter cw, String owner, int access, String name, String desc, Random r, boolean changed, boolean test, String testAnnotation) {
        MethodVisitor mv = cw.visitMethod(access, name, desc, r.nextInt(4) == 0 ? "<T:Ljava/lang/Object;>" + desc : null,
                r.nextInt(3) == 0 ? new String[] {"java/lang/RuntimeException", "java/io/IOException", "java/lang/Error"} : null);
        if (!desc.startsWith("()")) mv.visitParameterAnnotation(0, "Lorg/jetbrains/annotations/NotNull;", false);
        if (test) {
            AnnotationVisitor av = mv.visitAnnotation(testAnnotation, true);
            av.visit("timeout", 100L + r.nextInt(3));
            av.visit("name", "display \"name\" é");
            av.visitEnum("mode", "Lorg/junit/Mode;", "STRICT");
            AnnotationVisitor array = av.visitArray("tags"); // not part of the hash, and must stay so
            array.visit(null, "fast");
            array.visitEnd();
            av.visitEnd();
        }
        if (r.nextBoolean()) {
            AnnotationVisitor av = mv.visitAnnotation("Ljava/lang/Deprecated;", false);
            av.visit("forRemoval", Boolean.TRUE);
            av.visitEnd();
        }
        mv.visitCode();
        Label start = new Label();
        mv.visitLabel(start);
        mv.visitLineNumber(10 + r.nextInt(500), start);
        List<Label> labels = new ArrayList<>();
        for (int i = 0; i < 6; i++) labels.add(new Label());
        int placed = 0;
        Label tryStart = new Label(), tryEnd = new Label(), handler = new Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, handler, r.nextBoolean() ? "java/lang/Exception" : null);
        mv.visitLabel(tryStart);
        int steps = 8 + r.nextInt(30) + (changed ? 1 : 0);
        for (int s = 0; s < steps; s++) {
            switch (r.nextInt(16)) {
                case 0 -> mv.visitInsn(r.nextBoolean() ? Opcodes.NOP : Opcodes.ICONST_3);
                case 1 -> mv.visitIntInsn(r.nextBoolean() ? Opcodes.BIPUSH : Opcodes.SIPUSH, r.nextInt(200) - 100);
                case 2 -> mv.visitVarInsn(r.nextBoolean() ? Opcodes.ILOAD : Opcodes.ASTORE, r.nextInt(300));
                case 3 -> mv.visitTypeInsn(r.nextBoolean() ? Opcodes.NEW : Opcodes.CHECKCAST, "com/demo/Type" + r.nextInt(50));
                case 4 -> mv.visitFieldInsn(r.nextBoolean() ? Opcodes.GETFIELD : Opcodes.PUTSTATIC, owner, "field" + r.nextInt(9), "Ljava/lang/String;");
                case 5 -> mv.visitMethodInsn(r.nextBoolean() ? Opcodes.INVOKEVIRTUAL : Opcodes.INVOKESTATIC,
                        "com/demo/Callee" + r.nextInt(30), "call" + r.nextInt(9), "(ILjava/lang/Object;)V", false);
                case 6 -> mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "size", "()I", true);
                case 7 -> mv.visitInvokeDynamicInsn("makeConcatWithConstants", "(Ljava/lang/String;I)Ljava/lang/String;",
                        new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory", "makeConcatWithConstants",
                                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;", false),
                        "\u0001 and \u0001 #" + r.nextInt(100), r.nextInt(7), Type.getType("Ljava/lang/String;"), 2.5f,
                        new Handle(Opcodes.H_INVOKEVIRTUAL, "com/demo/Target", "apply", "()V", false));
                case 8 -> {
                    Label l = labels.get(r.nextInt(labels.size()));
                    mv.visitJumpInsn(r.nextBoolean() ? Opcodes.GOTO : Opcodes.IFNE, l);
                }
                case 9 -> {
                    if (placed < labels.size()) {
                        mv.visitLabel(labels.get(placed));
                        mv.visitLineNumber(600 + r.nextInt(100), labels.get(placed++));
                    }
                }
                case 10 -> {
                    switch (r.nextInt(9)) {
                        case 0 -> mv.visitLdcInsn(r.nextInt());
                        case 1 -> mv.visitLdcInsn(r.nextLong());
                        case 2 -> mv.visitLdcInsn(r.nextFloat());
                        case 3 -> mv.visitLdcInsn(r.nextDouble());
                        case 4 -> mv.visitLdcInsn("plain text " + r.nextInt(1000));
                        case 5 -> mv.visitLdcInsn("\u0000 nul, é two bytes, 中 three bytes, 😀 a pair " + r.nextInt(10));
                        case 6 -> mv.visitLdcInsn(Type.getType("Lcom/demo/Constant" + r.nextInt(9) + ";"));
                        case 7 -> mv.visitLdcInsn(Type.getMethodType("(I)Ljava/lang/String;"));
                        default -> mv.visitLdcInsn(new Handle(Opcodes.H_GETSTATIC, "com/demo/Holder", "INSTANCE", "Lcom/demo/Holder;", false));
                    }
                }
                case 11 -> mv.visitIincInsn(r.nextInt(5), r.nextInt(9) - 4);
                case 12 -> mv.visitTableSwitchInsn(3, 5, labels.get(0), labels.get(1), labels.get(2), labels.get(r.nextInt(labels.size())));
                case 13 -> mv.visitLookupSwitchInsn(labels.get(3), new int[] {-7, 40, 1000}, new Label[] {labels.get(4), labels.get(5), labels.get(0)});
                case 14 -> mv.visitMultiANewArrayInsn("[[Lcom/demo/Cell" + r.nextInt(4) + ";", 2);
                default -> {
                    // The v0.3.2 oracle drops oversized instructions. Stay within its limit here.
                    // AxiomCanonicalHasherTest checks the intentional divergence above that limit.
                    int[] lengths = {65_500, 65_512, 65_513, 65_514};
                    if (r.nextInt(40) == 0) mv.visitLdcInsn("x".repeat(lengths[r.nextInt(lengths.length)]));
                    else if (r.nextInt(40) == 0) mv.visitLdcInsn("中".repeat(r.nextBoolean() ? 21_838 : 21_837));
                    else mv.visitInsn(Opcodes.POP);
                }
            }
        }
        mv.visitLabel(tryEnd);
        mv.visitLabel(handler);
        while (placed < labels.size()) mv.visitLabel(labels.get(placed++));
        mv.visitInsn(desc.endsWith("I") ? Opcodes.IRETURN : Opcodes.RETURN);
        Label end = new Label();
        mv.visitLabel(end);
        mv.visitLocalVariable("this", "L" + owner + ";", null, start, end, 0);
        mv.visitMaxs(8, 400);
        mv.visitEnd();
    }

    public static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    public static void write(Path file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
