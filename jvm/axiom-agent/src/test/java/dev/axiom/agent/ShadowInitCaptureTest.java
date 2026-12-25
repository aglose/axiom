package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How the capture init script runs a build's test JVMs, and that none of it reaches the exported manifest. */
class ShadowInitCaptureTest {

    private static final int CLASSES = 5;

    @TempDir
    Path tmp;

    @Test
    void aFewClassesShareATunedJvmAndTheManifestKeepsTheBuildsOwnSettings() throws Exception {
        Path project = project("");
        Path manifest = tmp.resolve("classpaths.tsv");
        List<String> witnesses = capture(project, "-I", initScript("axiom-export.init.gradle.kts").toString(),
                "-Daxiom.manifest=" + manifest, "axiomExportClasspath");

        assertEquals(CLASSES, witnesses.size());
        for (String line : witnesses) {
            assertTrue(line.contains("\"ext\":true"), line);
            assertTrue(line.contains("\"sealed\":true"), line);
        }
        assertEquals(2, jvms(project).size(), "4 classes in the first JVM, 1 in the second");
        for (String args : jvmArgs(project)) {
            assertTrue(args.contains("-XX:TieredStopAtLevel=1"), args);
            assertTrue(args.contains("-XX:ReservedCodeCacheSize=240m"), args);
            assertTrue(args.contains("-XX:+UseSerialGC"), args);
        }
        String[] row = Files.readAllLines(manifest).stream()
                .filter(l -> l.startsWith(":\ttest\t")).findFirst().orElseThrow().split("\t", -1);
        String launch = new String(Base64.getDecoder().decode(row[6]), StandardCharsets.UTF_8);
        assertTrue(launch.contains("forkEvery=0"), launch);
        assertFalse(launch.contains("TieredStopAtLevel"), launch);
        assertFalse(launch.contains("CodeCacheSize"), launch);
        assertFalse(launch.contains("UseSerialGC"), launch);
    }

