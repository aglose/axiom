package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.merge.MergeQueueVerifier;
import dev.axiom.store.AxiomBinaryStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

class DeltaAndAttestCliTest {

    @Test
    void deltaApplyDeltaAndAttestRoundTripIntoMergeQueueCheck(@TempDir Path temp) throws Exception {
        // 1. Create M0 and M1 stores, compute .axd delta, apply back onto M0 -> equals M1
        AxiomMain.GoldenStore m0 = new AxiomMain.GoldenStore(
                Map.of("M:com/demo/A#f()I", "h1", "M:com/demo/B#g()I", "h2"),
                Map.of(
                        "com.demo.ATest#t1", new AxiomMain.WitnessRecord("com.demo.ATest#t1", true, true, 100L, List.of("M:com/demo/A#f()I")),
                        "com.demo.BTest#t2", new AxiomMain.WitnessRecord("com.demo.BTest#t2", true, true, 100L, List.of("M:com/demo/B#g()I"))));
        AxiomMain.GoldenStore m1 = new AxiomMain.GoldenStore(
                Map.of("M:com/demo/A#f()I", "h1_v2", "M:com/demo/B#g()I", "h2"),
                Map.of(
                        "com.demo.ATest#t1", new AxiomMain.WitnessRecord("com.demo.ATest#t1", true, true, 120L, List.of("M:com/demo/A#f()I", "M:com/demo/B#g()I")),
                        "com.demo.BTest#t2", new AxiomMain.WitnessRecord("com.demo.BTest#t2", true, true, 100L, List.of("M:com/demo/B#g()I"))));

        Path m0Axb = temp.resolve("m0.axb");
        Path m1Axb = temp.resolve("m1.axb");
        Path deltaAxd = temp.resolve("m0_m1.axd");
        Path appliedAxb = temp.resolve("applied.axb");
        AxiomBinaryStore.writeBinary(m0Axb, m0);
        AxiomBinaryStore.writeBinary(m1Axb, m1);

        AxiomMain.runDelta(m0Axb, m1Axb, "sha0", "sha1", deltaAxd);
        AxiomMain.runApplyDelta(m0Axb, deltaAxd.toString(), appliedAxb);
        assertEquals(m1, AxiomMain.readGolden(appliedAxb));

        // 2. End-to-end PR attestation generation (`axiom attest`) -> `MergeQueueVerifier`
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("shared/build/classes/kotlin/android/main/com/demo");
        Files.createDirectories(classes);
        Files.write(classes.resolve("Alpha.class"), makeSimpleClass("com/demo/Alpha", 1));
        Files.write(classes.resolve("Beta.class"), makeSimpleClass("com/demo/Beta", 1));

        Path baseWitness = temp.resolve("base-witness");
        Files.createDirectories(baseWitness);
        Files.writeString(
                baseWitness.resolve("w.jsonl"),
                "{\"test\":\"com.demo.AlphaTest#t1\",\"passed\":true,\"duration_us\":50,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/Alpha#val()I\"]}\n"
                        + "{\"test\":\"com.demo.BetaTest#t2\",\"passed\":true,\"duration_us\":50,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/Beta#val()I\"]}\n");

        Path baseAxg = temp.resolve("base.axg");
        AxiomMain.runSnapshot(repo, baseWitness, baseAxg, "android");

        // PR1 mutates Alpha only and passes AlphaTest#t1
        Files.write(classes.resolve("Alpha.class"), makeSimpleClass("com/demo/Alpha", 2));
        Path pr1Witness = temp.resolve("pr1-witness");
        Files.createDirectories(pr1Witness);
        Files.writeString(
                pr1Witness.resolve("w.jsonl"),
                "{\"test\":\"com.demo.AlphaTest#t1\",\"passed\":true,\"duration_us\":50,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"atoms\":[\"M:com/demo/Alpha#val()I\"]}\n");
        Path pr1Axp = temp.resolve("pr1.axp");
        MergeQueueVerifier.PrAttestation att1 = AxiomMain.runAttest(repo, baseAxg, pr1Witness, "PR-1", "main0", "android", pr1Axp);

        assertTrue(att1.passedTests().contains("com.demo.AlphaTest#t1"));
        assertTrue(att1.deltaAtoms().contains("M:com/demo/Alpha#val()I"));

        MergeQueueVerifier.MergeCheckResult check = MergeQueueVerifier.verifyBatch(
                AxiomMain.readGolden(baseAxg),
                Map.of("main0", Set.of()),
                List.of(MergeQueueVerifier.readAttestation(pr1Axp)));
        assertTrue(check.disjoint());
        assertEquals(Set.of("com.demo.AlphaTest#t1"), check.testsReusedFromPrProofs());
        assertTrue(check.testsToRunInMergeGroup().isEmpty());
    }

    private static byte[] makeSimpleClass(String name, int val) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "val", "()I", null, null);
        mv.visitCode();
        mv.visitLdcInsn(val);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
