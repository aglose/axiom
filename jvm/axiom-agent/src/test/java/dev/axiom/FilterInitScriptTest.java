package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What {@code axiom-filter.init.gradle.kts} runs in a real (nested) Gradle build, and which of the
 * same modules {@code axiom-export.init.gradle.kts} exports. All tests share one project.
 */
class FilterInitScriptTest {

    /** Names a JUnit Platform engine Axiom does not know. Its only test fails with -Pseed. */
    private static final String ENGINE = """
            package fixture;
            import org.junit.platform.engine.*;
            import org.junit.platform.engine.support.descriptor.*;
            public class RowEngine implements TestEngine {
                public String getId() { return "rows"; }
                public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
                    var root = new EngineDescriptor(id, "rows");
                    root.addChild(new AbstractTestDescriptor(id.append("row", "one"), "one", ClassSource.from(RowEngine.class)) {
                        public Type getType() { return Type.TEST; }
                    });
                    return root;
                }
                public void execute(ExecutionRequest request) {
                    var listener = request.getEngineExecutionListener();
                    var root = request.getRootTestDescriptor();
                    listener.executionStarted(root);
                    for (var row : root.getChildren()) {
                        listener.executionStarted(row);
                        listener.executionFinished(row, Boolean.getBoolean("seed")
                                ? TestExecutionResult.failed(new AssertionError("seeded-row-failure"))
                                : TestExecutionResult.successful());
                    }
                    listener.executionFinished(root, TestExecutionResult.successful());
                }
            }
            """;

    @TempDir static Path tmp;
    private static Path project;

    @Test
    void aSelectedNestedTestRunsAndItsFailureFailsTheBuild() throws Exception {
        // JUnit 4 runs a static nested class on its own. Jupiter reaches @Nested classes through the
        // outer class, also when the build excludes their class files.
        BuildResult four = filtered("-Pseed", ":rates:test", ":rates\tfixture.PriceListTest$RowsTest#row").buildAndFail();
        assertTrue(four.getOutput().contains("RowsTest > row FAILED"), four.getOutput());
        assertEquals(List.of("fixture.PriceListTest$RowsTest#row"), ran("rates"));

        BuildResult five = filtered("-Pseed", ":rates:test", ":rates:test\tfixture.RateTableTest$Discounts$Seasonal#winter")
                .buildAndFail();
        assertTrue(five.getOutput().contains("winter() FAILED"), five.getOutput());
        assertEquals(List.of("fixture.RateTableTest$Discounts$Seasonal#winter"), ran("rates"));

        // A unique id names the outer class, and must reach the nested ones too
        filtered("-Pseed", ":rates:test",
                ":rates\t[engine:junit-jupiter]/[class:fixture.RateTableTest]/[nested-class:Discounts]/[test-factory:x()]")
                .buildAndFail();
        assertTrue(ran("rates").contains("fixture.RateTableTest$Discounts$Seasonal#winter"), ran("rates").toString());
    }

