package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * A test that looked for a resource and did not find it is skipped until the resource appears, in whatever
 * entry of its task's classpath, and always runs where that could go unseen.
 */
class AbsentResourceTest {

    private static final String TEST_ID = "com.demo.PriceListTest#reads";
    private static final String NAME = "config/prices.json";

    @TempDir
    Path temp;

    private Path repo;
    private Path library;
    private Path moduleJar;
    /** The classpath of {@code :app:test}, as the manifest has it. */
    private final List<Path> classpath = new ArrayList<>();
    /** What the JVM was started with besides that. */
    private List<String> options = new ArrayList<>(List.of("-Dfile.encoding", "-Xmx512m", "-ea"));
    /** The JVM arguments that the manifest has. */
    private final List<String> taskArgs = new ArrayList<>();

    @BeforeEach
    void project() throws Exception {
        repo = Files.createDirectories(temp.resolve("repo")).toRealPath();
        Path classes = repo.resolve("app/build/classes/java/test");
        Files.createDirectories(classes.resolve("com/demo"));
        Files.write(classes.resolve("com/demo/PriceListTest.class"), testClass());
        classpath.add(classes);
        classpath.add(Files.createDirectories(repo.resolve("app/build/resources/test")));
        classpath.add(Files.createDirectories(repo.resolve("core/build/resources/main")));
        classpath.add(Files.createDirectories(repo.resolve("core/build/classes/java/main")));
        classpath.add(Files.createDirectories(repo.resolve("core/build/custom")));
        moduleJar = jar(repo.resolve("rates/build/libs/rates.jar"), Map.of(), "rates.txt");
        classpath.add(moduleJar);
        library = jar(store("library"), Map.of(), "library.txt");
        classpath.add(library);
    }

    // ---- where it can appear ------------------------------------------------------------------

    @Test
    void isSkippedUntilASourceFileAppears() throws Exception {
        Path golden = snapshot(NAME, classpath);
        assertTrue(Files.readString(golden).contains("A\tRES:" + NAME + "\tabsent"));
        assertSkipped(golden);
        // The build has not copied it yet
        write("rates/src/main/resources/" + NAME);
        assertEquals(List.of("RES:" + NAME), select(golden).reasons().get(TEST_ID));
    }

    @Test
    void everyDirectoryOfTheClasspathCounts() throws Exception {
        Path golden = snapshot(NAME, classpath);
        for (Path entry : classpath) {
            if (!Files.isDirectory(entry)) continue;
            assertSkipped(golden);
            Path generated = write(repo.relativize(entry) + "/" + NAME);
            assertEquals(List.of("TASK:app:test"), select(golden).reasons().get(TEST_ID), entry.toString());
            Files.delete(generated);
        }
        assertSkipped(golden);
    }

    @Test
    void aFileInAModulesJarOrInALibraryCounts() throws Exception {
        for (Path jar : List.of(moduleJar, library)) {
            byte[] before = Files.readAllBytes(jar);
            Path golden = snapshot(NAME, classpath);
            assertSkipped(golden);
            jar(jar, Map.of(), "other.txt", NAME);
            assertSelected(golden, "in " + jar);
            jar(jar, Map.of("Multi-Release", "true"), "META-INF/versions/9/" + NAME);
            assertSelected(golden, "for newer JDKs only, in " + jar);
            Files.write(jar, before);
        }
    }

    @Test
    void aNewEntryOfTheClasspathCounts() throws Exception {
        Path golden = snapshot(NAME, classpath);
        Path added = jar(temp.resolve("cache/added.jar"), Map.of(), NAME);
        classpath.add(added);
        assertSelected(golden, "a new library");
        classpath.set(classpath.size() - 1, write("extra/build/out/" + NAME).getParent().getParent());
        assertSelected(golden, "a new directory");
    }

    @Test
    void aServiceFileCounts() throws Exception {
        String service = "META-INF/services/com.demo.RateTable";
        Path golden = snapshot(service, classpath);
        assertSkipped(golden);
        Path generated = write("core/build/resources/main/" + service);
        assertSelected(golden, "generated");
        Files.delete(generated);
        jar(library, Map.of(), service);
        assertSelected(golden, "in a library");
    }

