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

    /**
     * One build, captured once: a module whose tests look at files, a directory and a proxy that a
     * downloaded library makes, one under the Vintage engine, and one that runs in parallel.
     */
    @Test
    void aCaptureSealsEveryTestAndEachChangeSelectsTheTestsThatSawIt() throws Exception {
        Path m2 = tmp.resolve("m2");
        Path framework = library(m2.resolve("org/robolectric/android-all/14/android-all-14.jar"), "android.content.Context", """
                package android.content;
                import java.io.File;
                public class Context {
                    public static int packages() {
                        Runnable r = (Runnable) java.lang.reflect.Proxy.newProxyInstance(Context.class.getClassLoader(),
                                new Class<?>[] {Runnable.class}, (p, m, a) -> null);
                        r.run();
                        new File("build/generated").listFiles();
                        return new File("/apex").exists() ? new File("/apex").listFiles().length : 0;
                    }
                }
                """);
        Path client = library(m2.resolve("com/example/client/1/client-1.jar"), "client.Client", """
                package client;
                import java.lang.annotation.*;
                public class Client {
                    @Retention(RetentionPolicy.RUNTIME) public @interface Get { String value(); }
                    @SuppressWarnings("unchecked") public static <T> T create(Class<T> api) {
                        return (T) java.lang.reflect.Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api},
                                (p, m, a) -> m.getAnnotation(Get.class).value());
                    }
                }
                """);
        Path root = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(root.resolve("settings.gradle"), "include 'app', 'old', 'par'\n");
        String jupiter = jars("jupiter", "junit-platform", "opentest4j", "apiguardian");
        String junit4 = jars("junit-4", "hamcrest");
        Path app = module(root, "app", jupiter + ", '" + framework + "', '" + client + "'", "useJUnitPlatform()");
        module(root, "old", jars("junit-platform", "opentest4j", "apiguardian") + ", " + junit4 + ", '"
                + System.getProperty("axiom.test.vintageEngine") + "'", "useJUnitPlatform()");
        module(root, "par", jupiter, "useJUnitPlatform()\n"
                + "systemProperty 'junit.jupiter.execution.parallel.enabled', 'true'\n"
                + "systemProperty 'junit.jupiter.execution.parallel.mode.default', 'concurrent'\n");
        Files.writeString(Files.createDirectories(app.resolve("config")).resolve("rates.txt"), "1");
        Files.createDirectories(app.resolve("build/generated"));
        String api = "package app; public interface Api { @client.Client.Get(\"/rates\") String rates(); }\n";
        source(root, "app", "Api", api);
        source(root, "app", "ScratchTest", """
                package app;
                import java.nio.file.*;
                class ScratchTest {
                    @org.junit.jupiter.api.io.TempDir Path dir;
                    @org.junit.jupiter.api.Test void t() throws Exception {
                        Path f = Files.writeString(dir.resolve("a"), "x");
                        if (!Files.exists(f) || !Files.readString(f).equals("x") || f.toFile().length() != 1
                                || dir.toFile().listFiles().length != 1) throw new AssertionError();
                    }
                }
                """);
        source(root, "app", "ConfigTest", """
                package app;
                import java.nio.file.*;
                class ConfigTest {
                    @org.junit.jupiter.api.Test void t() throws Exception {
                        if (Files.exists(Path.of("config/rates.txt"))) Files.readString(Path.of("./config/rates.txt"));
                    }
                }
                """);
        source(root, "app", "ListingTest", """
                package app;
                class ListingTest {
                    @org.junit.jupiter.api.Test void t() { new java.io.File("config").listFiles(java.io.File::isFile); }
                }
                """);
        source(root, "app", "ClientTest", """
                package app;
                class ClientTest {
                    @org.junit.jupiter.api.Test void t() {
                        if (client.Client.create(Api.class).rates().isEmpty()) throw new AssertionError();
                    }
                }
                """);
        source(root, "app", "FrameworkTest", """
                package app;
                class FrameworkTest { @org.junit.jupiter.api.Test void t() { android.content.Context.packages(); } }
                """);
        // The recorder skips both classes because of their names
        String log = "package org.slf4j; public class RateLog { public static String level() { return \"info\"; } }\n";
        String table = "package app; class RateTable { static class Subclass { int rate() { return 1; } } }\n";
        source(root, "app", "RateLog", log);
        source(root, "app", "RateTable", table);
        source(root, "app", "LogTest", """
                package app;
                class LogTest {
                    @org.junit.jupiter.api.Test void t() {
                        if (!org.slf4j.RateLog.level().equals("info") || new RateTable.Subclass().rate() != 1) throw new AssertionError();
                    }
                }
                """);
        source(root, "old", "PriceTest", """
                package app;
                import org.junit.runners.Parameterized;
                @org.junit.runner.RunWith(Parameterized.class)
                public class PriceTest {
                    @Parameterized.Parameters(name = "{0}") public static Object[] names() { return new Object[] {"a", "b"}; }
                    public PriceTest(String name) { }
                    @org.junit.Test public void t() { }
                }
                """);
        source(root, "par", "TogetherTest", """
                package app;
                import java.util.concurrent.*;
                class TogetherTest {
                    static final CyclicBarrier ALL = new CyclicBarrier(2);
                    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
                    void t(int i) throws Exception { ALL.await(60, TimeUnit.SECONDS); }
                }
                """);

        Path manifest = tmp.resolve("classpaths.tsv");
        List<String> witnesses = capture(root, "-I", initScript("axiom-export.init.gradle.kts").toString(),
                "-Dmaven.repo.local=" + m2, "-Daxiom.classesPerJvm=1", "-Daxiom.manifest=" + manifest, "axiomExportClasspath");

        // One record per invocation, whoever reported it, and one per invocation that overlapped another
        List<String> ids = witnesses.stream().map(l -> l.substring(9, l.indexOf('"', 9))).sorted().toList();
        assertEquals(List.of("app.ClientTest#t", "app.ConfigTest#t", "app.FrameworkTest#t", "app.ListingTest#t", "app.LogTest#t",
                "app.PriceTest#t[a]", "app.PriceTest#t[b]", "app.ScratchTest#t", "app.TogetherTest#t", "app.TogetherTest#t"), ids);

        Path golden = tmp.resolve("golden.axg");
        Path unsealed = tmp.resolve("unsealed.tsv");
        dev.axiom.cli.AxiomMain.runSnapshot(root, tmp.resolve("witness"), golden, null, unsealed, true, manifest);
        for (String line : Files.readAllLines(unsealed)) {
            assertTrue(line.startsWith("app.TogetherTest#t") || line.startsWith("#") || !line.contains("app."), line);
        }
        var rows = dev.axiom.runner.AxiomRunner.readManifest(manifest);
        assertEquals(Set.of("app.TogetherTest#t"), selected(root, golden, rows));

        Path rates = app.resolve("config/rates.txt");
        Files.writeString(rates, "2");
        assertEquals(Set.of("app.TogetherTest#t", "app.ConfigTest#t"), selected(root, golden, rows));
        Files.writeString(rates, "1");
        Files.writeString(app.resolve("config/more.txt"), "");
        assertEquals(Set.of("app.TogetherTest#t", "app.ListingTest#t"), selected(root, golden, rows));
        Files.delete(app.resolve("config/more.txt"));
        // Restore Gradle's original bytes between independent edits. Compiling the same
        // source with javac defaults can change debug attributes in unobserved classes.
        Path classes = app.resolve("build/classes/java/test");
        Path rateLog = classes.resolve("org/slf4j/RateLog.class");
        Path rateTable = classes.resolve("app/RateTable.class");
        Path subclass = classes.resolve("app/RateTable$Subclass.class");
        byte[] originalLog = Files.readAllBytes(rateLog);
        byte[] originalTable = Files.readAllBytes(rateTable);
        byte[] originalSubclass = Files.readAllBytes(subclass);
        recompile(app, client, "RateLog", log.replace("info", "warn"));
        assertEquals(Set.copyOf(ids), selected(root, golden, rows));
        Files.write(rateLog, originalLog);
        recompile(app, client, "RateTable", table.replace("return 1", "return 2"));
        assertEquals(Set.copyOf(ids), selected(root, golden, rows));
        Files.write(rateTable, originalTable);
        Files.write(subclass, originalSubclass);
        recompile(app, client, "Api", api.replace("/rates", "/prices"));
        assertEquals(Set.of("app.TogetherTest#t", "app.ClientTest#t"), selected(root, golden, rows));
    }

    /** A class that no test JVM loaded cannot change a result. One that was loaded for another reason than a test still can. */
    @Test
    void anEditedClassThatNoJvmLoadedSelectsNothing() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(root.resolve("settings.gradle"), "include 'app'\n");
        Path app = module(root, "app", jars("jupiter", "junit-platform", "opentest4j", "apiguardian"), "useJUnitPlatform()");
        java.util.Map<String, String> tables = new java.util.TreeMap<>();
        for (String name : List.of("UnusedTable", "ClosingTable", "NamedTable", "ReadTable", "RateTable")) {
            tables.put(name, "package app; public class " + name + " { public static int rate() { return 1; } }\n");
            source(root, "app", name, tables.get(name));
        }
        String off = """
                package app;
                @org.junit.jupiter.api.Disabled class OffTest { @org.junit.jupiter.api.Test void t() { UnusedTable.rate(); } }
                """;
        source(root, "app", "OffTest", off);
        source(root, "app", "PriceTest", """
                package app;
                class PriceTest {
                    @org.junit.jupiter.api.Test void t() { if (RateTable.rate() < 1) throw new AssertionError(); }
                    @org.junit.jupiter.api.AfterAll static void close() { ClosingTable.rate(); }
                }
                """);
        source(root, "app", "NameTest", """
                package app;
                class NameTest {
                    @org.junit.jupiter.api.Test void t() throws Exception {
                        Class.forName("app.NamedTable", false, getClass().getClassLoader());
                    }
                }
                """);
        source(root, "app", "ReadTest", """
                package app;
                class ReadTest {
                    @org.junit.jupiter.api.Test void t() throws Exception {
                        try (var in = getClass().getResourceAsStream("ReadTable.class")) { in.readAllBytes(); }
                    }
                }
                """);
        Path manifest = tmp.resolve("classpaths.tsv");
        List<String> witnesses = capture(root, "-I", initScript("axiom-export.init.gradle.kts").toString(),
                "-Daxiom.classesPerJvm=1", "-Daxiom.manifest=" + manifest, "axiomExportClasspath");
        Set<String> all = Set.of("app.NameTest#t", "app.PriceTest#t", "app.ReadTest#t");
        assertEquals(all.size(), witnesses.size());
        var rows = dev.axiom.runner.AxiomRunner.readManifest(manifest);
        Path golden = tmp.resolve("golden.axg");
        dev.axiom.cli.AxiomMain.runSnapshot(root, tmp.resolve("witness"), golden, null, null, true, manifest);
        Set<String> always = selected(root, golden, rows); // at most the test that reads a class file
        assertTrue(Set.of("app.ReadTest#t").containsAll(always), always.toString());

        assertEquals(always, afterEdit(root, app, golden, rows, "UnusedTable", tables.get("UnusedTable")));
        assertEquals(with(always, "app.PriceTest#t"), afterEdit(root, app, golden, rows, "RateTable", tables.get("RateTable")));
        assertTrue(afterEdit(root, app, golden, rows, "ReadTable", tables.get("ReadTable")).contains("app.ReadTest#t"));
        // Loaded for a test that it cannot break, or after the last one
        assertTrue(afterEdit(root, app, golden, rows, "NamedTable",
                "package app; public class NamedTable { }").contains("app.NameTest#t"));
        assertEquals(all, afterEdit(root, app, golden, rows, "ClosingTable", tables.get("ClosingTable")));

        // A JVM that was killed, and a list that was lost, leave no proof
        Path list;
        try (Stream<Path> files = Files.list(tmp.resolve("witness"))) {
            list = files.filter(f -> f.toString().endsWith(".loads")).findFirst().orElseThrow();
        }
        List<String> lines = Files.readAllLines(list);
        assertTrue(lines.stream().filter(l -> l.startsWith("E")).count() >= all.size(), lines.toString());
        String end = lines.stream().filter(l -> l.startsWith("E")).findFirst().orElseThrow();
        String cls = lines.stream().filter(l -> l.startsWith("C")).findFirst().orElseThrow();
        // Gradle started one of the JVMs for a helper class alone: take one that ran a test
        String jvm = witnesses.get(0).replaceAll(".*\"jvm\":\"([^\"]+)\".*", "$1");
        for (List<String> broken : List.of(
                lines.stream().filter(l -> !l.equals(end)).toList(),
                lines.stream().filter(l -> !l.equals(cls)).toList(),
                lines.stream().filter(l -> !l.contains(jvm)).toList(),
                List.<String>of())) {
            if (broken.isEmpty()) Files.delete(list);
            else Files.write(list, broken);
            dev.axiom.cli.AxiomMain.runSnapshot(root, tmp.resolve("witness"), golden, null, null, true, manifest);
            assertEquals(all, afterEdit(root, app, golden, rows, "UnusedTable", tables.get("UnusedTable")));
        }
    }

    private static Set<String> with(Set<String> set, String more) {
        Set<String> out = new HashSet<>(set);
        out.add(more);
        return out;
    }

    /** What an edit of one class selects. Puts the compiled class back. */
    private Set<String> afterEdit(Path root, Path module, Path golden,
            java.util.Map<String, dev.axiom.runner.AxiomRunner.ModuleClasspath> rows, String name, String text) throws Exception {
        Path compiled = module.resolve("build/classes/java/test/app/" + name + ".class");
        byte[] before = Files.readAllBytes(compiled);
        recompile(module, module, name, text.replace("return 1", "return 2"));
        assertFalse(java.util.Arrays.equals(before, Files.readAllBytes(compiled)));
        try {
            return selected(root, golden, rows);
        } finally {
            Files.write(compiled, before);
        }
    }

    private void recompile(Path module, Path classpath, String name, String text) throws Exception {
        Path source = Files.writeString(Files.createDirectories(tmp.resolve("changed")).resolve(name + ".java"), text);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath.toString(),
                "-d", module.resolve("build/classes/java/test").toString(), source.toString()));
    }

    private static Set<String> selected(Path root, Path golden, java.util.Map<String, dev.axiom.runner.AxiomRunner.ModuleClasspath> rows)
            throws Exception {
        return Set.copyOf(dev.axiom.cli.AxiomMain.computeSelection(root, golden, null, rows).toRun());
    }

    private static void source(Path root, String module, String name, String text) throws Exception {
        Files.writeString(Files.createDirectories(root.resolve(module + "/src/test/java/app")).resolve(name + ".java"), text);
    }

    private static Path module(Path root, String name, String jars, String testConfig) throws Exception {
        Path dir = Files.createDirectories(root.resolve(name));
        Files.writeString(dir.resolve("build.gradle"), """
                plugins { id 'java' }
                dependencies { testImplementation files(%s) }
                tasks.named('test', Test) {
                %s
                }
                """.formatted(jars, testConfig));
        return dir;
    }

    /** The jars of this JVM's class path whose file name starts with one of {@code names}, as arguments of files(). */
    private static String jars(String... names) {
        return Stream.of(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                .filter(p -> Stream.of(names).anyMatch(n -> Path.of(p).getFileName().toString().contains(n) && p.endsWith(".jar")))
                .map(p -> "'" + p + "'").collect(java.util.stream.Collectors.joining(", "));
    }

    private Path library(Path jar, String type, String text) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("library-" + type));
        String name = type.substring(type.lastIndexOf('.') + 1) + ".java";
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17",
                "-d", dir.toString(), Files.writeString(tmp.resolve(name), text).toString()));
        Files.createDirectories(jar.getParent());
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar)); Stream<Path> files = Files.walk(dir)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new java.util.zip.ZipEntry(dir.relativize(f).toString()));
                Files.copy(f, out);
            }
        }
        return jar;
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