    @Test
    void exactlyTheSelectedTestsRunAndTestsTheBuildLeavesOutOnlyWarn() throws Exception {
        String[] lines = {
            ":rates\tfixture.PriceListTest#total",
            ":rates\tfixture.RateTableTest#total",
            ":rates\tfixture.RateTableTest#inherited",
            ":rates\tfixture.RowsParameterizedTest#adds[1]",
            ":rates\tfixture.RateTableTest#slow", // excludeTags
            ":rates\tfixture.RateTableTest#excluded", // excludeTestsMatching
            ":rates\tfixture.IgnoredTest#ignored", // class-level @Ignore
            ":rates\tfixture.AssumedTest#assumed", // assumption in @BeforeClass
        };
        // :empty calls useJUnitPlatform() without an engine or a test
        GradleRunner normal = filtered("-Dorg.gradle.unsafe.isolated-projects=true", ":rates:test :empty:test", lines);
        BuildResult r = normal.build();
        assertEquals(List.of("fixture.PriceListTest#total", "fixture.RateTableTest#inherited", "fixture.RateTableTest#total",
                "fixture.RowsParameterizedTest#adds[0]", "fixture.RowsParameterizedTest#adds[1]"), ran("rates"));
        String warning = r.getOutput().lines().filter(l -> l.contains("Gradle did not report")).findFirst().orElseThrow();
        for (String quiet : List.of("RateTableTest.slow", "RateTableTest.excluded")) {
            assertTrue(warning.contains(quiet), warning);
        }
        assertFalse(warning.contains("total") || warning.contains("inherited") || warning.contains("adds"), warning);

        // Preserve the reports and the selection. Only strictness changes between these builds.
        List<String> args = new ArrayList<>(normal.getArguments());
        args.add("-Daxiom.filter.strict=true");
        BuildResult strict = gradle(args).buildAndFail();
        assertTrue(strict.getOutput().contains("Gradle did not report"), strict.getOutput());
        assertTrue(strict.getOutput().contains("Reusing configuration cache"), strict.getOutput());
    }

    @Test
    void ownersThatDidNotRunWarnAndAMissingClassFails() throws Exception {
        String rate = ":rates\tfixture.PriceListTest#total";
        BuildResult split = filtered("", ":rates:test", rate, ":custom\tfixture.RowEngine#one").build();
        assertTrue(split.getOutput().contains("ran no Test task in this build: [:custom]"), split.getOutput());
        BuildResult complete = filtered("-Daxiom.filter.requireAll=true", ":rates:test", rate, ":custom\tfixture.RowEngine#one")
                .buildAndFail();
        assertTrue(complete.getOutput().contains("ran no Test task in this build: [:custom]"), complete.getOutput());

        BuildResult task = filtered("", ":rates:test", rate, ":rates:test\tfixture.GoneTest#total").buildAndFail();
        assertTrue(task.getOutput().contains("Cannot filter :rates:test: it has no test classes [fixture.GoneTest]"),
                task.getOutput());

        // A line that names the project goes to each of its Test tasks: one of them must have the class
        String extra = ":rates\tfixture.ExtraTest#extra";
        filtered("", ":rates:test :rates:extraTest", rate, extra).build();
        assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
        assertEquals(List.of("fixture.ExtraTest#extra"), ran("rates", "extraTest"));
        BuildResult nowhere = filtered("", ":rates:test", rate, ":rates\tfixture.GoneTest#total").buildAndFail();
        assertTrue(nowhere.getOutput().contains("are in no Test task that ran: [:rates fixture.GoneTest]"), nowhere.getOutput());

        // A plain list goes to every Test task of the build
        BuildResult plain = filtered("", ":rates:test", "fixture.PriceListTest#total", "other.GoneTest#total").build();
        assertTrue(plain.getOutput().contains("are in no Test task that ran: [other.GoneTest]"), plain.getOutput());
        assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
    }

    @Test
    void aFileSelectionSeesSameLengthEditsBetweenTasksAndOnCacheReuse() throws Exception {
        Path change = Files.writeString(tmp.resolve("change.init.gradle"), """
                gradle.beforeProject { p ->
                    if (p.path != ':rates') return
                    def file = new File(System.getProperty('axiom.selected.file'))
                    p.tasks.withType(Test).configureEach { t ->
                        if (t.name == 'test') t.mustRunAfter('extraTest')
                        if (t.name == 'extraTest') t.doLast {
                            def stamp = file.lastModified()
                            file.setText(file.getText('UTF-8').replace('#total', '#other'), 'UTF-8')
                            assert file.setLastModified(stamp)
                        }
                    }
                }
                """);
        String extra = ":rates:extraTest\tfixture.ExtraTest#extra";
        String first = ":rates:test\tfixture.PriceListTest#total";
        String tasks = ":rates:extraTest :rates:test";
        String init = "--init-script=" + change;
        GradleRunner run = filtered(init, "--configuration-cache " + tasks, extra, first);
        run.build();
        assertEquals(List.of("fixture.ExtraTest#extra"), ran("rates", "extraTest"));
        assertEquals(List.of("fixture.PriceListTest#other"), ran("rates"));

        // Preserve all outputs. Mixing a plain request into a scoped file must invalidate the
        // filtered result and disable filtering for every owner, even on configuration-cache reuse.
        Files.writeString(tmp.resolve("selected.tsv"), extra + "\n" + first + "\nfixture.PriceListTest#other\n");
        BuildResult mixed = run.build();
        assertTrue(mixed.getOutput().contains("Reusing configuration cache"), mixed.getOutput());
        assertEquals(TaskOutcome.SUCCESS, mixed.task(":rates:test").getOutcome());
        assertTrue(ran("rates").containsAll(List.of("fixture.PriceListTest#other", "fixture.PriceListTest#total")));
    }