    @Test
    void aClassThatWasNotFoundSelectsTheTestOnceItExists() throws Exception {
        Path golden = snapshotOf(List.of("CLASS|com.demo.Discount||com/demo/PriceList#load"), classpath, manifest());
        assertSkipped(golden);
        Path added = repo.resolve("core/build/classes/java/main/com/demo/Discount.class");
        Files.createDirectories(added.getParent());
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/demo/Discount", null, "java/lang/Object", null);
        cw.visitEnd();
        Files.write(added, cw.toByteArray());
        assertTrue(select(golden).reasons().get(TEST_ID).contains("H:com/demo/Discount"));
    }

    // ---- where it could go unseen -------------------------------------------------------------

    @Test
    void withoutAManifestTheTestAlwaysRuns() throws Exception {
        assertAlwaysRuns(snapshotOf(List.of(lookup(NAME)), classpath, null));
        Path golden = snapshot(NAME, classpath);
        assertTrue(AxiomMain.computeSelection(repo, golden, null).toRun().contains(TEST_ID), "none for the selection");
    }

    @Test
    void anEntryThatTheManifestDoesNotHaveKeepsTheTestUnsealed() throws Exception {
        // Gradle's own
        Path worker = temp.toRealPath().resolve("home/caches/8.14.2/workerMain/gradle-worker.jar");
        assertSkipped(snapshot(NAME, with(jar(worker, Map.of(), "worker.txt"))));
        // The launcher that Gradle lends is in the manifest, the jars that come with it are not
        Path plugins = temp.toRealPath().resolve("gradle-8.14.2/lib/plugins");
        Path engine = jar(plugins.resolve("junit-platform-engine-1.8.2.jar"), Map.of(), "engine.txt");
        assertAlwaysRuns(snapshot(NAME, with(engine)));
        classpath.add(jar(plugins.resolve("junit-platform-launcher-1.8.2.jar"), Map.of(), "launcher.txt"));
        assertSkipped(snapshot(NAME, with(engine)));
        // A build script can add an entry just before the tests start, and nothing watches it
        for (Path late : List.of(repo.resolve("app/build/late"), temp.toRealPath().resolve("shared"), temp.toRealPath().resolve("shared.jar"),
                temp.toRealPath().resolve("tools/gradle-worker.jar"), store("late"), repo.resolve(".gradle/late"))) {
            assertAlwaysRuns(snapshot(NAME, with(late)));
        }
        // Nothing says where the JVM looked
        assertAlwaysRuns(snapshot(NAME, null));
    }

    @Test
    void anEntryThatTheJvmDidNotHaveKeepsTheTestUnsealed() throws Exception {
        List<Path> jvm = List.copyOf(classpath);
        classpath.add(jar(repo.resolve("app/build/late.jar"), Map.of(), "late.txt"));
        assertAlwaysRuns(snapshot(NAME, jvm));
        classpath.set(classpath.size() - 1, Files.createDirectories(repo.resolve("app/build/late")));
        assertAlwaysRuns(snapshot(NAME, jvm));
    }

    @Test
    void aJarThatWasNotThereYetCounts() throws Exception {
        Path late = repo.resolve("app/build/late.jar");
        classpath.add(late);
        Path golden = snapshot(NAME, classpath);
        assertSkipped(golden);
        jar(late, Map.of(), NAME);
        assertSelected(golden, "a jar of the task");
    }

    @Test
    void optionsThatAddPlacesToLookKeepTheTestUnsealed() throws Exception {
        for (String option : List.of("-Xbootclasspath/a:" + repo.resolve("app/build/boot"), "--patch-module=", "--module-path=",
                "--upgrade-module-path=", "-Djdk.module.path=", "-Djdk.boot.class.path.append=", "-agentpath:/opt/lib/agent.so",
                "-agentlib:other", "-XX:VMOptionsFile=", "-Xunknown", "--unknown=", "other")) {
            assertFalse(AbsentResources.isHarmless(option), option);
            options.add(option);
            assertAlwaysRuns(snapshot(NAME, classpath));
            options.remove(option);
        }
        // What Gradle, IDEs and builds commonly pass
        List<String> common = List.of("-Dorg.gradle.native=", "-Duser.language", "-Xms128m", "-Xss4m", "-XX:+UseParallelGC",
                "-XX:MaxMetaspaceSize=", "-XX:+HeapDumpOnOutOfMemoryError", "-Xshare:auto", "-Xverify:none", "-esa", "-ea:com.demo...",
                "--add-opens=", "--add-exports=", "--add-modules=", "--enable-native-access=", "--enable-preview", "-agentlib:jdwp=");
        for (String option : common) assertTrue(AbsentResources.isHarmless(option), option);
        options.addAll(common);
        assertSkipped(snapshot(NAME, classpath));
    }

