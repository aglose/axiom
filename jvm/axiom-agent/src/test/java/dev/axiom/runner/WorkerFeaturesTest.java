package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
    void everyJupiterTestReportsItsOwnFailure() throws Exception {
        String cls = "dev.axiom.fixtures.reconcile.OwnMessagesFixture";
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        Path reports = temp.resolve("reports");
        AxiomRunner.configureWorkerOptions(Map.of("junit-xml", reports.toString()), false);
        String nested = "[engine:junit-jupiter]/[class:" + cls + "]/[nested-class:Closed]/[method:sells()]";
        var result = AxiomRunner.run(manifest, List.of(cls + "#wrongRate", cls + "#wrongPrice", cls + "#season",
                cls + "#passes", nested), null, 1);
        assertEquals(1, result.passed(), () -> result.failures().toString());
        assertEquals(4, result.failed());
        Map<String, String> messages = new HashMap<>();
        for (Element suite : suites(reports)) {
            assertEquals("5", suite.getAttribute("tests"));
            var cases = suite.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Element one = (Element) cases.item(i);
                var failure = one.getElementsByTagName("failure");
                messages.put(one.getAttribute("name"), failure.getLength() == 0 ? "" : failure.item(0).getTextContent());
            }
        }
        assertEquals("", messages.get("passes"));
        assertTrue(messages.get("wrongRate").contains("rate 7"), messages.toString());
        assertFalse(messages.get("wrongRate").contains("\n"), messages.toString());
        assertTrue(messages.get("wrongPrice").contains("price 12"), messages.toString());
        assertFalse(messages.get("wrongPrice").contains("rate"), messages.toString());
        // One line per failing invocation
        assertEquals(2, messages.get("season").lines().count(), messages.toString());
        assertTrue(messages.get("season").contains("winter") && messages.get("season").contains("spring"), messages.toString());
        assertTrue(messages.get(nested).contains("shop closed") && !messages.get(nested).contains("rate"), messages.toString());
    }

    /** One run with a task per launch problem: what the JVM can run, runs, and only a hopeless task fails. */
    @Test
    void aTaskThatCannotRunFailsAloneAndTheOthersRun() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String oldJava = fakeJdk("jdk8", "JAVA_VERSION=\"1.8.0_432\"\n", "exit 1");
        String unknownJava = fakeJdk("shims", null, "exec '" + java + "' \"$@\"");
        Files.writeString(temp.resolve("debug.args"),
                "-Xrunjdwp:transport=dt_socket,server=y,suspend=n,address=0 -agentlib:missing");
        String quoted = "-Dprice.note=\"winter -version sale\"";
        String hash = AxiomRunner.computeEnvOverridesDigest(Map.of("JAVA_TOOL_OPTIONS", quoted), Set.of());

        Map<String, String> launches = new TreeMap<>();
        launches.put(":healthy", "");
        launches.put(":old-jdk", "javaExecutable=" + oldJava);
        launches.put(":moved-jdk", "javaExecutable=" + temp.resolve("gone/bin/java"));
        launches.put(":patched-jdk", "javaExecutable=" + java + "\njavaRelease=of-the-export");
        launches.put(":unknown-jdk", "javaExecutable=" + unknownJava);
        launches.put(":debug", "jvmArg=@debug.args");
        launches.put(":quoted", "envOverridesHash=" + hash);
        launches.put(":z-testng", "testFramework=org.gradle.api.internal.tasks.testing.testng.TestNGTestFramework");
        launches.put(":z-noenv", "envOverridesHash=0000");
        launches.put(":z-file", "jvmArg=@missing.args");

        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        String[] columns = Files.readString(manifest).strip().split("\t", -1);
        StringBuilder rows = new StringBuilder();
        for (var launch : launches.entrySet()) {
            rows.append(launch.getKey()).append("\ttest\t").append(temp).append('\t').append(columns[3]).append("\t\t\t")
                    .append(AxiomWorkerMain.b64("workingDir=" + temp + "\n" + launch.getValue())).append('\n');
        }
        Files.writeString(manifest, rows);
        Files.writeString(Path.of(manifest + ".env"), ":quoted\ttest\t" + temp + "\t" + hash + "\t"
                + AxiomWorkerMain.b64("SET\t" + AxiomWorkerMain.b64("JAVA_TOOL_OPTIONS") + "\t" + AxiomWorkerMain.b64(quoted)) + "\n");

        Path reports = temp.resolve("reports");
        // A native agent of the user's own, and a flag this JDK does not have
        var run = V034RunnerRegressionTest.withProperty("axiom.worker.jvmargs",
                "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=0 -XX:+PriceListCompaction",
                () -> {
                    AxiomRunner.configureWorkerOptions(Map.of("junit-xml", reports.toString()), false);
                    return AxiomRunner.run(manifest, List.of(TEST + "prints"), null, 2);
                });
        var summary = run.summary();
        assertEquals(3, summary.failed(), () -> summary.failures().toString());
        assertEquals(7, summary.passed(), () -> summary.failures().toString());
        String failures = String.join("\n", summary.failures());
        assertTrue(failures.contains(":z-testng -> [did not run: axiom run does not support its test task] "), failures);
        assertTrue(failures.contains("Run the task with Gradle: gradle :z-testng:test"), failures);
        assertTrue(failures.contains(":z-noenv -> [did not run: worker JVM could not start] "), failures);
        assertTrue(failures.contains("could not open `missing.args'"), failures);
        assertTrue(run.err().contains(oldJava + " is Java 8, older than the 17 the worker needs"), run.err());
        assertTrue(run.err().contains("gone/bin/java cannot be run on this machine"), run.err());
        for (Element suite : suites(reports)) {
            assertEquals(suite.getAttribute("name").startsWith(":z-") ? "1" : "0", suite.getAttribute("errors"),
                    suite.getAttribute("name"));
        }
    }

    private String fakeJdk(String name, String release, String script) throws Exception {
        Path home = temp.resolve(name);
        Path bin = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(bin, "#!/bin/sh\n" + script + "\n");
        assertTrue(bin.toFile().setExecutable(true));
        if (release != null) Files.writeString(home.resolve("release"), release);
        return bin.toString();
    }

    @Test
    void cacheKeyIncludesClasspathSdkAndJvmOptions() throws Exception {
        Path file = Files.writeString(temp.resolve("prices.jar"), "ab");
        var row = new AxiomRunner.ModuleClasspath(":prices", "test", temp, List.of(), List.of(file.toString()));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String original = WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34"));
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=35")));
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34", "-ea")));
        Files.writeString(file, "cd");
        assertNotEquals(original, WorkerKey.compute(row, java, List.of("-Drobolectric.enabledSdks=34")));
    }
}