    @Test
    void anUnsupportedEngineRunsInFullAndIsNotExported() throws Exception {
        // Nothing can select its tests, so a selection without them must not skip them either
        BuildResult r = filtered("-Pseed", "--continue :custom:test :empty:test", ":rates\tfixture.PriceListTest#total")
                .buildAndFail();
        assertTrue(r.getOutput().contains("There were failing tests"), r.getOutput());
        assertEquals(1, ran("custom").size());
        assertTrue(r.getOutput().contains(":custom:test uses the test engines [fixture.RowEngine]"), r.getOutput());

        Path manifest = tmp.resolve("classpaths.tsv");
        BuildResult all = export(manifest, "axiomExportClasspath").build();
        assertTrue(all.getOutput().contains("WARNING: :custom:test uses the test engines [fixture.RowEngine]"), all.getOutput());
        // Jupiter with Vintage, and a module without tests, are exported as before
        assertEquals(List.of(":empty test", ":rates extraTest", ":rates test"), rows(manifest));

        BuildResult named = export(manifest, "axiomExportClasspath", "-Daxiom.export.tasks=:custom:test,:rates:test").buildAndFail();
        assertTrue(named.getOutput().contains("Axiomatic cannot select the tests of :custom:test"), named.getOutput());
        BuildResult only = export(manifest, ":custom:axiomExportClasspath", "-Daxiom.export.tasks=test").buildAndFail();
        assertTrue(only.getOutput().contains("supports none of the tasks in -Daxiom.export.tasks: [:custom:test]"), only.getOutput());

        // The words of a Gradle command, as CI passes them
        BuildResult words = export(manifest, "axiomExportClasspath",
                "-Daxiom.export.tasks=:rates:test check --continue -x :empty:test").build();
        assertTrue(words.getOutput().contains("[check] did not match an enabled Gradle Test task"), words.getOutput());
        assertEquals(List.of(":rates test"), rows(manifest));
        BuildResult none = export(manifest, "axiomExportClasspath", "-Daxiom.export.tasks=check").buildAndFail();
        assertTrue(none.getOutput().contains("names no enabled Gradle Test task: [check]"), none.getOutput());
    }

