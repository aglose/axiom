package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Test tasks with an argument file, {@code jvmArgs("@test-jvm.args")}. A worker's arguments are in a
 * file of their own, inside which the java launcher does not expand another one.
 */
class WorkerArgFileTest {

    private static final String FIXTURE = "dev.axiom.fixtures.ArgFileWorkerFixture";

    @Test
    void aWorkerStartsWithTheOptionsInTheBuildsFile(@TempDir Path temp) throws Exception {
        // The path is relative to the task's working directory, which is not this JVM's
        Path manifest = manifestWithArgFile(temp);
        AxiomRunner.RunSummary s = V034RunnerRegressionTest.forked(
                () -> AxiomRunner.run(manifest, List.of(FIXTURE + "#theBuildsFileApplies"), null, 1)).summary();
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(1, s.passed());
    }

    @Test
    void workerJvmArgsCanNameAFileToo(@TempDir Path temp) throws Exception {
        Path manifest = manifestWithArgFile(temp);
        // Next to the build's Parallel GC a second collector would stop the JVM
        Files.writeString(temp.resolve("worker-jvm.args"), "-XX:+UseG1GC\n-Dprice.after=worker\n");
        AxiomRunner.RunSummary s = V034RunnerRegressionTest.withProperty("axiom.worker.jvmargs", "@worker-jvm.args",
                () -> AxiomRunner.run(manifest, List.of(FIXTURE + "#theWorkerJvmArgsFileWins"), null, 1)).summary();
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(1, s.passed());
    }

    @Test
    void aFileThatCannotBeReadIsNamedInTheFailure(@TempDir Path temp) throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(),
                new AxiomRunner.Launch(temp, null, List.of("-ea", "@missing.args"), List.of(), 0L, null));
        AxiomRunner.RunSummary s = V034RunnerRegressionTest.forked(
                () -> AxiomRunner.run(manifest, List.of(FIXTURE + "#theBuildsFileApplies"), null, 1)).summary();
        assertEquals(1, s.failed(), s.failures().toString());
        String f = s.failures().get(0);
        assertTrue(f.startsWith(":fixture -> [did not run: worker JVM could not start] "), f);
        assertTrue(f.contains("could not open `missing.args'"), f);
    }

    @Test
    void flagsInAFileCountAsTheBuildsChoice(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("plain.args"), "-Dprice.list=summer");
        Files.writeString(temp.resolve("compiler.args"), "-XX:TieredStopAtLevel=4");
        Files.writeString(temp.resolve("collector.args"), "-XX:+UseParallelGC");

        List<String> plain = normalWorkerArgs(temp, List.of("@plain.args"), Map.of());
        assertTrue(plain.contains("-Dprice.list=summer"), plain.toString());
        assertTrue(plain.contains("-XX:TieredStopAtLevel=1") && plain.contains("-XX:+UseSerialGC"),
                "a file without such flags leaves the choice to Axiomatic: " + plain);
        List<String> compiler = normalWorkerArgs(temp, List.of("@compiler.args"), Map.of());
        assertTrue(compiler.contains("-XX:TieredStopAtLevel=4") && !compiler.contains("-XX:TieredStopAtLevel=1"),
                compiler.toString());
        List<String> collector = normalWorkerArgs(temp, List.of("@collector.args"), Map.of());
        assertTrue(collector.contains("-XX:+UseParallelGC") && !collector.contains("-XX:+UseSerialGC"), collector.toString());
        // The launcher expands files in this variable itself
        List<String> environment = normalWorkerArgs(temp, List.of("-ea"), Map.of("JDK_JAVA_OPTIONS", "@collector.args"));
        assertFalse(environment.contains("-XX:+UseSerialGC"), environment.toString());
    }

    @Test
    void aFileIsSplitAsTheJavaLauncherSplitsIt(@TempDir Path temp) throws Exception {
        // The launcher hands what follows the main class to it, split by the same rules
        String text = Echo.class.getName() + " plain  two\tthree\r\n"
                + "# a comment \"with a quote\n"
                + "-Dprice.list=\"winter sale\" 'single \"inside\"' \"C:\\\\prices\\tnew\" C:\\prices \"\"\n"
                + "\"continued \\\n   on the next line\" \"not # a comment\" dropped#comment\n"
                + "\"left open\nnext @not-a-file \"half\"# comment\njoined \"\\q\" last";
        Path file = Files.writeString(temp.resolve("echo.args"), text);
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", Path.of(Echo.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(), "@" + file);
        Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String launcher = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor());

        List<String> ours = WorkerLauncher.parseArgFile(text);
        assertEquals(launcher, String.join("\0", ours.subList(1, ours.size())));
        assertTrue(ours.contains("-Dprice.list=winter sale") && ours.contains("C:\\prices\tnew"), ours.toString());

        // What Axiom writes for its workers reads back the same
        List<String> args = List.of("", " ", "a\"b'c#d", "x\\y\n\t\r\f", "@z", "-Dk=v");
        assertEquals(args, WorkerLauncher.parseArgFile(WorkerLauncher.argFileContent(args)));
    }

    static final class Echo {
        public static void main(String[] args) {
            System.out.print(String.join("\0", args));
        }
    }

    /** One test task in {@code temp} with {@code @test-jvm.args} between two other JVM arguments. */
    private static Path manifestWithArgFile(Path temp) throws Exception {
        Files.writeString(temp.resolve("test-jvm.args"), """
                # options of the test JVMs
                -Dprice.list="winter sale" -Dprice.before=file
                -Dprice.after=file -Dprice.task=file
                -XX:+UseParallelGC -Xmx8g
                """);
        AxiomRunner.Launch launch = new AxiomRunner.Launch(temp, null,
                List.of("-ea", "-Dprice.before=build", "@test-jvm.args", "-Dprice.after=build"), List.of(), 0L, null);
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), launch);
        String[] columns = Files.readString(manifest).split("\t", -1);
        columns[4] = AxiomRunner.encodeSystemProperties(Map.of("price.task", "task"));
        return Files.writeString(manifest, String.join("\t", columns));
    }

    private static List<String> normalWorkerArgs(Path dir, List<String> jvmArgs, Map<String, String> environment) {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(dir, null, jvmArgs, List.of(), 0L, null);
        return new WorkerLauncher().jvmArgs(new AxiomRunner.ModuleClasspath(
                ":m", "test", dir, List.of(), List.of(), Map.of(), "", launch, ":m", List.of(),
                new AxiomRunner.EnvOverrides(environment, Set.of(), false)), "2g", 1, WorkerLauncher.Kind.NORMAL);
    }
}