    @Test
    void aRecordWithoutTheOptionsOfTheJvmKeepsTheTestUnsealed() throws Exception {
        options.clear();
        assertSkipped(snapshot(NAME, classpath));
        options = null;
        assertAlwaysRuns(snapshot(NAME, classpath));
    }

    @Test
    void onlyAgentsThatAddNoPlaceToLookAreTrusted() throws Exception {
        Path mock = jar(store("mock"), Map.of("Premain-Class", "com.demo.Mock"), "mock.txt");
        assertAlwaysRuns(snapshotWithAgent(mock, ""), "the task does not name it, so that nothing watches it");
        taskArgs.add("-javaagent:" + mock);
        assertSkipped(snapshotWithAgent(mock, ""));
        assertAlwaysRuns(snapshotWithAgent(mock, "="), "it can be told to add something");
        // Where a new file could turn up: the entries that its manifest names
        for (Map<String, String> more : List.of(Map.of("Class-Path", repo.resolve("app/build/more").toUri() + "/"),
                Map.of("Boot-Class-Path", "boot.jar"))) {
            jar(mock, more, "mock.txt");
            assertAlwaysRuns(snapshotWithAgent(mock, ""), more.toString());
        }
        jar(mock, Map.of("Class-Path", "neighbour.jar"), "mock.txt");
        assertSkipped(snapshotWithAgent(mock, ""));

        Path own = jar(repo.resolve("tools/agent.jar"), Map.of("Premain-Class", "com.demo.Own"), "own.txt");
        taskArgs.add("-javaagent:" + own);
        assertAlwaysRuns(snapshotWithAgent(own, ""), "nobody knows what it does");
        assertAlwaysRuns(snapshotWithAgent(repo.resolve("tools/none.jar"), ""), "it cannot be read");

        // The manifest leaves these out
        for (String premain : List.of("dev.axiom.agent.AxiomAgent", "org.jacoco.agent.rt.internal_1a2b3c.PreMain")) {
            assertSkipped(snapshotWithAgent(jar(repo.resolve("app/build/tmp/agent.jar"), Map.of("Premain-Class", premain)), "="));
        }
    }

    @Test
    void aLinkedDirectoryInADirectoryOfTheClasspathCounts() throws Exception {
        Path shared = Files.createDirectories(repo.resolve("tools"));
        for (Path entry : List.copyOf(classpath)) {
            if (!Files.isDirectory(entry)) continue;
            Path golden = snapshot(NAME, classpath);
            assertSkipped(golden);
            // The build links to a file, and later to a directory: the class loader finds what is in it
            Path link = Files.createSymbolicLink(entry.resolve("linked"), shared);
            assertSelected(golden, "a new link in " + entry);
            assertAlwaysRuns(snapshot("linked/prices.json", classpath));
            Files.delete(link);
            Files.createSymbolicLink(link, repo.resolve("nothing"));
            assertAlwaysRuns(snapshot("linked/prices.json", classpath));
            Files.delete(link);
        }
        Files.createSymbolicLink(classpath.get(1).resolve("linked.json"), Files.writeString(shared.resolve("a.json"), "{}"));
        assertSkipped(snapshot(NAME, classpath));
    }

