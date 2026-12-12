package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What {@code axiom snapshot} writes into a test's witness besides what the recorder saw: the
 * code that methods the test ran create without running (found by {@code axiom audit}: coroutine
 * bodies that ran after the test had ended, or not at all), and atoms that hold a comma.
 */
class GoldenStoreCreatedCodeTest {

    private static final String POLLER = "com/demo/created/Poller";
    private static final String TARGET_VALUE = "M:com/demo/created/Target#value(I)I";

    @TempDir
    Path temp;

    @Test
    void aTestThatRanAMethodDependsOnTheLambdasClassesAndReferencesItCreates() throws Exception {
        Path repo = repoWith("Poller", "Poller$1", "Poller$1$1Step", "Target");
        Path witness = witness(
                line("demo.T#later", "M:" + POLLER + "#later()Ljava/lang/Runnable;"),
                line("demo.T#reference", "M:" + POLLER + "#reference()Ljava/util/function/IntUnaryOperator;"),
                line("demo.T#anonymous", "M:" + POLLER + "#anonymous()Ljava/lang/Runnable;"),
                line("demo.T#plain", "M:" + POLLER + "#plain()I"));
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witness, golden, "android");
        var tests = AxiomMain.readGolden(golden).tests();

        Set<String> later = Set.copyOf(tests.get("demo.T#later").atoms());
        assertTrue(later.stream().anyMatch(a -> a.startsWith("M:" + POLLER + "#lambda$later$")), later.toString());
        assertFalse(later.contains(TARGET_VALUE), "what the lambda calls is not followed: " + later);

        assertTrue(tests.get("demo.T#reference").atoms().contains(TARGET_VALUE));

        Set<String> anonymous = Set.copyOf(tests.get("demo.T#anonymous").atoms());
        assertTrue(anonymous.contains("H:" + POLLER + "$1"), anonymous.toString());
        assertTrue(anonymous.contains("M:" + POLLER + "$1#run()V"), anonymous.toString());
        assertTrue(anonymous.contains("M:" + POLLER + "$1$1Step#go()I"), "transitively: " + anonymous);

        assertEquals(List.of("M:" + POLLER + "#plain()I"), tests.get("demo.T#plain").atoms());

        // A change to the lambda alone selects the test that created it
        Path classes = repo.resolve("app/build/classes/java/main/com/demo/created");
        Files.write(classes.resolve("Poller.class"), changedLambda(Files.readAllBytes(classes.resolve("Poller.class"))));
        assertEquals(Set.of("demo.T#later"), new TreeSet<>(AxiomMain.computeSelection(repo, golden, "android").toRun()));
    }

    @Test
    void atomsWithACommaSurviveTheGoldenStore() throws Exception {
        String atom = "M:demo/T#a name, with a comma and 100% sure()V";
        assertEquals(List.of(atom, "H:demo/T"), AxiomMain.splitAtoms(AxiomMain.joinAtoms(List.of(atom, "H:demo/T"))));
        assertEquals(List.of(), AxiomMain.splitAtoms(""));
        // A store written before atoms were encoded still reads
        assertEquals(List.of("M:a#b()V", "H:a"), AxiomMain.splitAtoms("M:a#b()V,H:a"));
    }

    // ---- Harness -------------------------------------------------------------------------------

    private Path repoWith(String... names) throws IOException {
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("app/build/classes/java/main/com/demo/created");
        Files.createDirectories(classes);
        for (String n : names) {
            Files.write(classes.resolve(n + ".class"), classBytes("com/demo/created/" + n));
        }
        return repo;
    }

    private Path witness(String... lines) throws IOException {
        Path f = temp.resolve("w/witness.jsonl");
        Files.createDirectories(f.getParent());
        Files.writeString(f, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        return f.getParent();
    }

    private static String line(String test, String atom) {
        return "{\"test\":\"" + test + "\",\"passed\":true,\"duration_us\":1,\"sealed\":true,\"taints\":[],"
                + "\"static_writes\":[],\"lookups\":[],\"atoms\":[\"" + atom + "\"]}";
    }

    private static byte[] classBytes(String internalName) throws IOException {
        try (InputStream in = GoldenStoreCreatedCodeTest.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            if (in == null) throw new IOException("no class file for " + internalName);
            return in.readAllBytes();
        }
    }

    /** {@code () -> Target.value(1)} becomes {@code () -> Target.value(5)}: only the lambda's body changes. */
    private static byte[] changedLambda(byte[] poller) {
        var reader = new org.objectweb.asm.ClassReader(poller);
        var writer = new org.objectweb.asm.ClassWriter(reader, 0);
        reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                var mv = super.visitMethod(access, name, desc, sig, ex);
                if (!name.startsWith("lambda$later$")) return mv;
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        super.visitInsn(opcode == org.objectweb.asm.Opcodes.ICONST_1 ? org.objectweb.asm.Opcodes.ICONST_5 : opcode);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