    @Test
    void captureHistorySeparatesClassesWhoseWitnessesInheritedEarlierClasses() throws Exception {
        Path project = project("");
        Path history = Files.createDirectory(tmp.resolve("history"));
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(project.toRealPath().toString().getBytes(StandardCharsets.UTF_8)), 0, 4);
        Files.writeString(history.resolve("root_" + hash + "_test.jsonl"), """
                {"test":"app.C0Test#runs","atoms":["H:app/C0Test"]}
                {"test":"app.C1Test#runs","atoms":["H:app/C0Test","H:app/C1Test"]}
                """);
        assertEquals(CLASSES, capture(project, "-Daxiom.capture.history=" + history).size());
        assertEquals(CLASSES, jvms(project).size());
        assertEquals(CLASSES, dev.axiom.cli.AxiomMain.readWitnesses(tmp.resolve("witness"), null).records().size());
    }

    @Test
    void parallelClassesGetAJvmEachAndOptionsFromTheEnvironmentAreKept() throws Exception {
        Path project = project("""
                systemProperty 'junit.jupiter.execution.parallel.enabled', 'true'
                environment 'JAVA_TOOL_OPTIONS', '-XX:+UseParallelGC "-XX:ReservedCodeCacheSize=128m"'
                """);
        List<String> witnesses = capture(project);

        assertEquals(CLASSES, witnesses.size());
        // Without an exported manifest nothing else would track the library jars: their code is probed
        for (String line : witnesses) assertFalse(line.contains("\"ext\":true"), line);
        assertEquals(CLASSES, jvms(project).size());
        for (String args : jvmArgs(project)) {
            assertFalse(args.contains("UseSerialGC"), args);
            assertTrue(args.contains("-XX:TieredStopAtLevel=1"), args);
            assertFalse(args.contains("-XX:ReservedCodeCacheSize=240m"), args);
        }
    }

    @Test
    void aBuildThatKeepsItsJvmOptionsInAFileGetsTheJvmsDefaults() throws Exception {
        // A second collector, or a code cache smaller than its initial size, stops the JVM from starting
        Path options = Files.writeString(tmp.resolve("jvm.options"),
                "-XX:+UseParallelGC -XX:ReservedCodeCacheSize=512m -XX:InitialCodeCacheSize=256m");
        Path project = project("jvmArgs '-XX:VMOptionsFile=" + options + "'");

        assertEquals(CLASSES, capture(project).size());
        for (String args : jvmArgs(project)) {
            assertFalse(args.contains("UseSerialGC"), args);
            assertFalse(args.contains("TieredStopAtLevel"), args);
            assertFalse(args.contains("-XX:ReservedCodeCacheSize=240m"), args);
        }
    }

    private List<String> capture(Path project, String... more) throws Exception {
        String agent = System.getProperty("axiom.test.agentJar");
        String boot = System.getProperty("axiom.test.bootJar");
        assumeTrue(agent != null && Files.isRegularFile(Path.of(agent)) && boot != null && Files.isRegularFile(Path.of(boot)),
                "needs the built agent and boot jars (the Gradle test task passes them)");
        Path libexec = Files.createDirectories(tmp.resolve("home/libexec"));
        Files.copy(Path.of(agent), libexec.resolve("axiom-agent-all.jar"));
        Files.copy(Path.of(boot), libexec.resolve("axiom-boot.jar"));
        Path out = tmp.resolve("witness");
        List<String> args = new ArrayList<>(List.of("-I", initScript("axiom-shadow.init.gradle.kts").toString(),
                "-Daxiom.home=" + tmp.resolve("home"), "-Daxiom.out=" + out, "test", "--stacktrace"));
        args.addAll(List.of(more));
        GradleRunner.create().withProjectDir(project.toFile()).withArguments(args).forwardOutput().build();
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.list(out)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".jsonl")).toList()) lines.addAll(Files.readAllLines(f));
        }
        return lines;
    }

    private Path project(String testConfig) throws Exception {
        Path project = tmp.resolve("project");
        Path tests = Files.createDirectories(project.resolve("src/test/java/app"));
        Files.writeString(project.resolve("settings.gradle"), "rootProject.name = 'capture'\n");
        Files.writeString(project.resolve("build.gradle"), """
                plugins { id 'java' }
                dependencies { testImplementation files('%s', '%s') }
                tasks.named('test', Test) {
                %s
                }
                """.formatted(jar(org.junit.Test.class), jar(org.hamcrest.Matcher.class), testConfig));
        for (int i = 0; i < CLASSES; i++) {
            Files.writeString(tests.resolve("C" + i + "Test.java"), """
                    package app;
                    import java.nio.file.*;
                    public class C%1$dTest {
                        @org.junit.Test public void runs() throws Exception {
                            Path dir = Files.createDirectories(Paths.get("build/jvms"));
                            Files.write(dir.resolve(ProcessHandle.current().pid() + ".C%1$d"),
                                    java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().toString().getBytes());
                        }
                    }
                    """.formatted(i));
        }
        return project;
    }

    private static Set<String> jvms(Path project) throws Exception {
        Set<String> pids = new HashSet<>();
        try (Stream<Path> files = Files.list(project.resolve("build/jvms"))) {
            files.forEach(f -> pids.add(f.getFileName().toString().replaceAll("\\..*", "")));
        }
        return pids;
    }

    private static List<String> jvmArgs(Path project) throws Exception {
        List<String> all = new ArrayList<>();
        try (Stream<Path> files = Files.list(project.resolve("build/jvms"))) {
            for (Path f : files.toList()) all.add(Files.readString(f));
        }
        return all;
    }

    private static String jar(Class<?> c) throws Exception {
        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static Path initScript(String name) {
        String dir = System.getProperty("axiom.test.initScripts");
        return (dir != null ? Path.of(dir) : Path.of("../../gradle").toAbsolutePath().normalize()).resolve(name);
    }
}
