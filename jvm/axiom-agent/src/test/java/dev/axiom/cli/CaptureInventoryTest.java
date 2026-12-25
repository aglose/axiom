package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CaptureInventoryTest {
    @TempDir Path root;

    private static String jar(String cls) throws Exception {
        return Path.of(Class.forName(cls).getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private GradleRunner gradle(String... args) {
        List<String> command = new ArrayList<>(List.of("--configuration-cache", "--offline", "--max-workers=2"));
        command.addAll(List.of(args));
        return GradleRunner.create().withProjectDir(root.toFile()).withArguments(command);
    }

    private String script(String name) {
        return Path.of(System.getProperty("axiom.test.initScripts"), "axiom-" + name + ".init.gradle.kts").toString();
    }

    private void fixture() throws Exception {
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'reference'\n");
        List<String> jars = new ArrayList<>();
        for (String cls : List.of("org.junit.jupiter.api.Test", "org.junit.jupiter.params.ParameterizedTest",
                "org.junit.jupiter.engine.JupiterTestEngine", "org.junit.platform.engine.TestEngine",
                "org.junit.platform.commons.JUnitException", "org.junit.platform.launcher.Launcher",
                "org.opentest4j.AssertionFailedError")) {
            jars.add("'" + jar(cls) + "'");
        }
        Files.writeString(root.resolve("build.gradle"), """
                plugins { id 'java' }
                dependencies { testImplementation files(%s) }
                tasks.withType(Test).configureEach { useJUnitPlatform() }
                ['integrationTest', 'testReleaseUnitTest', 'desktopTest'].each { n ->
                    tasks.register(n, Test) {
                        testClassesDirs = sourceSets.test.output.classesDirs
                        classpath = sourceSets.test.runtimeClasspath
                    }
                }
                """.formatted(String.join(", ", jars)));
        Path tests = Files.createDirectories(root.resolve("src/test/java/example"));
        Files.writeString(tests.resolve("RateTest.java"), """
                package example;
                import org.junit.jupiter.api.*;
                import org.junit.jupiter.params.ParameterizedTest;
                import org.junit.jupiter.params.provider.ValueSource;
                class RateTest {
                    @ParameterizedTest @ValueSource(ints = {1, 2}) void price(int n) {}
                    @Nested class Detail { @Test void nested() {} }
                    @TestFactory java.util.List<DynamicTest> dynamic() {
                        return java.util.List.of(DynamicTest.dynamicTest("custom", () -> {}));
                    }
                    @Test @Disabled void disabled() {}
                    @Test void tax() {}
                }
                """);
    }

    @Test void independentResultsCatchMissingInvocationsAndTasksBeforeMerging() throws Exception {
        fixture();
        Path dir = Files.createDirectories(root.resolve("home/libexec"));
        Files.copy(Path.of(System.getProperty("axiom.test.agentJar")), dir.resolve("axiom-agent-all.jar"));
        Files.copy(Path.of(System.getProperty("axiom.test.bootJar")), dir.resolve("axiom-boot.jar"));
        Path w = root.resolve("w");
        Path manifest = root.resolve("manifest");
        gradle("-I", script("shadow"), "-I", script("export"), "-Daxiom.home=" + dir.getParent(),
                "-Daxiom.out=" + w, "-Daxiom.manifest=" + manifest, "-Daxiom.export.tasks=:integrationTest :test",
                "integrationTest", "test", "axiomExportClasspath").build();
        var rows = dev.axiom.runner.AxiomRunner.readManifest(manifest);
        assertEquals(2, rows.size());
        CaptureInventory.checkTasks(w, rows);
        var records = AxiomMain.readWitnesses(w, null).records();
        assertEquals(4, records.size(), records.keySet().toString());
        assertTrue(records.containsKey("example.RateTest$Detail#nested"));
        assertTrue(records.containsKey("example.RateTest#dynamic"));
        // Exercise live TDECL discovery against a baseline that predates a rename and new methods.
        Path golden = root.resolve("baseline.axg");
        AxiomMain.runSnapshot(root, w, golden, null, null, true, manifest);
        Path source = root.resolve("src/test/java/example/RateTest.java");
        Files.writeString(source, Files.readString(source).replace("void tax()", "void renamed()")
                .replace("void nested()", "void newlyNested()")
                .replace("void price(", "void newPrice(")
                .replace("dynamic()", "newDynamic()"));
        gradle("testClasses").build();
        var selected = AxiomMain.computeSelection(root, golden, null, rows).toRun();
        assertTrue(selected.containsAll(List.of("example.RateTest#renamed", "example.RateTest$Detail#newlyNested",
                "example.RateTest#newPrice", "example.RateTest#newDynamic")), selected.toString());
        Path file;
        try (var files = Files.list(w)) {
            file = files.filter(f -> f.toString().endsWith("_test.jsonl")).findFirst().orElseThrow();
        }
        List<String> raw = Files.readAllLines(file);
        raw.remove(raw.stream().filter(row -> row.contains("#price")).findFirst().orElseThrow());
        Files.write(file, raw);
        assertThrows(IOException.class, () -> AxiomMain.readWitnesses(w, null));
        Files.delete(file);
        assertThrows(IOException.class, () -> CaptureInventory.checkDirectory(w));
        Files.delete(Path.of(file + ".gradle"));
        assertThrows(IOException.class, () -> CaptureInventory.checkDirectory(w));
        Files.delete(Path.of(file + ".expected"));
        assertThrows(IOException.class, () -> CaptureInventory.checkTasks(w, rows));
        assertThrows(IOException.class, () -> CaptureInventory.open(file).record(
                Map.of("capture_v", 3, "task_dir", root.toString(), "task_name", "test"), true));
    }

    @Test void filteredRunKeepsGradleReportsListenersAndCoverageAndRejectsPartialMatches() throws Exception {
        fixture();
        Files.writeString(root.resolve("build.gradle"), """
                test {
                    jvmArgs '-javaagent:%s=destfile=%s'
                    afterTest { desc, result -> println "observed " + desc.name }
                }
                """.formatted(jar("org.jacoco.agent.rt.RT"), root.resolve("partial.exec")), java.nio.file.StandardOpenOption.APPEND);
        Path ids = root.resolve("ids");
        Files.writeString(ids, ":test\texample.RateTest#price\n");
        String[] args = {"-I", script("filter"), "-Daxiom.selected.file=" + ids, "test",
                "-Daxiom.filter.strict=true", "-Daxiom.filter.requireAll=true"};
        String output = gradle(args).build().getOutput();
        assertTrue(output.contains("partial run"), output);
        assertTrue(output.contains("observed price"), output);
        assertTrue(Files.size(root.resolve("partial.exec")) > 0);
        assertTrue(Files.exists(root.resolve("build/reports/tests/test/index.html")));
        String xml = Files.readString(root.resolve("build/test-results/test/TEST-example.RateTest.xml"));
        assertTrue(xml.contains("tests=\"2\""), xml);
        assertFalse(xml.contains("tax"), xml);
        Files.writeString(ids, ":test\texample.RateTest#price\n:test\texample.RateTest#missing\n");
        assertTrue(gradle(args).buildAndFail().getOutput().contains("Gradle did not report 1 selected test(s)"));
        Files.writeString(ids, ":test\texample.RateTest#missing\n");
        assertTrue(gradle(args).buildAndFail().getOutput().contains("missing"));
        Files.writeString(ids, ":absentTask\texample.RateTest#price\n");
        assertTrue(gradle(args).buildAndFail().getOutput().contains("absentTask"));
    }

    @Test void exporterScopesVariantsBeforeResolvingAndRejectsUnknownRequests() throws Exception {
        fixture();
        Files.writeString(root.resolve("build.gradle"), """
                tasks.register('unrelatedTest', Test) {
                    classpath = files(providers.provider { throw new GradleException("must not resolve") })
                }
                """, java.nio.file.StandardOpenOption.APPEND);
        Path manifest = root.resolve("manifest");
        gradle("-I", script("export"), "-Daxiom.manifest=" + manifest,
                "-Daxiom.export.tasks=desktopTest,:testReleaseUnitTest", "axiomExportClasspath").build();
        assertEquals(2, Files.readAllLines(manifest).size());
        assertTrue(gradle("-I", script("export"), "-Daxiom.manifest=" + manifest,
                "-Daxiom.export.tasks=typo", "axiomExportClasspath").buildAndFail().getOutput().contains("typo"));
    }

    @Test void compositeUsesBuildTreePathsForIdenticallyNamedTasks() throws Exception {
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name='outer'; includeBuild 'engine'\n");
        Path included = Files.createDirectory(root.resolve("engine"));
        Files.writeString(included.resolve("settings.gradle"), "rootProject.name='engine'\n");
        for (Path project : List.of(root, included)) {
            Files.writeString(project.resolve("build.gradle"), "plugins { id 'java' }\n");
            Files.writeString(Files.createDirectories(project.resolve("src/test/java")).resolve("PriceTest.java"),
                    "class PriceTest {}");
        }
        Path manifest = root.resolve("manifest");
        gradle("-I", script("export"), "-Daxiom.manifest=" + manifest, "-Daxiom.export.tasks=:engine:test,:test",
                ":axiomExportClasspath", ":engine:axiomExportClasspath").build();
        assertEquals(java.util.Set.of(":", ":engine"), dev.axiom.runner.AxiomRunner.readManifest(manifest).keySet());
    }

    @Test void noEngineCanBeSilentlySkippedEvenWhenNoTestsSelected() throws Exception {
        fixture();
        Path ids = Files.writeString(root.resolve("ids"), "");
        Files.writeString(root.resolve("build.gradle"), """
                test { useTestNG() }
                """, java.nio.file.StandardOpenOption.APPEND);
        String[] args = {"-I", script("filter"), "-Daxiom.selected.file=" + ids, "test"};
        assertTrue(gradle(args).build().getOutput().contains("test framework TestNG, which Axiom does not support. Running all"));
        Files.writeString(root.resolve("build.gradle"), "test { useJUnitPlatform() }\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path services = Files.createDirectories(root.resolve("src/test/resources/META-INF/services"));
        for (String engine : List.of("org.spockframework.runtime.SpockEngine", "io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine")) {
            Files.writeString(services.resolve("org.junit.platform.engine.TestEngine"), engine);
            assertTrue(gradle(args).buildAndFail().getOutput().contains(engine));
        }
    }
}