    @Test
    void oneBuildSelectsOnWhatItJustCompiledAndNeverUsesAnOldSelection() throws Exception {
        Path late = project.resolve("rates/src/test/java/fixture/LateTest.java");
        Path golden = Files.writeString(tmp.resolve("golden.axb"), "");
        Path manifest = tmp.resolve("one/classpaths.tsv");
        List<String> all = List.of("fixture.PriceListTest#other", "fixture.PriceListTest#total");
        try {
            BuildResult first = selected(0, ":rates\tfixture.PriceListTest#total").build();
            assertTrue(first.getOutput().contains("Configuration cache entry stored"), first.getOutput());
            assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
            // The manifest has neither: one was not asked for, the other has an unknown engine
            assertEquals(List.of("fixture.ExtraTest#extra"), ran("rates", "extraTest"));
            assertEquals(TaskOutcome.SUCCESS, first.task(":custom:test").getOutcome());

            // The next build reuses the configuration. It must not reuse the selection that was made with it
            Files.writeString(late, "package fixture; public class LateTest { @org.junit.Test public void late() {} }");
            BuildResult second = selected(0, ":rates\tfixture.PriceListTest#other", ":rates\tfixture.LateTest#late").build();
            assertTrue(second.getOutput().contains("Reusing configuration cache"), second.getOutput());
            assertTrue(second.getOutput().contains("LateTest was compiled"), second.getOutput());
            assertEquals(List.of("fixture.LateTest#late", "fixture.PriceListTest#other"), ran("rates"));

            // The rows are those that the baseline's own export writes
            List<String> rows = Files.readAllLines(manifest);
            Path plain = tmp.resolve("plain.tsv");
            export(plain, "axiomExportClasspath", "-Daxiom.export.tasks=test").build();
            assertEquals(new TreeSet<>(Files.readAllLines(plain)), new TreeSet<>(rows));

            BuildResult nothing = selected(0).build();
            assertEquals(TaskOutcome.SKIPPED, nothing.task(":rates:test").getOutcome());

            // No valid selection: everything runs, although a filtered run came before
            selected(0, ":rates\tfixture.PriceListTest#total").build();
            BuildResult refused = selected(4, ":rates\tfixture.PriceListTest#total").build();
            assertTrue(refused.getOutput().contains("all tests run: axiomatic select ended with exit code 4"), refused.getOutput());
            assertTrue(ran("rates").containsAll(all), ran("rates").toString());
            for (String line : List.of("fixture.PriceListTest#total", ":gone\tfixture.PriceListTest#total")) {
                assertTrue(selected(0, line).build().getOutput().contains("names no exported Test task"));
                assertTrue(ran("rates").containsAll(all), ran("rates").toString());
            }
            for (String task : List.of(":axiomSelect", ":axiomStartSelection", ":rates:axiomPrepareTests", ":rates:axiomExportClasspath")) {
                List<String> without = new ArrayList<>(selected(0, ":rates\tfixture.PriceListTest#total").getArguments());
                without.addAll(List.of("-x", task));
                gradle(without).build();
                assertTrue(ran("rates").containsAll(all), task + ": " + ran("rates"));
            }
            Files.delete(golden);
            assertTrue(selected(0, ":rates\tfixture.PriceListTest#total").build().getOutput().contains("there is no baseline"));
            assertTrue(ran("rates").containsAll(all), ran("rates").toString());
        } finally {
            Files.deleteIfExists(late);
        }
    }

    @Test
    void mixedOwnersKeepTheirRequestsAndAnIncompleteRowRunsEverything() throws Exception {
        Files.writeString(tmp.resolve("golden.axb"), "");
        GradleRunner normal = selected(0, ":rates\tfixture.PriceListTest#total",
                ":rates:test\tfixture.RowsParameterizedTest#adds[1]",
                "#helper\t:rates:test\tfixture.MissingHost",
                ":rates:test\tfixture.MissingHost");
        BuildResult mixed = normal.build();
        assertEquals(List.of("fixture.PriceListTest#total", "fixture.RowsParameterizedTest#adds[0]",
                "fixture.RowsParameterizedTest#adds[1]"), ran("rates"));
        assertFalse(mixed.getOutput().contains("Gradle did not report"), mixed.getOutput());

        // Strictness changes how the filter checks results, not the inputs recorded for the test JVM.
        Path manifest = tmp.resolve("one/classpaths.tsv");
        var before = new TreeSet<>(Files.readAllLines(manifest));
        List<String> args = new ArrayList<>(normal.getArguments());
        args.add("-Daxiom.filter.strict=true");
        BuildResult strict = gradle(args).build();
        assertEquals(TaskOutcome.SUCCESS, strict.task(":rates:test").getOutcome());
        assertEquals(before, new TreeSet<>(Files.readAllLines(manifest)));

        // A truncated row for a different owner cannot justify filtering :rates:test.
        BuildResult broken = selected(0, ":rates:test\tfixture.PriceListTest#total", ":empty:test\t").build();
        assertTrue(broken.getOutput().contains("all tests run"), broken.getOutput());
        assertTrue(ran("rates").contains("fixture.PriceListTest#other"));
    }

