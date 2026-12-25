package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;

class WorkerFeaturesTest {
    @TempDir Path temp;

    private static final String TEST = "dev.axiom.runner.WorkerOutputFixture#";

    private List<Element> suites(Path dir) throws Exception {
        List<Element> out = new ArrayList<>();
        try (var files = Files.newDirectoryStream(dir, "TEST-axiom-*.xml")) {
            var parser = DocumentBuilderFactory.newInstance().newDocumentBuilder();
            for (Path file : files) out.add(parser.parse(file.toFile()).getDocumentElement());
        }
        return out;
    }

    @Test
    void finalResultsKeepTaskIdentityTimesAndOutput() throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        String row = Files.readString(manifest);
        Files.writeString(manifest, row + row.replace(":fixture", ":other"));
        Path reports = temp.resolve("reports");
        AxiomRunner.configureWorkerOptions(Map.of("junit-xml", reports.toString()), false);
        var result = AxiomRunner.run(manifest, List.of(TEST + "prints", TEST + "skips", TEST + "fails"), null, 1);
        assertEquals(2, result.passed());
        assertEquals(2, result.skipped());
        assertEquals(2, result.failed());
        var suites = suites(reports);
        assertEquals(List.of(":fixture:test", ":other:test"), suites.stream().map(e -> e.getAttribute("name")).sorted().toList());
        for (Element suite : suites) {
            assertEquals("3", suite.getAttribute("tests"));
            assertEquals("1", suite.getAttribute("failures"));
            assertEquals("1", suite.getAttribute("skipped"));
            assertEquals("0", suite.getAttribute("errors"));
            assertTrue(Double.parseDouble(suite.getAttribute("time")) > 0);
            assertEquals(1, suite.getElementsByTagName("failure").getLength());
            assertTrue(suite.getElementsByTagName("failure").item(0).getTextContent().contains("a < b & c"));
            assertTrue(suite.getElementsByTagName("system-out").item(0).getTextContent().contains("a & b < c\ufffd"));
            assertTrue(suite.getElementsByTagName("system-err").item(0).getTextContent().contains("stderr"));
            var cases = suite.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Element one = (Element) cases.item(i);
                if ("prints".equals(one.getAttribute("name"))) assertTrue(Double.parseDouble(one.getAttribute("time")) > 0);
            }
        }
    }

    @Test
    void daemonUsesEachProcessOnceAndReplacesStaleReports() throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        Path reports = temp.resolve("reports");
        AxiomRunner.configureWorkerOptions(Map.of("junit-xml", reports.toString(), "prewarm", "1"), true);
        try (var pool = AxiomRunner.createWarmPool(manifest, null, 1)) {
            for (String method : List.of("pollutes", "clean", "pollutes", "clean")) {
                var summary = pool.execute(List.of(TEST + method));
                assertEquals(1, summary.passed(), () -> summary.failures().toString());
                assertEquals("1", suites(reports).get(0).getAttribute("tests"));
            }
            pool.invalidateClassLoaders();
            var crash = pool.execute(List.of("dev.axiom.fixtures.V034ExitingFixture#exitsTheJvm"));
            assertEquals(1, crash.failed());
            assertEquals("1", suites(reports).get(0).getAttribute("errors"));
            assertThrows(AxiomRunner.NothingMatchedException.class, () -> pool.execute(List.of("Absent#method")));
            assertEquals("Axiom", suites(reports).get(0).getAttribute("name"));
            pool.execute(List.of());
            assertTrue(suites(reports).isEmpty());
        }
    }

    @Test
    void preflightRejectsBeforeLaunchingAnyWorker() throws Exception {
        Path home = Files.createDirectories(temp.resolve("jdk"));
        Path bin = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(bin, "");
        assertTrue(bin.toFile().setExecutable(true));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"1.8.0_432\"\n");
        var row = new AxiomRunner.ModuleClasspath(":prices", "test", temp, List.of(), List.of());
        IOException old = assertThrows(IOException.class, () -> WorkerPreflight.check(row, bin.toString(), List.of()));
        assertTrue(old.getMessage().contains("Java 8"));
        assertTrue(old.getMessage().contains("gradle :prices:test"));
        for (int version : List.of(17, 21)) {
            Files.writeString(home.resolve("release"), "JAVA_VERSION=\"" + version + ".0.1\"\n");
            WorkerPreflight.check(row, bin.toString(), List.of("-ea"));
        }
        assertThrows(IOException.class, () -> WorkerPreflight.check(row, bin.toString(), List.of("-jar")));
        assertThrows(IOException.class, () -> WorkerPreflight.check(row, bin.toString(), List.of("-agentlib:custom")));
        var bad = new AxiomRunner.ModuleClasspath(":other", "test", temp.resolve("absent"), List.of(), List.of());
        try (var launcher = new WorkerLauncher()) {
            assertThrows(IOException.class, () -> launcher.prepare(List.of(row, bad)));
            assertEquals(0, launcher.stats.snapshot().normal());
        }
    }

    @Test
    void rejectsUnsupportedFrameworkAndIncompleteLaunchBeforeDispatch() {
        String binary = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        for (String field : List.of("testFramework=org.gradle.TestNGTestFramework", "incomplete=environment",
                "javaRelease=obsolete")) {
            var launch = AxiomRunner.Launch.decode(AxiomWorkerMain.b64(field));
            var row = new AxiomRunner.ModuleClasspath(":prices", "test", temp, List.of(), List.of(), Map.of(),
                    "", launch, ":prices");
            IOException failure = assertThrows(IOException.class, () -> WorkerPreflight.check(row, binary, List.of()));
            assertTrue(failure.getMessage().contains("gradle :prices:test"));
        }
    }

    @Test
    void cacheKeyIncludesClasspathSdkAndJvmOptions() throws Exception {
        Path file = Files.writeString(temp.resolve("prices.jar"), "ab");
        var row = new AxiomRunner.ModuleClasspath(":prices", "test", temp, List.of(), List.of(file.toString()));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String original = WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34"), null);
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=35"), null));
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34", "-ea"), null));
        String persistent = WorkerKey.compute(row, java, List.of("-ea"), file);
        Files.writeString(file, "cd");
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34"), null));
        assertNotEquals(persistent, WorkerKey.compute(row, java, List.of("-ea"), file));
    }
}
