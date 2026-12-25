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
        library = jar(temp.toRealPath().resolve("cache/library.jar"), Map.of(), "library.txt");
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
        List<Path> jvm = new ArrayList<>(classpath);
        // Gradle's own, and what a build adds elsewhere: trusted like any library
        jvm.add(temp.toRealPath().resolve("gradle/worker.jar"));
        assertSkipped(snapshot(NAME, jvm));
        // A build script can add a directory just before the tests start
        jvm.add(repo.resolve("app/build/late"));
        assertAlwaysRuns(snapshot(NAME, jvm));
        // Nothing says where the JVM looked
        assertAlwaysRuns(snapshot(NAME, null));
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
        write("app/build/resources/test/" + NAME);
        assertAlwaysRuns(snapshot(NAME, classpath));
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
                assertTrue(entries.stream().anyMatch(e -> e.endsWith(".jar")), entries.toString());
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

    // ---- helpers ------------------------------------------------------------------------------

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
            Files.write(Path.of(witness + AxiomProbes.CLASSPATH_SUFFIX + "d1"),
                    jvmClasspath.stream().map(p -> AxiomProbes.encodeField(p.toString())).toList());
        }
        Path golden = dir.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, dir, golden, null, null, true, manifest);
        return golden;
    }

    private Path manifest() throws Exception {
        String launch = Base64.getEncoder().encodeToString(
                ("testClassesDir=" + classpath.get(0)).getBytes(StandardCharsets.UTF_8));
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
}