    @Test
    void onlyProjectsNamedByAbsoluteTaskPathsNeedToExport() throws Exception {
        Files.writeString(tmp.resolve("golden.axb"), "");
        List<String> args = new ArrayList<>(selected(0, ":rates\tfixture.PriceListTest#total").getArguments());
        args.removeIf(a -> a.startsWith("-Daxiom.export.tasks="));
        args.add("-Daxiom.export.tasks=:rates:test,:empty:test");
        BuildResult scoped = gradle(args).build();
        assertNull(scoped.task(":axiomExportClasspath"));
        assertNull(scoped.task(":custom:axiomPrepareTests"));
        assertNull(scoped.task(":custom:axiomExportClasspath"));
        assertEquals(List.of(":empty test", ":rates test"), rows(tmp.resolve("one/classpaths.tsv")));
        assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
        assertEquals(List.of("fixture.ExtraTest#extra"), ran("rates", "extraTest"));

        BuildResult reused = gradle(args).build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache"), reused.getOutput());
        assertNull(reused.task(":custom:axiomExportClasspath"));

        // A task outside the manifest must still run in full, even when the selection is empty.
        Files.writeString(tmp.resolve("answer"), "");
        args.add("-Pseed");
        BuildResult seeded = gradle(args).buildAndFail();
        assertEquals(TaskOutcome.FAILED, seeded.task(":custom:test").getOutcome());

        // A bare name can match any project. Unknown paths must still reach the exporter's validation.
        args.remove("-Pseed");
        args.remove("-Daxiom.export.tasks=:rates:test,:empty:test");
        args.add("-Daxiom.export.tasks=:rates:test,test");
        assertEquals(TaskOutcome.SUCCESS, gradle(args).build().task(":custom:axiomExportClasspath").getOutcome());
        args.remove("-Daxiom.export.tasks=:rates:test,test");
        args.add("-Daxiom.export.tasks=:gone:test");
        assertTrue(gradle(args).buildAndFail().getOutput().contains("names no enabled Gradle Test task: [:gone:test]"));
    }

    /** Gradle keeps one entry per list of tasks, and rewrites it when the init scripts differ. */
    @Test
    void namingAxiomSelectKeepsTheConfigurationCacheOfPlainRuns() throws Exception {
        Files.writeString(tmp.resolve("golden.axb"), "");
        List<String> plain = List.of("-Dorg.gradle.unsafe.isolated-projects=true", "test", ":rates:extraTest");
        List<String> one = new ArrayList<>(selected(0, ":rates\tfixture.PriceListTest#total").getArguments());
        one.add(one.indexOf("test"), ":axiomSelect");
        gradle(plain).build();
        gradle(one).build();
        for (int i = 0; i < 2; i++) for (List<String> args : List.of(plain, one)) {
            String output = gradle(args).build().getOutput();
            assertTrue(output.contains("Reusing configuration cache"), output);
        }
        assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
    }