    @Test
    void aJarThatNamesMoreOfTheRepositoryKeepsTheTestUnsealed() throws Exception {
        jar(moduleJar, Map.of("Class-Path", "library.jar more/"), "rates.txt");
        assertAlwaysRuns(snapshot(NAME, classpath));
        // To an entry of the classpath, or to a neighbour in the cache: nothing is added
        jar(moduleJar, Map.of("Class-Path", "../../../core/build/resources/main/"), "rates.txt");
        jar(library, Map.of("Class-Path", "neighbour.jar"), "library.txt");
        assertSkipped(snapshot(NAME, classpath));
        Files.writeString(library, "no archive");
        assertAlwaysRuns(snapshot(NAME, classpath));
    }

    @Test
    void aCheckedInDirectoryKeepsTheTestUnsealed() throws Exception {
        classpath.add(Files.createDirectories(repo.resolve("app/settings")));
        assertAlwaysRuns(snapshot(NAME, classpath));
    }

    @Test
    void aResourceThatExistsByTheTimeOfTheSnapshotKeepsTheTestUnsealed() throws Exception {
        Path late = write("app/build/resources/test/" + NAME);
        assertAlwaysRuns(snapshot(NAME, classpath));
        Files.delete(late);
        assertSkipped(snapshot(NAME, classpath));
        jar(moduleJar, Map.of(), NAME);
        assertAlwaysRuns(snapshot(NAME, classpath));
        jar(moduleJar, Map.of("Multi-Release", "true"), "META-INF/versions/9/" + NAME);
        assertAlwaysRuns(snapshot(NAME, classpath));
    }

