package dev.axiom;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.AxiomCanonicalHasher;
import dev.axiom.hash.DynamicAtoms;
import dev.axiom.hash.TaskEnvironments;
import dev.axiom.runner.AxiomRunner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** What the core knows of Maven's directories and manifests. scripts/test-maven.sh runs the extension in Maven. */
class MavenBuildTest {

    @TempDir Path temp;
    private Path repo;

    @BeforeEach
    void module() throws Exception {
        repo = Files.createDirectories(temp.toRealPath().resolve("repo/rates")).getParent();
        Files.writeString(repo.resolve("rates/pom.xml"), "<project/>");
        writeClass("rates/target/classes", "demo/RateTable", 10);
    }

    private void writeClass(String dir, String name, int value) throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        var price = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "price", "()I", null, null);
        price.visitCode();
        price.visitIntInsn(Opcodes.BIPUSH, value);
        price.visitInsn(Opcodes.IRETURN);
        price.visitMaxs(0, 0);
        price.visitEnd();
        cw.visitEnd();
        Path file = repo.resolve(dir).resolve(name + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, cw.toByteArray());
    }

    private String price(Set<String> covered) throws Exception {
        return AxiomCanonicalHasher.hashRepositoryWithStats(repo, null, covered).atoms().get("M:demo/RateTable#price()I");
    }

    private String row(String task, String framework, String... launch) {
        String classes = repo.resolve("rates/target/classes").toString();
        String all = "testClassesDir=" + classes + "\ntestFramework=" + framework + (launch.length == 0 ? "" : "\n" + String.join("\n", launch));
        return String.join("\t", "demo:rates", task, repo.resolve("rates").toString(), classes, "", "",
                Base64.getEncoder().encodeToString(all.getBytes(StandardCharsets.UTF_8)));
    }

    private Path manifest(String... rows) throws Exception {
        return Files.writeString(temp.resolve("manifest.tsv"), String.join("\n", rows) + "\n");
    }

    @Test
    void theClassesOfAMavenModuleAreHashed() throws Exception {
        String before = price(null);
        assertNotNull(before);
        writeClass("rates/target/classes", "demo/RateTable", 11);
        assertNotEquals(before, price(null), "a changed method must change its atom");

        Path manifest = manifest(row("test@default-test", "maven-surefire-plugin 3.5.4"));
        assertEquals(Set.of("rates/target/classes"),
                TaskEnvironments.manifestCoveredClassDirs(repo, AxiomRunner.readManifest(manifest)));
        assertNotNull(price(Set.of("rates/target/classes")));
        // The manifest is that of a Gradle build: its tests do not run what Maven left behind
        assertNull(price(Set.of("rates/build/classes/java/main")));

        // Without a pom.xml beside it, target is a directory like any other
        Files.delete(repo.resolve("rates/pom.xml"));
        assertNull(price(null));
    }

    @Test
    void aFileThatMavenBuiltIsNoSourceFile() throws Exception {
        Files.writeString(repo.resolve("rates/target/generated.txt"), "1");
        Files.writeString(repo.resolve("rates/table.txt"), "1");
        assertFalse(sealed("rates/target/generated.txt"), "it is not there yet when Axiomatic selects");
        assertTrue(sealed("rates/table.txt"));
        Files.delete(repo.resolve("rates/pom.xml"));
        assertTrue(sealed("rates/target/generated.txt"), "a source directory that is named target");
    }

    /** Gradle builds have these too: such a file or directory was tracked before there was support for Maven. */
    @Test
    void theMavenProjectThatIsTestDataHasNoBuildOutput() throws Exception {
        for (String sample : List.of("rates/src/test/resources/sample", "rates/src/integrationTest/resources/sample")) {
            Path target = Files.createDirectories(repo.resolve(sample).resolve("target"));
            Files.writeString(target.resolveSibling("pom.xml"), "<project/>");
            Files.writeString(target.resolve("table.txt"), "1");
            assertTrue(sealed(sample + "/target/table.txt"));

            String tree = "TREE:" + AxiomProbes.encodeField(sample);
            var stats = AxiomCanonicalHasher.hashRepositoryWithStats(repo, null);
            var before = DynamicAtoms.compute(repo, List.of(tree), stats);
            Files.writeString(target.resolve("added.txt"), "1");
            assertNotEquals(before, DynamicAtoms.compute(repo, List.of(tree), stats), "a test that lists the sample sees the new file");
        }
    }

    /** The path of the checkout says nothing about the project: only the path inside the repository does. */
    @Test
    void aCheckoutBelowADirectoryNamedLikeTestDataIsHashedLikeAnyOther() throws Exception {
        for (String parent : List.of("src/test/shop", "src/main/resources/shop")) {
            repo = Files.createDirectories(temp.toRealPath().resolve(parent));
            Files.createDirectories(repo.resolve("rates"));
            Files.writeString(repo.resolve("rates/pom.xml"), "<project/>");
            writeClass("rates/target/classes", "demo/RateTable", 10);
            assertNotNull(price(null), parent);
            Path manifest = manifest(row("test@default-test", "maven-surefire-plugin 3.5.4"));
            assertEquals(Set.of("rates/target/classes"),
                    TaskEnvironments.manifestCoveredClassDirs(repo, AxiomRunner.readManifest(manifest)), parent);
            assertNull(price(Set.of("rates/build/classes/java/main")), parent);
            Files.writeString(repo.resolve("rates/target/generated.txt"), "1");
            assertFalse(sealed("rates/target/generated.txt"), parent);
            theMavenProjectThatIsTestDataHasNoBuildOutput();
        }
    }

    private boolean sealed(String file) throws Exception {
        Path witnesses = Files.createDirectories(temp.resolve("witnesses"));
        Files.writeString(witnesses.resolve("w.jsonl"), "{\"test\":\"demo.RateTableTest#reads\",\"passed\":true,\"duration_us\":1,"
                + "\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[\"FILE|" + AxiomProbes.encodeField(repo.resolve(file).toString())
                + "||demo/RateTableTest#reads\"],\"atoms\":[\"M:demo/RateTable#price()I\"]}\n");
        return AxiomMain.readWitnesses(witnesses, repo).records().get("demo.RateTableTest#reads").sealed();
    }

    @Test
    void onlyTheIncludePatternsTellUnitTestsFromIntegrationTests() throws Exception {
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest(
                row("test@default-test", "maven-surefire-plugin 3.5.4", "include=**/*Test.class", "exclude=**/*$*.class"),
                row("integration-test@default", "maven-failsafe-plugin 3.5.4", "include=**/*IT.class")));
        AxiomRunner.Launch unit = rows.get("demo:rates:test@default-test").launch();
        AxiomRunner.Launch integration = rows.get("demo:rates:integration-test@default").launch();
        assertTrue(unit.patternsAllow("demo/RateTableTest.class"));
        assertFalse(unit.patternsAllow("demo/RateTableIT.class"));
        assertTrue(integration.patternsAllow("demo/RateTableIT.class"));
        assertFalse(integration.patternsAllow("demo/RateTableTest.class"));
    }

    @Test
    void axiomRunLeavesTheTestsOfAMavenBuildToMaven() throws Exception {
        Path manifest = manifest(row("test@default-test", "maven-surefire-plugin 3.5.4"));
        var refused = assertThrows(IllegalArgumentException.class,
                () -> AxiomMain.runCli("run", "--manifest", manifest.toString(), "--tests", "ALL"));
        assertTrue(refused.getMessage().contains("Run them in Maven with -Daxiom.selected.file"), refused.getMessage());
    }
}