    /**
     * One project is held back until the tests of another have run. The selection of the whole build comes after
     * them, and has the last word.
     */
    @Test
    void earlySelectionStartsTestsBeforeTheOtherProjectsAreCompiled() throws Exception {
        Files.writeString(tmp.resolve("golden.axb"), "");
        String total = ":rates:test\tfixture.PriceListTest#total";
        Path hold = Files.writeString(tmp.resolve("hold.gradle"), """
                gradle.lifecycle.beforeProject {
                    if (path == ':custom') tasks.named { it == 'compileTestJava' }.configureEach {
                        outputs.upToDateWhen { false }
                        doFirst(new Hold(new File('%s')))
                    }
                }
                class Hold implements Action<Task> {
                    File done
                    Hold(File done) { this.done = done }
                    void execute(Task task) {
                        for (int i = 0; i < 300 && !done.exists(); i++) Thread.sleep(100)
                        if (!done.exists()) throw new GradleException('the tests of rates did not start')
                    }
                }
                """.formatted(project.resolve("rates/build/test-results/test/TEST-fixture.PriceListTest.xml")));
        List<String> args = new ArrayList<>(selected(0, total).getArguments());
        args.addAll(List.of("-Daxiom.select.early=true", "-I", hold.toString(), "--parallel", "--max-workers=4"));
        for (String reuse : List.of("Configuration cache entry stored", "Reusing configuration cache")) {
            selected(0, total);
            BuildResult result = gradle(args).build();
            assertTrue(result.getOutput().contains(reuse), result.getOutput());
            assertEquals(List.of("fixture.PriceListTest#total"), ran("rates"));
            assertEquals(TaskOutcome.SUCCESS, result.task(":axiomSelect").getOutcome());
        }

        // The whole build asks for more than the early selection did, or cannot tell
        selected(0, total);
        String more = total + "\n:rates:test\tfixture.PriceListTest#other\n";
        Files.writeString(tmp.resolve("answer.whole"), more);
        String output = gradle(args).buildAndFail().getOutput();
        assertTrue(output.contains("The early selection of [:rates:test] left out tests"), output);
        selected(0, total);
        Files.writeString(tmp.resolve("exit.whole"), "4\n");
        output = gradle(args).buildAndFail().getOutput();
        // A task that was skipped is as unproven as one that was filtered
        assertTrue(output.contains("The early selection of [:empty:test, :rates:test] left out tests, and there is no"), output);

        // Too much is fine
        selected(0, total, ":rates:test\tfixture.PriceListTest#other");
        Files.writeString(tmp.resolve("answer.whole"), total + "\n");
        gradle(args).build();
        assertEquals(List.of("fixture.PriceListTest#other", "fixture.PriceListTest#total"), ran("rates"));

        // No early selection of a project: it runs in full
        selected(0, total);
        Files.writeString(tmp.resolve("answer.whole"), total + "\n");
        Files.writeString(tmp.resolve("exit.whole"), "0\n");
        Files.writeString(tmp.resolve("exit"), "4\n");
        output = gradle(args).build().getOutput();
        assertTrue(output.contains("No early selection, so all tests of :rates run"), output);
        assertTrue(ran("rates").contains("fixture.PriceListTest#other"), ran("rates").toString());
    }

    // ---- fixture ---------------------------------------------------------------------------

    /** One build that selects and tests. A script stands in for {@code axiomatic}: it answers with these lines. */
    private static GradleRunner selected(int exit, String... lines) throws Exception {
        String text = lines.length == 0 ? "" : String.join("\n", lines) + "\n";
        Path answer = Files.writeString(tmp.resolve("answer"), text);
        Files.writeString(tmp.resolve("exit"), exit + "\n");
        for (String whole : List.of("answer.whole", "exit.whole")) Files.deleteIfExists(tmp.resolve(whole));
        Path command = tmp.resolve("axiomatic");
        Files.writeString(command, """
                #!/bin/sh
                answer='%s'; exit='%s'
                case "$*" in *--partial-manifest*) ;; *)
                  [ -f "$answer.whole" ] && answer="$answer.whole"
                  [ -f "$exit.whole" ] && exit="$exit.whole" ;;
                esac
                while [ $# -gt 0 ]; do
                  case "$1" in --gradle-filter-out | --out) cp "$answer" "$2" ;; esac
                  shift
                done
                [ -f rates/build/classes/java/test/fixture/LateTest.class ] && echo "LateTest was compiled"
                exit $(cat "$exit")
                """.formatted(answer, tmp.resolve("exit")));
        assertTrue(command.toFile().setExecutable(true));
        for (String module : List.of("rates", "custom")) deleteTree(project.resolve(module + "/build/test-results"));
        return gradle(List.of("-I", script("export"), "-I", script("filter"), "-Daxiom.select.golden=" + tmp.resolve("golden.axb"),
                "-Daxiom.manifest=" + tmp.resolve("one/classpaths.tsv"), "-Daxiom.select.command=" + command,
                "-Daxiom.export.tasks=test", "-Dorg.gradle.unsafe.isolated-projects=true", "test", ":rates:extraTest"));
    }