    /** Thousands of tests can repeat the lookup of one static initialiser. */
    @Test
    void oneSnapshotLooksForANameOnce() throws Exception {
        Path witness = snapshot(NAME, classpath).resolveSibling("app_test.jsonl");
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest());
        TaskEnvironments.ManifestContext context = TaskEnvironments.prepareManifestContext(repo, rows);
        Set<String> tasks = Set.of(TaskEnvironments.dirAndTaskKey(repo.resolve("app"), "test"));
        AbsentResources absent = new AbsentResources(context, rows);
        assertTrue(absent.tracked(witness, "d1", NAME, tasks));
        write("app/build/resources/test/" + NAME);
        assertTrue(absent.tracked(witness, "d1", NAME, tasks), "asked again");
        assertFalse(new AbsentResources(context, rows).tracked(witness, "d1", NAME, tasks));
    }

    @Test
    void namesThatAreNoFileOfTheClasspathKeepTheTestUnsealed() throws Exception {
        for (String name : List.of("config", "config/", "META-INF/", "", ".", "com/demo/Discount.class", "config/../a.json",
                "./a.json", "config//a.json", "/config/a.json", "file:/a.json", "META-INF/core.kotlin_module", "META-INF/MANIFEST.MF")) {
            assertFalse(AbsentResources.isFileName(name), name);
        }
        for (String name : List.of("a.json", NAME, "config/prices, all.json", "META-INF/services/com.demo.RateTable")) {
            assertTrue(AbsentResources.isFileName(name), name);
        }
        assertAlwaysRuns(snapshot("config", classpath));
    }

    // ---- recording ----------------------------------------------------------------------------

    @Test
    void onlyLookupsOnTheClassPathOfTheJvmAreRecorded() throws Exception {
        ClassLoader app = ClassLoader.getSystemClassLoader();
        for (Object receiver : new Object[] {null, app, AbsentResourceTest.class}) {
            for (boolean all : new boolean[] {false, true}) {
                String line = record(receiver, "no/such/prices.json", all);
                assertTrue(line.contains("\"taints\":[]") && line.contains("no/such/prices.json|absent:"), line);
                Path witness = temp.resolve("recorded.jsonl");
                String digest = line.replaceAll("(?s).*absent:([0-9a-f]{64}).*", "$1");
                List<String> entries = Files.readAllLines(Path.of(witness + AxiomProbes.CLASSPATH_SUFFIX + digest));
                int end = entries.indexOf(AxiomProbes.JVM_OPTIONS);
                assertTrue(entries.subList(0, end).stream().anyMatch(e -> e.endsWith(".jar")), entries.toString());
                assertTrue(entries.subList(end, entries.size()).stream().anyMatch(e -> e.startsWith("-Xmx")), entries.toString());
            }
        }
        try (URLClassLoader other = new URLClassLoader(new URL[0], app)) {
            assertTrue(record(other, "no/such/prices.json", false).contains("CLASSPATH_RESOURCE_LOOKUP:"), "it can look anywhere");
        }
        ClassLoader custom = new ClassLoader(app) {
            @Override
            protected URL findResource(String name) {
                return null;
            }
        };
        assertTrue(record(custom, "no/such/prices.json", false).contains("CLASSPATH_RESOURCE_LOOKUP:"));
        assertTrue(record(String.class, "/no/such/prices.json", false).contains("CLASSPATH_RESOURCE_LOOKUP:"), "in a module");
    }

    /** The recorder has to see the options whatever way they take, but not write values: they can be secret. */
    @Test
    void theOptionsThatTheJvmReallyHasAreRecorded() throws Exception {
        Path argFile = Files.writeString(temp.resolve("args"), "--patch-module java.base=/patch\n-Dfrom.file=secret\n");
        Path optionsFile = Files.writeString(temp.resolve("options"), "-Xbootclasspath/a:/from-file\n");
        Path agent = Path.of("tools/agent.jar");
        String classes = Path.of(AxiomProbes.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + File.pathSeparator
                + Path.of(Lookup.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ProcessBuilder java = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + argFile, "-XX:VMOptionsFile=" + optionsFile, "-cp", classes, Lookup.class.getName(), temp.resolve("forked.jsonl").toString());
        java.environment().put("JAVA_TOOL_OPTIONS", "-Xbootclasspath/a:/from-tool-options");
        java.environment().put("JDK_JAVA_OPTIONS", "-Xbootclasspath/a:/from-jdk-options");
        Process process = java.redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        String started;
        try (var files = Files.newDirectoryStream(temp, "forked.jsonl" + AxiomProbes.CLASSPATH_SUFFIX + "*")) {
            started = Files.readString(files.iterator().next());
        }
        for (String option : List.of("--patch-module=", "-Dfrom.file=", "-Xbootclasspath/a:/from-file",
                "-Xbootclasspath/a:/from-tool-options", "-Xbootclasspath/a:/from-jdk-options")) {
            assertTrue(started.lines().toList().contains(option), option + " in " + started);
        }
        assertFalse(started.contains("secret"), started);
        assertEquals("-javaagent:" + agent.toAbsolutePath() + "=", AxiomProbes.withoutValue("-javaagent:" + agent + "=key=secret"));
        assertEquals("-javaagent:" + agent.toAbsolutePath(), AxiomProbes.withoutValue("-javaagent:" + agent));
    }

    /** One lookup in a JVM of its own. */
    static final class Lookup {
        public static void main(String[] args) {
            AxiomProbes.configureOutput(Path.of(args[0]));
            AxiomProbes.beginTest(TEST_ID);
            AxiomProbes.recordResourceLookup(null, "no/such/prices.json", false, "com/demo/PriceList#load");
            AxiomProbes.endTest(TEST_ID, true, 1);
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** Where Gradle keeps a downloaded jar. */
    private Path store(String name) throws Exception {
        return temp.toRealPath().resolve("home/caches/modules-2/files-2.1/com.demo/" + name + "/1.0/0a1b2c3d4e5f/" + name + "-1.0.jar");
    }

    private String record(Object receiver, String name, boolean all) throws Exception {
        Path out = temp.resolve("recorded.jsonl");
        Files.deleteIfExists(out);
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest(TEST_ID);
        AxiomProbes.recordResourceLookup(receiver, name, all, "com/demo/PriceList#load");
        AxiomProbes.endTest(TEST_ID, true, 1);
        return Files.readString(out);
    }

    private void assertSkipped(Path golden) throws Exception {
        assertTrue(select(golden).toSkip().contains(TEST_ID), () -> "must be skipped");
    }

    private void assertSelected(Path golden, String why) throws Exception {
        List<String> reasons = select(golden).reasons().get(TEST_ID);
        assertTrue(reasons != null && !reasons.contains("UNSEALED"), why + ": " + reasons);
    }

    private void assertAlwaysRuns(Path golden) throws Exception {
        assertTrue(select(golden).reasons().get(TEST_ID).contains("UNSEALED"));
    }

    private void assertAlwaysRuns(Path golden, String why) throws Exception {
        assertTrue(select(golden).reasons().getOrDefault(TEST_ID, List.of()).contains("UNSEALED"), why);
    }

    private List<Path> with(Path more) {
        List<Path> all = new ArrayList<>(classpath);
        all.add(more);
        return all;
    }

    private Path snapshotWithAgent(Path jar, String end) throws Exception {
        options.add("-javaagent:" + jar + end);
        try {
            return snapshot(NAME, classpath);
        } finally {
            options.remove(options.size() - 1);
        }
    }

    private static String lookup(String name) {
        return "RES|" + AxiomProbes.encodeField(name) + "|" + AxiomProbes.ABSENT + "d1|com/demo/PriceList#load";
    }

    private Path snapshot(String name, List<Path> jvmClasspath) throws Exception {
        return snapshotOf(List.of(lookup(name)), jvmClasspath, manifest());
    }

    /** @param jvmClasspath what the recorder says the JVM was started with; null: that file is missing */
    private Path snapshotOf(List<String> lookups, List<Path> jvmClasspath, Path manifest) throws Exception {
        Path dir = Files.createTempDirectory(temp, "witness");
        Path witness = dir.resolve("app_test.jsonl");
        Files.writeString(witness, "{\"test\":\"" + TEST_ID + "\",\"task_dir\":\"" + repo.resolve("app") + "\",\"task_name\":\"test\","
                + "\"passed\":true,\"duration_us\":5,\"sealed\":true,\"taints\":[],\"static_writes\":[],\"lookups\":[\""
                + String.join("\",\"", lookups) + "\"],\"atoms\":[\"M:com/demo/PriceListTest#reads()V\"]}\n");
        if (jvmClasspath != null) {
            List<String> started = new ArrayList<>(jvmClasspath.stream().map(p -> AxiomProbes.encodeField(p.toString())).toList());
            if (options != null) {
                started.add(AxiomProbes.JVM_OPTIONS);
                options.forEach(o -> started.add(AxiomProbes.encodeField(o)));
            }
            Files.write(Path.of(witness + AxiomProbes.CLASSPATH_SUFFIX + "d1"), started);
        }
        Path golden = dir.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, dir, golden, null, null, true, manifest);
        return golden;
    }

    private Path manifest() throws Exception {
        StringBuilder lines = new StringBuilder("testClassesDir=" + classpath.get(0));
        taskArgs.forEach(arg -> lines.append("\njvmArg=").append(arg));
        String launch = Base64.getEncoder().encodeToString(lines.toString().getBytes(StandardCharsets.UTF_8));
        return Files.writeString(temp.resolve("classpaths.tsv"), ":app\ttest\t" + repo.resolve("app") + "\t"
                + String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()) + "\t\t\t" + launch + "\n");
    }

    private AxiomMain.SelectionResult select(Path golden) throws Exception {
        return AxiomMain.computeSelection(repo, golden, null, AxiomRunner.readManifest(manifest()));
    }

    private Path write(String rel) throws Exception {
        Path file = repo.resolve(rel);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "{}");
    }

    private static Path jar(Path file, Map<String, String> attributes, String... entries) throws Exception {
        Files.createDirectories(file.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.forEach(manifest.getMainAttributes()::putValue);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            for (String entry : entries) {
                out.putNextEntry(new JarEntry(entry));
                out.write('x');
                out.closeEntry();
            }
        }
        return file;
    }

    private static byte[] testClass() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/demo/PriceListTest", null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, "reads", "()V", null, null);
        m.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
        m.visitCode();
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 1);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** Two JVMs of one task can both see that the list of their class path is not there yet. */
    @org.junit.jupiter.api.Test
    void theClassPathOfATaskIsWrittenOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var append = dev.axiom.boot.AxiomProbes.class.getDeclaredMethod("append", java.nio.file.Path.class, String.class, boolean.class);
        append.setAccessible(true);
        java.nio.file.Path list = temp.resolve("w.jsonl.classpath-1");
        append.invoke(null, list, "a.jar\n--\n", true);
        append.invoke(null, list, "a.jar\n--\n", true);
        org.junit.jupiter.api.Assertions.assertEquals("a.jar\n--\n", java.nio.file.Files.readString(list));
    }
}
