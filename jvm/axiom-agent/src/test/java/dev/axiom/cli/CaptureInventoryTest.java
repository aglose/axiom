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
        // Consecutive builds rewrite sources and build scripts outside Gradle. Recheck
        // those inputs on disk even if the host file watcher has not delivered the event.
        List<String> command = new ArrayList<>(List.of("--configuration-cache", "--no-watch-fs", "--offline", "--max-workers=2"));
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
                Map.of("capture_v", 5, "task_dir", root.toString(), "task_name", "test"), true));
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static java.util.Set<String> selected(Path repo, Path golden, Map<String, dev.axiom.runner.AxiomRunner.ModuleClasspath> rows)
            throws IOException {
        return AxiomMain.computeSelection(repo, golden, null, rows).toRun();
    }

    /** One build with the results that Gradle and the agent describe differently. */
    @Test void realResultsOfOrdinarySuitesMakeAUsableBaseline() throws Exception {
        fixture();
        String platform = Files.readAllLines(root.resolve("build.gradle")).get(1);
        String vintage = System.getProperty("axiom.test.vintageEngine").replace(java.io.File.pathSeparator, "', '");
        String junit4 = "'" + jar("org.junit.runner.JUnitCore") + "', '" + jar("org.hamcrest.Matcher") + "'";
        write(root.resolve("settings.gradle"), "rootProject.name = 'reference'\ninclude 'four', 'both', 'side'\n");
        write(root.resolve("build.gradle"), "");
        write(root.resolve("four/build.gradle"), """
                plugins { id 'java' }
                dependencies { testImplementation files(%s) }
                ['laterTest', 'offTest'].each { n ->
                    tasks.register(n, Test) {
                        testClassesDirs = sourceSets.test.output.classesDirs
                        classpath = sourceSets.test.runtimeClasspath
                    }
                }
                offTest { onlyIf { false } }
                """.formatted(junit4));
        for (String module : List.of("both", "side")) {
            write(root.resolve(module + "/build.gradle"), """
                    plugins { id 'java' }
                    %s
                    dependencies { testImplementation files(%s, '%s') }
                    test { useJUnitPlatform() }
                    """.formatted(platform, junit4, vintage));
        }
        write(root.resolve("side/src/test/resources/junit-platform.properties"), """
                junit.jupiter.execution.parallel.enabled=true
                junit.jupiter.execution.parallel.mode.default=concurrent
                junit.jupiter.execution.parallel.config.strategy=fixed
                junit.jupiter.execution.parallel.config.fixed.parallelism=3
                """);
        String four = """
                package %s;
                import java.util.*;
                import org.junit.*;
                import org.junit.runner.RunWith;
                import org.junit.runners.Parameterized;
                @RunWith(Parameterized.class) public class PriceTest {
                    @Parameterized.Parameters(name = "{0}") public static List<String> names() {
                        return Arrays.asList("plain", "50%%", "tab\\tbed", "two\\nlines", "cr\\rx", "x[1](y)");
                    }
                    @Parameterized.Parameter public String name;
                    @Test public void price() { Assert.assertNotNull(name); }
                }
                """;
        write(root.resolve("four/src/test/java/four/PriceTest.java"), four.formatted("four"));
        write(root.resolve("both/src/test/java/both/PriceTest.java"), four.formatted("both"));
        String assume = """
                package %s;
                import org.junit.*;
                public class AssumeTest {
                    @Test public void aborted() { Assume.assumeTrue(false); }
                    @Test public void passes() {}
                }
                """;
        write(root.resolve("four/src/test/java/four/AssumeTest.java"), assume.formatted("four"));
        write(root.resolve("both/src/test/java/both/AssumeTest.java"), assume.formatted("both"));
        write(root.resolve("four/src/test/java/four/RateBase.java"),
                "package four; public abstract class RateBase { @org.junit.Test public void inherited() {} }");
        write(root.resolve("four/src/test/java/four/SetupTest.java"), """
                package four;
                import org.junit.*;
                public class SetupTest extends RateBase {
                    @BeforeClass public static void open() { throw new IllegalStateException("no table"); }
                    @Test public void own() {}
                }
                """);
        write(root.resolve("four/src/test/java/four/TeardownTest.java"), """
                package four;
                import org.junit.*;
                public class TeardownTest {
                    @AfterClass public static void close() { throw new IllegalStateException("still open"); }
                    @Test public void own() {}
                }
                """);
        write(root.resolve("both/src/test/java/both/RateTest.java"), """
                package both;
                import java.util.List;
                import org.junit.jupiter.api.*;
                import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
                import static org.junit.jupiter.api.DynamicTest.dynamicTest;
                class RateTest {
                    @Test void aborted() { Assumptions.assumeTrue(false); }
                    @Test void passes() {}
                    @TestFactory List<DynamicNode> tree() {
                        return List.of(dynamicContainer("rates", List.of(dynamicTest("one", () -> {}), dynamicTest("two", () -> {}))));
                    }
                    @TestFactory List<DynamicNode> located() {
                        return List.of(dynamicTest("one", java.net.URI.create("file:///rates"), () -> {}));
                    }
                }
                """);
        write(root.resolve("both/src/test/java/both/SetupTest.java"), """
                package both;
                import org.junit.jupiter.api.*;
                class SetupTest {
                    @BeforeAll static void open() { throw new IllegalStateException("no table"); }
                    @Test void own() {}
                    @Nested class Detail { @Test void inner() {} }
                }
                """);
        write(root.resolve("both/src/test/java/both/TeardownTest.java"), """
                package both;
                import org.junit.jupiter.api.*;
                class TeardownTest {
                    @AfterAll static void close() { throw new IllegalStateException("still open"); }
                    @Test void own() {}
                }
                """);
        write(root.resolve("side/src/test/java/side/SideTest.java"), """
                package side;
                import java.util.concurrent.*;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.params.ParameterizedTest;
                import org.junit.jupiter.params.provider.ValueSource;
                class SideTest {
                    static final CyclicBarrier ALL = new CyclicBarrier(3);
                    @ParameterizedTest @ValueSource(ints = {1, 2, 3}) void rate(int n) throws Exception {
                        ALL.await(20, TimeUnit.SECONDS);
                        if (n == 2) throw new AssertionError("rate " + n);
                    }
                }
                """);
        Path dir = Files.createDirectories(root.resolve("home/libexec"));
        Files.copy(Path.of(System.getProperty("axiom.test.agentJar")), dir.resolve("axiom-agent-all.jar"));
        Files.copy(Path.of(System.getProperty("axiom.test.bootJar")), dir.resolve("axiom-boot.jar"));
        Path w = root.resolve("w"), manifest = root.resolve("manifest");
        gradle("-I", script("shadow"), "-I", script("export"), "-Daxiom.home=" + dir.getParent(), "-Daxiom.out=" + w,
                "-Daxiom.manifest=" + manifest, "-Daxiom.external=probe", "--continue", ":four:test", ":four:offTest", ":both:test", ":side:test",
                ":four:axiomExportClasspath").buildAndFail();

        Path golden = root.resolve("all.axg"), packed = root.resolve("all.axb");
        assertEquals(0, AxiomMain.runCli("snapshot", "--repo", root.toString(), "--witness-dir", w.toString(), "--out", golden.toString()));
        var store = AxiomMain.readGolden(golden);
        AxiomMain.runCli("pack", "--golden", golden.toString(), "--out", packed.toString());
        assertEquals(store.tests().keySet(), AxiomMain.readGolden(packed).tests().keySet());
        for (String id : List.of("price[tab\tbed]", "price[two\nlines]", "price[cr\rx]", "price[50%]", "price[x[1](y)]")) {
            assertTrue(store.tests().get("four.PriceTest#" + id).sealed(), id);
            assertTrue(store.tests().containsKey("both.PriceTest#" + id), id);
        }
        assertEquals(store.tests().keySet(), AxiomMain.readTestDurations(golden).keySet());
        var run = selected(root, golden, Map.of());
        assertEquals(run, selected(root, packed, Map.of()));
        // Ordinary passing tests stay skippable, whatever the engine calls them
        for (String id : List.of("four.AssumeTest#passes", "both.AssumeTest#passes", "both.RateTest#passes", "both.RateTest#tree",
                "four.PriceTest#price[plain]", "both.PriceTest#price[plain]")) {
            assertTrue(store.tests().containsKey(id), id);
            assertFalse(run.contains(id), id);
        }
        // A failed setup leaves no witness, a failed teardown leaves passing ones: neither may be skipped
        for (String id : List.of("four.SetupTest#own", "four.TeardownTest#own", "both.SetupTest#own", "both.SetupTest$Detail#inner",
                "both.TeardownTest#own", "side.SideTest#rate")) {
            assertTrue(run.contains(id), id + " in " + run);
        }
        assertFalse(store.tests().get("side.SideTest#rate").passed(), "one of its invocations failed");

        // Verify counts a failed class as a failure of its tests: a violation only where they are skipped
        String[] verify = {"verify", "--repo", root.toString(), "--golden", golden.toString(), "--actual-witness-dir", w.toString()};
        assertEquals(0, AxiomMain.runCli(verify));
        var trusting = new java.util.TreeMap<>(store.tests());
        trusting.computeIfPresent("both.TeardownTest#own", (id, r) ->
                new AxiomMain.WitnessRecord(id, true, true, r.durationUs(), r.atoms()));
        Path wrong = root.resolve("wrong.axb");
        dev.axiom.store.AxiomBinaryStore.writeBinary(wrong, new AxiomMain.GoldenStore(store.atoms(), trusting));
        verify[4] = wrong.toString();
        assertEquals(2, AxiomMain.runCli(verify));

        // One line per ID: a name with a line end runs as its method
        Path changed = root.resolve("changed.axb"), ids = root.resolve("ids");
        var tests = new java.util.TreeMap<>(store.tests());
        tests.replaceAll((id, r) -> new AxiomMain.WitnessRecord(id, r.passed(), false, r.durationUs(), r.atoms()));
        dev.axiom.store.AxiomBinaryStore.writeBinary(changed, new AxiomMain.GoldenStore(store.atoms(), tests));
        AxiomMain.runCli("select", "--repo", root.toString(), "--golden", changed.toString(), "--out", ids.toString());
        assertTrue(Files.readAllLines(ids).containsAll(List.of("four.PriceTest#price", "four.PriceTest#price[50%]")));
        assertTrue(Files.readAllLines(ids).stream().allMatch(l -> l.contains("#") || l.startsWith("[engine:")), "a broken ID");

        // The manifest has laterTest, which never ran, and offTest, which the build turned off
        Path one = Files.createDirectory(root.resolve("one"));
        try (var files = Files.list(w)) {
            for (Path f : files.filter(f -> f.getFileName().toString().startsWith("four_")).toList()) {
                Files.copy(f, one.resolve(f.getFileName()));
            }
        }
        var rows = dev.axiom.runner.AxiomRunner.readManifest(manifest);
        assertEquals(3, rows.size());
        assertEquals(List.of("test"), CaptureInventory.checkTasks(one, rows).values().stream().map(r -> r.taskName()).toList());
        Path tasks = root.resolve("tasks.axg");
        AxiomMain.runCli("snapshot", "--repo", root.toString(), "--witness-dir", one.toString(), "--out", tasks.toString(),
                "--manifest", manifest.toString());
        assertTrue(selected(root, tasks, rows).containsAll(List.of("four.AssumeTest#passes", "four.SetupTest#inherited")));
        var onlyTest = new java.util.LinkedHashMap<>(rows);
        onlyTest.values().removeIf(r -> !r.taskName().equals("test"));
        var narrow = selected(root, tasks, onlyTest);
        assertTrue(narrow.containsAll(List.of("four.SetupTest#inherited", "four.SetupTest#own", "four.TeardownTest#own")), narrow.toString());
        assertFalse(narrow.contains("four.AssumeTest#passes"), narrow.toString());
        // The same gap is an error when the user named the task
        for (Path f : List.of(one.resolve(expected(one, "_test")), one.resolve(expected(one, "_offTest")))) {
            Files.writeString(f, Files.readString(f) + "\tREQUESTED");
        }
        var error = assertThrows(IOException.class, () -> CaptureInventory.checkTasks(one, rows));
        assertTrue(error.getMessage().contains(":four:laterTest") && !error.getMessage().contains("offTest"), error.getMessage());
    }

    private static String expected(Path dir, String task) throws IOException {
        try (var files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(task + ".jsonl.expected")).findFirst().orElseThrow();
        }
    }

    /** Reconciles made-up witnesses ("+" passed, "-" failed) with made-up Gradle results. */
    private CaptureInventory.Reconciliation reconcile(List<String> witnesses, String... results) throws IOException {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        java.util.function.Function<String, String> encode = s -> encoder.encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path file = root.resolve("w.jsonl");
        var ledger = new StringBuilder("AXIOM1\t" + encode.apply("/rates") + "\t" + encode.apply("test") + "\n");
        for (String result : results) {
            String[] r = result.split(" ", 2);
            ledger.append(r[0]).append('\t').append(encode.apply(r[1])).append('\n');
        }
        Files.writeString(Path.of(file + ".gradle"), ledger.append("END\t" + results.length + "\n"));
        Files.writeString(Path.of(file + ".expected"), "EXPECTED\t" + encode.apply("/rates\ntest"));
        var inventory = CaptureInventory.open(file);
        for (String w : witnesses) {
            inventory.record(Map.of("task_dir", "/rates", "task_name", "test", "test", w.substring(1), "passed", w.charAt(0) == '+'), true);
        }
        return inventory.finish();
    }

    @Test void namesThatDifferBetweenTheEngineAndGradle() throws Exception {
        String kotlin = "p.RateTest#rounds up (half)";
        assertEquals(new CaptureInventory.Reconciliation(), reconcile(List.of("+" + kotlin, "+" + kotlin, "+p.RateTest#f"),
                "SUCCESS " + kotlin + "()", "SUCCESS " + kotlin + "(int)[2]", "SUCCESS p.RateTest#f(String, int[])[1]"));
        assertEquals(new CaptureInventory.Reconciliation(), reconcile(List.of("+" + kotlin), "SUCCESS " + kotlin), "JUnit 4");
        // ArchUnit: some versions report the field, others only the class
        String rule = "+[engine:archunit]/[class:p.RulesTest]/[field:%s]";
        for (String name : List.of("names", "")) {
            assertEquals(new CaptureInventory.Reconciliation(), reconcile(List.of(rule.formatted("names"), rule.formatted("names")),
                    "SUCCESS p.RulesTest#" + name, "SUCCESS p.RulesTest#" + name));
        }
        var broken = reconcile(List.of(rule.formatted("a"), rule.formatted("b")), "SUCCESS p.RulesTest#", "FAILURE p.RulesTest#");
        assertEquals(2, broken.failedTests().size(), "either can be the one that failed");
        // Gradle's result wins over a witness that says the test passed
        assertEquals(java.util.Set.of("p.A#t"), reconcile(List.of("+p.A#t"), "FAILURE p.A#t").failedTests());
        // A test that runs a launcher of its own records classes that Gradle never reports
        assertEquals(new CaptureInventory.Reconciliation(), reconcile(List.of("+p.A#t", "+p.Inner#x"), "SUCCESS p.A#t"));
    }

    @Test void theWitnessOfAClassStandsForAllItsResults() throws Exception {
        // Names of rows, cases and generated tests do not matter; a factory's class can have none
        assertEquals(new CaptureInventory.Reconciliation(), reconcile(List.of("+p.RateSpec", "+p.NgFactory"),
                "SUCCESS p.RateSpec#rate of 1", "SUCCESS p.RateSpec#rate of 2", "SUCCESS p.RateSpec$Rows#a"));
        var failed = reconcile(List.of("+p.RateSpec", "+p.FeeSpec"), "SUCCESS p.RateSpec#a", "FAILURE p.RateSpec#b", "SUCCESS p.FeeSpec#a");
        assertEquals(java.util.Set.of("p.RateSpec"), failed.failedTests());
        assertEquals(java.util.Set.of("p.RateSpec"), reconcile(List.of("+p.RateSpec"), "SUCCESS p.RateSpec#a", "SKIPPED p.RateSpec#b")
                .unsealed().keySet());
        // A class without a witness is still an error, and so is one with a similar name
        for (String other : List.of("p.FeeSpec", "p.RateSpecs")) {
            var error = assertThrows(IOException.class, () -> reconcile(List.of("+p.RateSpec"), "SUCCESS p.RateSpec#a", "SUCCESS " + other + "#a"));
            assertTrue(error.getMessage().contains(other + "#a"), error.getMessage());
        }
    }

    @Test void testsOfOtherEnginesStayAlwaysRunButNeverPassUnseen() throws Exception {
        String kotest = "+[engine:kotest]/[spec:p.RateSpec]/[test:%s]";
        var specs = reconcile(List.of(kotest.formatted("a"), kotest.formatted("b")), "SUCCESS p.RateSpec#a", "SUCCESS p.RateSpec#b");
        assertEquals(2, specs.unsealed().size());
        var fewer = reconcile(List.of(kotest.formatted("a")), "SUCCESS p.RateSpec#a", "SUCCESS p.RateSpec#b");
        assertEquals(java.util.Set.of("p.RateSpec"), fewer.unrecordedClasses());
        assertEquals(1, reconcile(List.of("+[engine:cucumber]/[feature:rates]/[scenario:3]"), "SUCCESS Rates#adds").unsealed().size());
        var spock = reconcile(List.of("+p.RateSpec#row #a"), "SUCCESS p.RateSpec#row 1", "SUCCESS p.RateSpec#row 2");
        assertEquals(java.util.Set.of("p.RateSpec#row #a"), spock.unsealed().keySet());
        assertEquals(java.util.Set.of("p.RateSpec"), spock.unrecordedClasses());
        var error = assertThrows(IOException.class, () -> reconcile(List.of("+p.A#t"), "SUCCESS p.A#t",
                "SUCCESS p.NgTest#a", "SUCCESS p.NgTest#b", "SUCCESS p.A#u"));
        for (String part : List.of("3 test(s) in task test of /rates", "p.NgTest#a", "p.NgTest#b", "p.A#u", "run it without Axiomatic")) {
            assertTrue(error.getMessage().contains(part), error.getMessage());
        }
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
                test { useTestNG { suites 'rates.xml' } }
                """, java.nio.file.StandardOpenOption.APPEND);
        String[] args = {"-I", script("filter"), "-Daxiom.selected.file=" + ids, "test"};
        assertTrue(gradle(args).build().getOutput().contains("test framework TestNG with suite files, which Axiomatic does not support. Running all"));
        Files.writeString(root.resolve("build.gradle"), "test { useJUnitPlatform() }\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path services = Files.createDirectories(root.resolve("src/test/resources/META-INF/services"));
        for (String engine : List.of("net.jqwik.engine.JqwikTestEngine", "io.cucumber.junit.platform.engine.CucumberTestEngine")) {
            Files.writeString(services.resolve("org.junit.platform.engine.TestEngine"), engine);
            assertTrue(gradle(args).buildAndFail().getOutput().contains(engine));
        }
    }
}