    /** Runs the tasks (space separated, options allowed) with a selection file of these lines. */
    private static GradleRunner filtered(String option, String tasks, String... lines) throws Exception {
        Path selection = Files.writeString(tmp.resolve("selected.tsv"), String.join("\n", lines) + "\n");
        for (String module : List.of("rates", "custom")) deleteTree(project.resolve(module + "/build/test-results"));
        List<String> args = new ArrayList<>(List.of("-I", script("filter"), "-Daxiom.selected.file=" + selection));
        if (!option.isEmpty()) args.add(option);
        args.addAll(List.of(tasks.split(" ")));
        return gradle(args);
    }

    private static GradleRunner export(Path manifest, String... args) throws Exception {
        Files.deleteIfExists(manifest);
        List<String> all = new ArrayList<>(List.of("-I", script("export"), "-Daxiom.manifest=" + manifest));
        all.addAll(List.of(args));
        return gradle(all);
    }

    private static GradleRunner gradle(List<String> args) {
        GradleRunner runner = GradleRunner.create().withProjectDir(project.toFile()).withArguments(args).forwardOutput();
        String home = System.getProperty("axiom.test.gradleHome"); // to try another Gradle by hand
        return home == null ? runner : runner.withGradleInstallation(new File(home));
    }

    private static String script(String name) {
        return Path.of(System.getProperty("axiom.test.initScripts", "../../gradle"))
                .resolve("axiom-" + name + ".init.gradle.kts").toAbsolutePath().normalize().toString();
    }

    private static List<String> ran(String module) throws Exception {
        return ran(module, "test");
    }

