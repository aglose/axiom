package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code axiom-export.init.gradle.kts} in a real (nested) Gradle build of a generated project.
 *
 * <p>The miss: a module applied a plugin that registers a bytecode transform for its unit tests (as
 * AGP's {@code transformClassesWith} does, which adds {@code transform<Variant>UnitTestClassesWithAsm}).
 * The Test task's classpath then holds a value mapped from the output of a task that has not run when
 * the configuration cache is stored. The export resolved the classpath at that moment, the
 * resolution threw, and the task got no row: its tests were selected, but `axiom run` ran none of
 * them. Here the {@code fixture.instrumented-tests} plugin builds the same shape without AGP.
 */
class ExportInitScriptTest {

    private static final String PLUGIN = """
            package fixture;

            import java.io.File;
            import java.io.IOException;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.stream.Stream;
            import org.gradle.api.DefaultTask;
            import org.gradle.api.Plugin;
            import org.gradle.api.Project;
            import org.gradle.api.file.ConfigurableFileCollection;
            import org.gradle.api.file.DirectoryProperty;
            import org.gradle.api.file.FileCollection;
            import org.gradle.api.provider.Provider;
            import org.gradle.api.tasks.InputFiles;
            import org.gradle.api.tasks.OutputDirectory;
            import org.gradle.api.tasks.SourceSetContainer;
            import org.gradle.api.tasks.TaskAction;
            import org.gradle.api.tasks.TaskProvider;
            import org.gradle.api.tasks.testing.Test;

            /** Routes the test classes through a task that rewrites them, as a bytecode transform does. */
            public class InstrumentedTestsPlugin implements Plugin<Project> {
                public abstract static class InstrumentClasses extends DefaultTask {
                    @InputFiles public abstract ConfigurableFileCollection getClasses();
                    @OutputDirectory public abstract DirectoryProperty getOutputDir();

                    @TaskAction public void instrument() throws IOException {
                        Path out = getOutputDir().get().getAsFile().toPath();
                        for (File root : getClasses().getFiles()) {
                            if (!root.isDirectory()) continue;
                            try (Stream<Path> files = Files.walk(root.toPath())) {
                                for (Path p : (Iterable<Path>) files::iterator) {
                                    if (!Files.isRegularFile(p)) continue;
                                    Path target = out.resolve(root.toPath().relativize(p).toString());
                                    Files.createDirectories(target.getParent());
                                    Files.copy(p, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                }
                            }
                        }
                    }
                }

                @Override public void apply(Project project) {
                    project.getPluginManager().apply("java");
                    FileCollection testClasses = project.getExtensions().getByType(SourceSetContainer.class)
                            .getByName("test").getOutput().getClassesDirs();
                    TaskProvider<InstrumentClasses> instrument = project.getTasks().register(
                            "instrumentTestClasses", InstrumentClasses.class, t -> {
                                t.getClasses().from(testClasses);
                                t.getOutputDir().set(project.getLayout().getBuildDirectory().dir("instrumented/test"));
                            });
                    // A value MAPPED from the task's output: reading it before the task ran throws
                    Provider<File> instrumented = instrument.flatMap(InstrumentClasses::getOutputDir).map(d -> d.getAsFile());
                    project.getTasks().named("test", Test.class, test -> {
                        FileCollection rest = test.getClasspath().minus(testClasses);
                        test.setClasspath(project.files(instrumented).plus(rest));
                        test.setTestClassesDirs(project.files(instrumented));
                    });
                }
            }
            """;

    private static final String TEST_CLASS = """
            package fixture.app;

            public class ThingTest {
                public void works() {}
            }
            """;

    @Test
    void declaredInputsAreReadAgainWhenTheConfigurationCacheIsReused(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, false);
        Path data = Files.createDirectories(project.resolve("plain/data")).resolve("rates.csv");
        Path build = project.resolve("plain/build.gradle");
        Files.writeString(build, "\ntest { inputs.dir('data'); inputs.property('region', providers.gradleProperty('region')) }\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path manifest = temp.resolve("inputs.tsv");
        Files.writeString(data, "first");
        export(project, manifest, "--configuration-cache", "-Pregion=north").build();
        var before = launch(rows(manifest).get(":plain|test"), "declaredInputs");
        assertEquals(1, before.size());
        Files.writeString(data, "other");
        BuildResult again = export(project, manifest, "--configuration-cache", "-Pregion=north").build();
        assertTrue(again.getOutput().contains("Reusing configuration cache"), again.getOutput());
        var changed = launch(rows(manifest).get(":plain|test"), "declaredInputs");
        assertFalse(before.equals(changed));
        export(project, manifest, "--configuration-cache", "-Pregion=south").build();
        assertFalse(changed.equals(launch(rows(manifest).get(":plain|test"), "declaredInputs")));
        assertFalse(Files.readString(manifest).contains("south"));
    }

    @Test
    void unsupportedInputValuesCannotFreezeInTheConfigurationCache(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, false);
        Files.writeString(project.resolve("plain/build.gradle"),
                "\ntest { inputs.property('customRules', [region: new java.util.concurrent.atomic.AtomicReference('west')]) }\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path manifest = temp.resolve("inputs.tsv");
        export(project, manifest, "--configuration-cache").build();
        var before = launch(rows(manifest).get(":plain|test"), "declaredInputs");
        BuildResult again = export(project, manifest, "--configuration-cache").build();
        assertTrue(again.getOutput().contains("Reusing configuration cache"), again.getOutput());
        assertFalse(before.equals(launch(rows(manifest).get(":plain|test"), "declaredInputs")));
        // It names the property, because these tests now run for every change
        assertTrue(again.getOutput().contains("input property 'customRules' (java.util.concurrent.atomic.AtomicReference) of 1 test task(s)"),
                again.getOutput());
    }

    /** What a plugin adds to a Test task, as Develocity's does, must not look like a change in every export. */
    @Test
    void collectionsAndNestedInputsChangeOnlyWithTheirValuesOrTheirCode(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, false);
        Path build = project.resolve("plain/build.gradle");
        String inputs = """

                class RegionArguments implements org.gradle.process.CommandLineArgumentProvider {
                    @Input List<String> regions
                    @Input Set<String> requirements = Set.of('a', 'b', 'c')
                    @Override Iterable<String> asArguments() { return [] }
                }
                test {
                    jvmArgumentProviders.add(new RegionArguments(regions: ['north', 'south']))
                    inputs.property('rates', [low: [1, 2], high: null])
                    inputs.property('order', ['x', 'y'] as LinkedHashSet)
                }
                """;
        String original = Files.readString(build);
        Files.writeString(build, original + inputs);
        Path manifest = temp.resolve("inputs.tsv");
        BuildResult first = export(project, manifest).build();
        assertFalse(first.getOutput().contains("cannot read the input property"), first.getOutput());
        var before = launch(rows(manifest).get(":plain|test"), "declaredInputs");
        assertEquals(1, before.size());
        export(project, manifest, "--configuration-cache").build();
        assertEquals(before, launch(rows(manifest).get(":plain|test"), "declaredInputs"));
        for (String[] edit : new String[][] {
            {"'north', 'south'", "'south', 'north'"}, {"[1, 2]", "[1, 3]"}, {"high: null", "high: 'null'"}, {"high: null", "top: null"},
            {"['x', 'y'] as Linked", "['y', 'x'] as Linked"}, {"'a', 'b', 'c'", "'a', 'b', 'd'"}, {"[1, 2]", "['1', '2']"},
            {"return []", "return System.getenv('NO_SUCH_VARIABLE') ? ['-Dx=1'] : []"}}) {
            assertTrue(inputs.contains(edit[0]), edit[0]);
            Files.writeString(build, original + inputs.replace(edit[0], edit[1]));
            export(project, manifest).build();
            assertFalse(before.equals(launch(rows(manifest).get(":plain|test"), "declaredInputs")), edit[1]);
        }
    }

    private static Path initScript;

    @BeforeAll
    static void locateInitScript() {
        String dir = System.getProperty("axiom.test.initScripts");
        Path base = dir != null ? Path.of(dir) : Path.of("../../gradle").toAbsolutePath().normalize();
        initScript = base.resolve("axiom-export.init.gradle.kts");
        assertTrue(Files.isRegularFile(initScript), "no init script at " + initScript);
    }

    @Test
    void aTestTaskWhoseClasspathHoldsAMappedTaskOutputGetsItsRowWithAndWithoutTheConfigurationCache(@TempDir Path temp)
            throws Exception {
        Path project = fixture(temp, false);

        for (String mode : List.of("--configuration-cache", "--no-configuration-cache")) {
            Path manifest = temp.resolve("classpaths" + mode + ".tsv");
            BuildResult r = export(project, manifest, mode).build();
            assertFalse(r.getOutput().contains("[axiom]"), r.getOutput());

            Map<String, String[]> rows = rows(manifest);
            assertEquals(List.of(":instrumented|test", ":plain|integrationTest", ":plain|test"), rows.keySet().stream().sorted().toList(), mode);

            // The row names the rewritten classes, as the Test task runs them, and they exist:
            // axiomPrepareTests built them before the classpath was read
            Path instrumented = project.resolve("instrumented/build/instrumented/test").toRealPath();
            String[] row = rows.get(":instrumented|test");
            List<String> classpath = List.of(row[3].split(File.pathSeparator));
            assertTrue(classpath.stream().anyMatch(e -> Path.of(e).equals(instrumented)), String.join("\n", classpath));
            assertFalse(classpath.stream().anyMatch(e -> e.endsWith("classes/java/test")), String.join("\n", classpath));
            assertTrue(Files.isRegularFile(instrumented.resolve("fixture/app/ThingTest.class")));
            assertEquals(List.of(instrumented.toString()), launch(row, "testClassesDir"), mode);
            assertEquals(List.of(project.resolve("instrumented").toRealPath().toString()), launch(row, "workingDir"), mode);
            assertEquals(1, launch(row, "testFramework").size(), mode);
            Path release = Path.of(launch(row, "javaExecutable").get(0)).getParent().getParent().resolve("release");
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(release));
            assertEquals(List.of(java.util.HexFormat.of().formatHex(hash, 0, 16)), launch(row, "javaRelease"), mode);

            String[] plain = rows.get(":plain|test");
            assertEquals(List.of(project.resolve("plain/build/classes/java/test").toRealPath().toString()),
                    launch(plain, "testClassesDir"), mode);
            // Gradle runs only the class files the task's patterns let through, and so does axiom
            assertEquals(List.of("**/screenshot/**", "ui/*.class"), launch(plain, "exclude"), mode);
            assertEquals(List.of("*.SlowTest"), launch(plain, "filterExclude"), mode);
            List<String> envHash = launch(plain, "envOverridesHash");
            assertEquals(1, envHash.size(), mode);
            assertEquals(32, envHash.get(0).length(), mode);
            String plainManifestText = Files.readString(manifest);
            assertFalse(plainManifestText.contains("AXIOM_SECRET_TOKEN"), "must never leak env var names");
            assertFalse(plainManifestText.contains("super-secret-value"), "must never leak env var values");
            // Verified sidecar carries the task override with matching digest and owner-only 0600 permissions
            Path envSidecar = Path.of(manifest.toString() + ".env");
            assertEquals("rw-------",
                    java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(envSidecar)),
                    mode);
            var parsed = dev.axiom.runner.AxiomRunner.readManifest(manifest).get(":plain:test");
            assertFalse(parsed.envOverrides().missing(), mode);
            assertEquals("super-secret-value", parsed.envOverrides().set().get("AXIOM_SECRET_TOKEN"), mode);
            assertEquals(List.of(), launch(row, "exclude"), mode);
            // The other test task of :plain, with its own patterns
            assertEquals(List.of("integrationTest"), launch(plain, "otherTask"), mode);
            assertEquals(List.of("integrationTest:ui/**"), launch(plain, "otherExclude"), mode);
        }

        // A build that reuses the stored configuration writes the same rows
        Path first = temp.resolve("reuse-1.tsv");
        Path second = temp.resolve("reuse-2.tsv");
        export(project, first, "--configuration-cache").build();
        Files.move(first, second);
        BuildResult reused = export(project, first, "--configuration-cache").build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache"), reused.getOutput());
        assertEquals(sortedLines(second), sortedLines(first));
    }

    /**
     * Gradle 8 runs such a build with the launcher of its own installation. Without a launcher `axiom run` failed
     * every parameterized test of the task and ran no @BeforeAll.
     */
    @Test
    void aJUnitPlatformTaskWithoutALauncherGetsGradlesOwn(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, false);
        String jars = java.util.Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(e -> e.matches(".*/(junit-jupiter|junit-platform|opentest4j|apiguardian)[^/]*\\.jar"))
                .map(e -> "'" + e + "'").collect(java.util.stream.Collectors.joining(", "));
        assertTrue(jars.contains("junit-platform-launcher"), jars);
        Files.writeString(project.resolve("settings.gradle"), "include 'named', 'unnamed'\n", java.nio.file.StandardOpenOption.APPEND);
        for (String name : List.of("named", "unnamed")) {
            write(project.resolve(name + "/build.gradle"), "plugins { id 'java' }\ntest { useJUnitPlatform() }\n"
                    + "dependencies { testImplementation files([" + jars + "]"
                    + (name.equals("named") ? "" : ".findAll { !it.contains('platform-launcher') }") + ") }\n");
            write(project.resolve(name + "/src/test/java/fixture/app/ThingTest.java"), TEST_CLASS);
        }
        Path manifest = temp.resolve("launchers.tsv");
        export(project, manifest, "--configuration-cache").build();
        for (String name : List.of("named", "unnamed", "plain")) {
            String[] classpath = rows(manifest).get(":" + name + "|test")[3].split(File.pathSeparator);
            List<String> launchers = java.util.Arrays.stream(classpath).filter(e -> e.contains("junit-platform-launcher")).toList();
            assertEquals(name.equals("plain") ? 0 : 1, launchers.size(), name + launchers);
            if (name.equals("unnamed")) {
                assertTrue(launchers.get(0).contains("/lib/plugins/") && launchers.get(0).equals(classpath[classpath.length - 1]),
                        launchers.toString());
            }
        }
    }

    @Test
    void platformEnginesReflectTheCurrentClasspathOnCacheReuse(@TempDir Path temp) throws Exception {
        Path project = temp.resolve("project");
        write(project.resolve("settings.gradle"), "rootProject.name = 'fixture'\n");
        write(project.resolve("build.gradle"), """
                plugins { id 'java' }
                test {
                    useJUnitPlatform()
                    classpath += files('engines.jar', 'providers.JAR')
                }
                """);
        write(project.resolve("src/test/java/fixture/app/ThingTest.java"), TEST_CLASS);
        String service = "META-INF/services/org.junit.platform.engine.TestEngine";
        // A directory can have a .jar suffix. The same engine can occur in both entries.
        Path descriptor = project.resolve("engines.jar").resolve(service);
        String spock = "org.spockframework.runtime.SpockEngine";
        String kotest = "io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine";
        write(descriptor, spock + " # duplicate\n" + kotest + "\n");
        try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(project.resolve("providers.JAR")))) {
            jar.putNextEntry(new java.util.jar.JarEntry(service));
            jar.write(spock.getBytes(StandardCharsets.UTF_8));
        }
        Path manifest = temp.resolve("engines.tsv");
        String[] args = {"--configuration-cache", "-Daxiom.export.tasks=:test"};
        export(project, manifest, args).build();
        assertEquals(List.of("kotest", "spock"), launch(rows(manifest).get(":|test"), "classEngine"));

        write(descriptor, "# only the jar supplies an engine now\n");
        BuildResult reused = export(project, manifest, args).build();
        assertTrue(reused.getOutput().contains("Reusing configuration cache"), reused.getOutput());
        assertEquals(List.of("spock"), launch(rows(manifest).get(":|test"), "classEngine"));

        write(descriptor, "fixture.UnknownEngine\n");
        BuildResult refused = export(project, manifest, args).buildAndFail();
        assertTrue(refused.getOutput().contains("uses the test engines [fixture.UnknownEngine]"), refused.getOutput());
    }

    @Test
    void aClasspathThatCannotBeResolvedFailsTheExportUnlessItIsAllowed(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, true);
        Path manifest = temp.resolve("classpaths.tsv");

        BuildResult failed = export(project, manifest, "--no-configuration-cache").buildAndFail();
        assertTrue(failed.getOutput().contains("axiomExportClasspath could not resolve 1 test task(s)"), failed.getOutput());
        assertTrue(failed.getOutput().contains(":broken:test: classpath: "), failed.getOutput());
        assertTrue(failed.getOutput().contains("the classpath of this fixture cannot be resolved"), failed.getOutput());

        Files.deleteIfExists(manifest);
        BuildResult allowed = export(project, manifest, "--no-configuration-cache", "-Daxiom.export.allowUnresolved=true")
                .build();
        assertTrue(allowed.getOutput().contains("WARNING: axiomExportClasspath left 1 test task(s) out of the manifest"),
                allowed.getOutput());
        assertTrue(allowed.getOutput().contains(":broken:test"), allowed.getOutput());
        // The other tasks still get their rows
        assertEquals(List.of(":instrumented|test", ":plain|integrationTest", ":plain|test"), rows(manifest).keySet().stream().sorted().toList());
    }

    @Test
    void anAndroidProjectExportsOnlyTheDebugUnitTestsUnlessOthersAreNamed(@TempDir Path temp) throws Exception {
        Path project = fixture(temp, false);
        Files.writeString(project.resolve("settings.gradle"), "include 'app', 'lib'\n", java.nio.file.StandardOpenOption.APPEND);
        // The task names of AGP: a flavor (free, freeTrial) and a build type. freeTrial has no debug variant.
        write(project.resolve("app/build.gradle"), """
                plugins { id 'com.android.base' }
                for (n in ['testFreeDebugUnitTest', 'testFreeReleaseUnitTest', 'testFreeStagingUnitTest',
                           'testFreeTrialReleaseUnitTest', 'integrationTest']) {
                    tasks.register(n, Test) {
                        testClassesDirs = sourceSets.test.output.classesDirs
                        classpath = sourceSets.test.runtimeClasspath
                    }
                }
                """);
        write(project.resolve("lib/build.gradle"), """
                plugins { id 'com.android.base' }
                for (n in ['testDebugUnitTest', 'testReleaseUnitTest']) {
                    tasks.register(n, Test) {
                        testClassesDirs = sourceSets.test.output.classesDirs
                        classpath = sourceSets.test.runtimeClasspath
                    }
                }
                """);
        Path manifest = temp.resolve("classpaths.tsv");
        String isolated = "-Dorg.gradle.unsafe.isolated-projects=true";

        BuildResult r = export(project, manifest, isolated).build();
        assertEquals(List.of(":app|integrationTest", ":app|test", ":app|testFreeDebugUnitTest", ":app|testFreeTrialReleaseUnitTest",
                        ":lib|test", ":lib|testDebugUnitTest"),
                rows(manifest).keySet().stream().filter(k -> k.matches(":(app|lib).*")).sorted().toList());
        List<String> notes = r.getOutput().lines().filter(l -> l.contains("[axiom]")).toList();
        assertEquals(1, notes.size(), notes.toString());
        assertTrue(notes.get(0).contains("testFreeReleaseUnitTest, testFreeStagingUnitTest, testReleaseUnitTest in 2 project(s)"),
                notes.get(0));

        Files.delete(manifest);
        export(project, manifest, isolated, "-Daxiom.export.tasks=testReleaseUnitTest").build();
        assertEquals(List.of(":lib|testReleaseUnitTest"), List.copyOf(rows(manifest).keySet()));
    }

    // ---- fixture ---------------------------------------------------------------------------

    private static GradleRunner export(Path project, Path manifest, String... args) {
        List<String> all = new ArrayList<>(List.of(
                "-I", initScript.toString(), "-Daxiom.manifest=" + manifest, "axiomExportClasspath", "--stacktrace"));
        all.addAll(List.of(args));
        return GradleRunner.create().withProjectDir(project.toFile()).withArguments(all).forwardOutput();
    }

    private static Path fixture(Path temp, boolean withBrokenModule) throws Exception {
        Path root = Files.createDirectories(temp.resolve("project"));
        write(root.resolve("settings.gradle"), "rootProject.name = 'fixture'\ninclude ':plain', ':instrumented'"
                + (withBrokenModule ? ", ':broken'" : "") + "\n");
        write(root.resolve("buildSrc/build.gradle"), """
                plugins { id 'java-gradle-plugin' }
                gradlePlugin {
                    plugins {
                        instrumentedTests {
                            id = 'fixture.instrumented-tests'
                            implementationClass = 'fixture.InstrumentedTestsPlugin'
                        }
                        androidBase {
                            id = 'com.android.base'
                            implementationClass = 'fixture.AndroidBasePlugin'
                        }
                    }
                }
                """);
        write(root.resolve("buildSrc/src/main/java/fixture/InstrumentedTestsPlugin.java"), PLUGIN);
        // What the exporter asks of the Android plugin
        write(root.resolve("buildSrc/src/main/java/fixture/AndroidBasePlugin.java"), """
                package fixture;
                import org.gradle.api.*;
                public class AndroidBasePlugin implements Plugin<Project> {
                    public interface BuildType extends Named {}
                    public interface Android { NamedDomainObjectContainer<BuildType> getBuildTypes(); }
                    @Override public void apply(Project project) {
                        project.getPluginManager().apply("java");
                        Android android = project.getExtensions().create("android", Android.class);
                        for (String type : new String[] {"debug", "release", "staging"}) android.getBuildTypes().create(type);
                    }
                }
                """);
        write(root.resolve("plain/build.gradle"), """
                plugins { id 'java' }
                tasks.named('test') {
                    exclude 'ui/*.class'
                    exclude '**/screenshot/**'
                    filter { excludeTestsMatching '*.SlowTest' }
                    environment 'AXIOM_SECRET_TOKEN', 'super-secret-value'
                }
                tasks.register('integrationTest', Test) {
                    testClassesDirs = sourceSets.test.output.classesDirs
                    classpath = sourceSets.test.runtimeClasspath
                    exclude 'ui/**'
                }
                """);
        write(root.resolve("plain/src/test/java/fixture/app/ThingTest.java"), TEST_CLASS);
        write(root.resolve("instrumented/build.gradle"), "plugins { id 'fixture.instrumented-tests' }\n");
        write(root.resolve("instrumented/src/test/java/fixture/app/ThingTest.java"), TEST_CLASS);
        if (withBrokenModule) {
            write(root.resolve("broken/build.gradle"), """
                    plugins { id 'java' }
                    // Its task dependencies are known (compileTestJava), but its files cannot be read
                    def unreadable = tasks.named('compileTestJava').map {
                        throw new IllegalStateException('the classpath of this fixture cannot be resolved')
                    }
                    tasks.named('test') { classpath = files(unreadable) }
                    """);
        }
        return root;
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /** The manifest's rows by "module|task". */
    private static Map<String, String[]> rows(Path manifest) throws Exception {
        Map<String, String[]> rows = new LinkedHashMap<>();
        for (String line : Files.readAllLines(manifest)) {
            if (line.isBlank()) continue;
            String[] cols = line.split("\t", -1);
            assertEquals(7, cols.length, line);
            rows.put(cols[0] + "|" + cols[1], cols);
        }
        return rows;
    }

    private static List<String> launch(String[] row, String key) {
        String text = new String(Base64.getDecoder().decode(row[6]), StandardCharsets.UTF_8);
        List<String> values = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.startsWith(key + "=")) values.add(line.substring(key.length() + 1));
        }
        return values;
    }

    private static List<String> sortedLines(Path file) throws Exception {
        return Files.readAllLines(file).stream().sorted().toList();
    }
}
