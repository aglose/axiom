package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.axiom.cli.AxiomMain;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole path of a capture, with nothing driven by hand: JUnit 4 tests run by
 * {@code JUnitCore} in a forked JVM under the built agent, then snapshot, a changed helper,
 * select, a second run and verify.
 *
 * <p>Reported against v0.3.5: a test read a {@code static final} whose initializer had called a
 * helper during an earlier test. The helper's return value was changed; the initializer's
 * bytecode was not. Only the earlier test was selected, the reader was the only test that
 * failed, and {@code verify} exited 2. {@code CachedStateWitnessTest} covers the recorder with
 * the probes driven directly; this test covers the JUnit 4 hook and the command line around it.
 */
class JUnit4StaticInitializerEndToEndTest {

    private static final String WARM = "com.demo.cached.junit4.WarmThenReadTest";
    private static final String OTHER = "com.demo.cached.junit4.OtherClassReaderTest";
    private static final String CONTROL = "com.demo.cached.junit4.FloorControlTest";
    private static final List<String> PRODUCTION = List.of("PriceRule", "PriceList", "PriceIndex", "PriceFloor");
    private static final List<String> TESTS = List.of("WarmThenReadTest", "OtherClassReaderTest", "FloorControlTest");

    /** Every test whose value comes from the changed method, however far behind an initializer. */
    private static final Set<String> READERS = Set.of(
            WARM + "#aWarm", WARM + "#bReader", OTHER + "#readsTheIndex", OTHER + "#readsTheList");
    /** The tests that assert on the value: they fail once the method returns something else. */
    private static final Set<String> FAILING = Set.of(
            WARM + "#bReader", OTHER + "#readsTheIndex", OTHER + "#readsTheList");

    @TempDir
    Path temp;

    @Test
    void theReaderIsSelectedWhenAnEarlierTestOfItsClassInitializedTheValue() throws Exception {
        // The reported order: aWarm initializes, bReader only reads
        check(List.of(WARM, OTHER, CONTROL));
    }

    @Test
    void theReadersAreSelectedWhenAnotherClassInitializedTheValue() throws Exception {
        // Reversed: the index is initialized first, by another class, and takes the list with it
        check(List.of(CONTROL, OTHER, WARM));
    }

    private void check(List<String> classOrder) throws Exception {
        String agent = System.getProperty("axiom.test.agentJar");
        String boot = System.getProperty("axiom.test.bootJar");
        assumeTrue(agent != null && Files.isRegularFile(Path.of(agent)) && boot != null && Files.isRegularFile(Path.of(boot)),
                "needs the built agent and boot jars (the Gradle test task passes them)");

        Path repo = temp.resolve("repo");
        Path main = repo.resolve("app/build/classes/java/main");
        Path test = repo.resolve("app/build/classes/java/test");
        for (String name : PRODUCTION) copyClass(main, "com.demo.cached." + name);
        for (String name : TESTS) copyClass(test, "com.demo.cached.junit4." + name);
        String classPath = main + File.pathSeparator + test + File.pathSeparator + junit4ClassPath();

        Path baseline = temp.resolve("witness-baseline");
        Run first = junitCore(agent, boot, baseline, classPath, classOrder);
        assertEquals(0, first.exitCode, "every test passes before the change:\n" + first.output);
        assertEquals(5, Files.readAllLines(baseline.resolve("w.jsonl"), StandardCharsets.UTF_8).size(), "one witness per test");

        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, baseline, golden, "android");
        assertEquals(Set.of(), AxiomMain.computeSelection(repo, golden, "android").toRun(), "nothing changed yet");

        Path ruleClass = main.resolve("com/demo/cached/PriceRule.class");
        Files.write(ruleClass, CachedStateWitnessTest.withReturnValue(Files.readAllBytes(ruleClass), "rate", 7, 8));
        AxiomMain.SelectionResult selection = AxiomMain.computeSelection(repo, golden, "android");
        assertEquals(new TreeSet<>(READERS), new TreeSet<>(selection.toRun()),
                "every reader of the value is selected, and the control is not");

        Path after = temp.resolve("witness-after");
        Run second = junitCore(agent, boot, after, classPath, classOrder);
        assertEquals(1, second.exitCode, "the readers now fail:\n" + second.output);
        Set<String> failed = new TreeSet<>();
        for (String line : Files.readAllLines(after.resolve("w.jsonl"), StandardCharsets.UTF_8)) {
            if (line.contains("\"passed\":false")) failed.add(between(line, "\"test\":\"", "\""));
        }
        assertEquals(new TreeSet<>(FAILING), failed);
        assertTrue(selection.toRun().containsAll(failed), "no failing test was skipped");
        assertFalse(selection.toRun().contains(CONTROL + "#readsTheFloor"));
        assertEquals(0, AxiomMain.runCli(
                "verify", "--repo", repo.toString(), "--golden", golden.toString(),
                "--actual-witness-dir", after.toString(), "--target", "android"),
                "verify finds no skipped test that failed");
    }

    private record Run(int exitCode, String output) {}

    /** Runs the classes in the given order with {@code JUnitCore} in a new JVM under the agent. */
    private Run junitCore(String agent, String boot, Path witnessDir, String classPath, List<String> classes)
            throws IOException, InterruptedException {
        Files.createDirectories(witnessDir);
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-javaagent:" + agent + "=boot=" + boot + ",out=" + witnessDir.resolve("w.jsonl") + ",packages=com.demo.cached");
        cmd.add("-cp");
        cmd.add(classPath);
        cmd.add("org.junit.runner.JUnitCore");
        cmd.addAll(classes);
        Path log = witnessDir.resolve("junit.log");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("JUnitCore did not finish: " + Files.readString(log));
        }
        return new Run(p.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
    }

    /** JUnit 4 and Hamcrest, from this JVM's class path. */
    private static String junit4ClassPath() {
        List<String> jars = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String file = Path.of(entry).getFileName().toString();
            if (file.matches("junit-4\\..*\\.jar") || file.matches("hamcrest(-core)?-\\d.*\\.jar")) jars.add(entry);
        }
        assertFalse(jars.isEmpty(), "JUnit 4 is on the test class path of this module");
        return String.join(File.pathSeparator, jars);
    }

    private static void copyClass(Path classesDir, String className) throws IOException {
        Path file = classesDir.resolve(className.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        Files.write(file, CachedStateWitnessTest.classBytes(className));
    }

    private static String between(String s, String start, String end) {
        int a = s.indexOf(start) + start.length();
        return s.substring(a, s.indexOf(end, a));
    }
}