    /** {@code class#name} of each test case in the XML reports that was not skipped, sorted. */
    private static List<String> ran(String module, String task) throws Exception {
        Pattern testCase = Pattern.compile("<testcase name=\"([^\"]*)\" classname=\"([^\"]*)\"[^>]*>(\\s*<skipped)?");
        TreeSet<String> ids = new TreeSet<>();
        Path dir = project.resolve(module + "/build/test-results/" + task);
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(f -> f.toString().endsWith(".xml")).toList()) {
                var m = testCase.matcher(Files.readString(f));
                while (m.find()) if (m.group(3) == null) ids.add(m.group(2) + "#" + m.group(1).replace("()", ""));
            }
        }
        return List.copyOf(ids);
    }

    private static List<String> rows(Path manifest) throws Exception {
        return Files.readAllLines(manifest).stream().map(l -> l.split("\t")).map(c -> c[0] + " " + c[1]).sorted().toList();
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    private static void write(String file, String text) throws Exception {
        Path path = project.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    @BeforeAll
    static void createProject() throws Exception {
        project = tmp.resolve("project");
        // The JUnit jars of this test's own class path: the nested builds need no repository
        String classPath = System.getProperty("java.class.path") + File.pathSeparator
                + System.getProperty("axiom.test.vintageEngine", "");
        String jars = Stream.of(classPath.split(File.pathSeparator)).map(File::new)
                .filter(f -> f.getName().matches("(junit|opentest4j|apiguardian|hamcrest).*\\.jar"))
                .map(f -> "'" + f.getAbsolutePath() + "'").distinct().collect(Collectors.joining(", "));
        assertTrue(jars.contains("junit-vintage-engine"), "needs the JUnit jars (the Gradle test task passes them)");
        write("settings.gradle", "include 'rates', 'custom', 'empty'\n");
        String build = """
                plugins { id 'java' }
                dependencies { testImplementation files(%s) }
                def seeded = providers.gradleProperty('seed').present
                tasks.withType(Test).configureEach { systemProperty 'seed', seeded }
                """.formatted(jars);
        write("rates/build.gradle", build + """
                sourceSets { extra { java.srcDir 'src/extra/java' } }
                dependencies { extraImplementation files(configurations.testRuntimeClasspath) }
                test {
                    useJUnitPlatform { excludeTags 'slow' }
                    exclude '**/RateTableTest$*'
                    filter { excludeTestsMatching '*.RateTableTest.excluded' }
                }
                tasks.register('extraTest', Test) {
                    useJUnitPlatform()
                    testClassesDirs = sourceSets.extra.output.classesDirs
                    classpath = sourceSets.extra.runtimeClasspath
                }
                """);
        write("rates/src/extra/java/fixture/ExtraTest.java", """
                package fixture;
                public class ExtraTest { @org.junit.Test public void extra() {} }
                """);
        write("rates/src/test/java/fixture/PriceListTest.java", """
                package fixture;
                import org.junit.Test;
                public class PriceListTest {
                    @Test public void total() {}
                    @Test public void other() {}
                    public static class RowsTest {
                        @Test public void row() {
                            if (Boolean.getBoolean("seed")) throw new AssertionError("seeded-nested-failure");
                        }
                    }
                }
                """);
        write("rates/src/test/java/fixture/RowsParameterizedTest.java", """
                package fixture;
                import org.junit.runners.Parameterized;
                @org.junit.runner.RunWith(Parameterized.class)
                public class RowsParameterizedTest {
                    @Parameterized.Parameters public static Object[] rows() { return new Object[] {1, 2}; }
                    @Parameterized.Parameter public int row;
                    @org.junit.Test public void adds() {}
                    @org.junit.Test public void other() {}
                }
                """);
        write("rates/src/test/java/fixture/IgnoredTest.java", """
                package fixture;
                @org.junit.Ignore public class IgnoredTest { @org.junit.Test public void ignored() {} }
                """);
        write("rates/src/test/java/fixture/AssumedTest.java", """
                package fixture;
                public class AssumedTest {
                    @org.junit.BeforeClass public static void assume() { org.junit.Assume.assumeTrue(false); }
                    @org.junit.Test public void assumed() {}
                }
                """);
        write("rates/src/test/java/fixture/RateTableBase.java", """
                package fixture;
                abstract class RateTableBase { @org.junit.jupiter.api.Test void inherited() {} }
                """);
        write("rates/src/test/java/fixture/RateTableTest.java", """
                package fixture;
                import org.junit.jupiter.api.*;
                class RateTableTest extends RateTableBase {
                    @Test void total() {}
                    @Test void other() {}
                    @Test void excluded() {}
                    @Test @Tag("slow") void slow() {}
                    @Nested class Discounts {
                        @Test void rounds() {}
                        @Nested class Seasonal {
                            @Test void winter() {
                                if (Boolean.getBoolean("seed")) throw new AssertionError("seeded-nested-failure");
                            }
                        }
                    }
                }
                """);
        write("custom/build.gradle", build + "test { useJUnitPlatform() }\n");
        write("custom/src/test/java/fixture/RowEngine.java", ENGINE);
        write("custom/src/test/resources/META-INF/services/org.junit.platform.engine.TestEngine", "fixture.RowEngine\n");
        write("empty/build.gradle", "plugins { id 'java' }\ntest { useJUnitPlatform() }\n");
        write("empty/src/main/java/fixture/PriceList.java", "package fixture;\nclass PriceList {}\n");
    }
}
