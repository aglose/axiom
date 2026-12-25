package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.DynamicAtoms;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Tests that read a file, open a classpath resource or load a class by name depend on exactly
 * that file, resource or class, instead of being unsealed (and run on every PR) for good.
 */
class ExactLookupTest {

    private static final String TEST_ID = "com.demo.FixtureTest#reads";

    /** A fake repository outside java.io.tmpdir. Temporary checkouts have separate coverage. */
    private Path repo;

    @BeforeEach
    void createRepo() throws Exception {
        repo = Files.createDirectories(Path.of("build", "exact-lookup-repos").toAbsolutePath())
                .resolve("repo-" + System.nanoTime());
        Files.createDirectories(repo.resolve("app/src/test/resources/fixtures"));
        Files.createDirectories(repo.resolve("app/build/resources/test/fixtures"));
    }

    @AfterEach
    void deleteRepo() throws Exception {
        try (var walk = Files.walk(repo)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    // ---- recording: the instrumented call sites ---------------------------------------------

    @Test
    void everyInstrumentedCallShapeRecordsItsLookupAndStillWorks() throws Exception {
        Path fixture = write("app/src/test/resources/fixtures/a.json", "{}");
        String json = runInstrumented(readerClass("com/demo/Reader"), "com.demo.Reader", fixture.toString());

        String file = "FILE|" + AxiomProbes.encodeField(fixture.toString()) + "||com/demo/Reader#";
        for (String method : List.of(
                "filesReadString", "filesReadStringCharset", "fileInputStreamString", "fileReaderFileCharset", "kotlinDefaultShape")) {
            assertTrue(json.contains(file + method + "\""), method + " must record the file it read: " + json);
        }
        assertTrue(json.contains("CLASS|java.util.ArrayList||com/demo/Reader#forName\""), json);
        // Class.getResource resolves relative to the class's package; ClassLoader does not
        assertTrue(json.contains("RES|java/lang/Object.class|"), json);
        assertTrue(json.contains("RES|java/lang/String.class|"), json);
        assertTrue(json.contains("\"sealed\":true"), "none of these is a taint any more: " + json);
    }

    // ---- snapshot + select ------------------------------------------------------------------

    @Test
    void aFixtureFileReadByATestSelectsThatTestOnlyWhenTheFileChanges() throws Exception {
        Path fixture = write("app/src/test/resources/fixtures/a.json", "{\"v\":1}");
        Path golden = snapshot(witness(lookup("FILE", fixture.toString(), "")));
        assertTrue(Files.readString(golden).contains("A\tFILE:app/src/test/resources/fixtures/a.json\t"));

        assertTrue(select(golden).toSkip().contains(TEST_ID), "untouched fixture: the test is skipped, not on the floor");

        Files.writeString(fixture, "{\"v\":2}");
        AxiomMain.SelectionResult sel = select(golden);
        assertTrue(sel.toRun().contains(TEST_ID));
        assertEquals(List.of("FILE:app/src/test/resources/fixtures/a.json"), sel.reasons().get(TEST_ID));

        Files.delete(fixture);
        assertTrue(select(golden).toRun().contains(TEST_ID), "a deleted fixture selects the test too");
    }

    @Test
    void aFileThatDidNotExistSelectsTheTestOnceItAppears() throws Exception {
        Path missing = repo.resolve("app/config/optional.properties");
        Path golden = snapshot(witness(lookup("FILE", missing.toString(), "")));
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        write("app/config/optional.properties", "x=1");
        assertTrue(select(golden).toRun().contains(TEST_ID));
    }

    @Test
    void aClasspathResourceIsTrackedThroughItsSourceFileNotTheBuildCopy() throws Exception {
        Path source = write("app/src/test/resources/fixtures/a.json", "{\"v\":1}");
        Path built = write("app/build/resources/test/fixtures/a.json", "{\"v\":1}");
        Path golden = snapshot(witness(lookup("RES", "fixtures/a.json", built.toUri().toString())));
        assertTrue(Files.readString(golden).contains("A\tRES:fixtures/a.json\t"));
        assertTrue(select(golden).toSkip().contains(TEST_ID));

        // A PR edits the source; the stale build copy is irrelevant (and absent on a fresh checkout)
        Files.writeString(source, "{\"v\":2}");
        assertTrue(select(golden).toRun().contains(TEST_ID));

        // A new file that would shadow the resource (another source set) also selects the test
        Files.writeString(source, "{\"v\":1}");
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        write("app/src/debug/resources/fixtures/a.json", "{\"v\":9}");
        assertTrue(select(golden).toRun().contains(TEST_ID));
    }

    @Test
    void aResourceFromALibraryJarOutsideTheRepositoryIsTrustedLikeLibraryCode() throws Exception {
        Path jar = Files.createTempFile("lib", ".jar"); // java.io.tmpdir is outside the fake repo
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("tz/data.bin"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
        Path golden = snapshot(witness(lookup("RES", "tz/data.bin", "jar:" + jar.toUri() + "!/tz/data.bin")));
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        Files.delete(jar);
    }

    @Test
    void lookupsThatCannotBeTrackedKeepTheTestUnsealedAndSayWhy() throws Exception {
        // 1. Build output with no identical source file (generated, or rewritten by resource filtering)
        Path generated = write("app/build/resources/test/fixtures/generated.json", "{}");
        assertUnsealed(lookup("RES", "fixtures/generated.json", generated.toUri().toString()), "RESOURCE_HAS_NO_SOURCE_FILE");
        write("app/src/test/resources/fixtures/generated.json", "{\"different\":true}");
        assertUnsealed(lookup("RES", "fixtures/generated.json", generated.toUri().toString()), "RESOURCE_HAS_NO_SOURCE_FILE");

        // 2. A file in a build directory, and one outside the repository
        assertUnsealed(lookup("FILE", generated.toString(), ""), "FILE_IN_BUILD_DIR");
        assertUnsealed(lookup("FILE", "/etc/hosts", ""), "FILE_OUTSIDE_REPO");
    }

    @Test
    void aFileThatDescribesTheMachineIsTrackedByWhatTheTestSawInIt() throws Exception {
        Path file = Path.of("/etc/passwd"); // on Linux and macOS alike
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isReadable(file));
        String key = "FILE:" + AxiomProbes.encodeField(file.toString());

        // As the probe records it
        AxiomProbes.configureOutput(repo.resolve("rec.jsonl"));
        AxiomProbes.beginTest(TEST_ID);
        AxiomProbes.recordFileRead(file.toString(), "org/lib/Os#name");
        AxiomProbes.recordFileRead("/etc/axiom-no-such-file", "org/lib/Os#name");
        AxiomProbes.endTest(TEST_ID, true, 10L);
        // With a link before "..", the file read is not the one this path is shortened to
        AxiomProbes.configureOutput(repo.resolve("dots.jsonl"));
        AxiomProbes.beginTest(TEST_ID);
        Path link = Files.createSymbolicLink(repo.resolve("ssl"), Path.of("/etc/ssl"));
        AxiomProbes.recordFileRead(link + "/../axiom-no-such-file", "org/lib/Os#name");
        AxiomProbes.endTest(TEST_ID, true, 10L);
        assertFalse(AxiomMain.readWitnesses(repo.resolve("dots.jsonl"), repo).records().get(TEST_ID).sealed());
        Path golden = snapshot(Files.readString(repo.resolve("rec.jsonl")));
        String stored = Files.readString(golden);
        assertTrue(stored.contains("A\t" + key + "\t"), stored);
        assertTrue(stored.contains("A\tFILE:/etc/axiom-no-such-file\tabsent"), stored);
        assertTrue(select(golden).toSkip().contains(TEST_ID));

        // Another machine: the content differs from the baseline's
        String value = stored.substring(stored.indexOf("A\t" + key + "\t") + key.length() + 3).split("\n", 2)[0];
        Files.writeString(golden, stored.replace(key + "\t" + value, key + "\t0123456789abcdef"));
        assertEquals(List.of(key), select(golden).reasons().get(TEST_ID));

        // The snapshot runs on another machine than the capture did: not what the test saw
        assertUnsealed(lookup("FILE", file.toString(), AxiomProbes.SERVED_DIGEST + "0".repeat(64)), "FILE_OUTSIDE_REPO");
        assertUnsealed(lookup("FILE", file.toString(), AxiomProbes.SERVED_DIGEST + "absent"), "FILE_OUTSIDE_REPO");
        assertUnsealed(lookup("FILE", "/usr/share/dict/words", AxiomProbes.SERVED_DIGEST + "absent"), "FILE_OUTSIDE_REPO");
    }

    @Test
    void androidsOwnOptionalDataMayBeMissingWithoutUnsealingTheTest() throws Exception {
        String list = "android/icu/impl/data/icudt74b/fullLocaleNames.lst";
        AxiomProbes.configureOutput(repo.resolve("rec.jsonl"));
        AxiomProbes.beginTest(TEST_ID);
        AxiomProbes.hit(AxiomProbes.registerAtom("M:com/demo/FixtureTest#reads()V"));
        AxiomProbes.recordResourceLookup(getClass().getClassLoader(), list, false, "android/icu/impl/ICUResourceBundle#addLocaleIDsFromListFile");
        AxiomProbes.recordResourceLookup(getClass().getClassLoader(), "android/icu/impl/data/icudt74b/", true, "android/icu/impl/ICUResourceBundle$2#run");
        AxiomProbes.endTest(TEST_ID, true, 10L);
        // Without a manifest nothing watches the jars and generated resources of the test's classpath
        assertEquals(java.util.Set.of("CLASSPATH_RESOURCE_LOOKUP @ android/icu/impl/ICUResourceBundle#addLocaleIDsFromListFile",
                        "CLASSPATH_RESOURCE_LOOKUP @ android/icu/impl/ICUResourceBundle$2#run"),
                java.util.Set.copyOf(AxiomMain.readWitnesses(repo.resolve("rec.jsonl"), repo).unsealedTests().get(TEST_ID)));
        assertTrue(select(snapshot(Files.readString(repo.resolve("rec.jsonl")))).toRun().contains(TEST_ID));

        Path resources = Files.createDirectories(repo.resolve("app/build/resources/test"));
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/kotlin/test"));
        Files.createDirectories(classes.resolve("com/demo"));
        Files.write(classes.resolve("com/demo/FixtureTest.class"), testClass("com/demo/FixtureTest", "reads"));
        String launch = java.util.Base64.getEncoder().encodeToString(("testClassesDir=" + classes).getBytes(StandardCharsets.UTF_8));
        Path manifest = write("app/build/classpaths.tsv", ":app\ttest\t" + repo.resolve("app") + "\t" + classes
                + File.pathSeparator + resources + "\t\t\t" + launch + "\n");
        Path golden = repo.resolve("app/build/golden.axg");
        AxiomMain.runSnapshot(repo, repo.resolve("rec.jsonl"), golden, null, null, true, manifest);
        var rows = dev.axiom.runner.AxiomRunner.readManifest(manifest);
        assertNull(AxiomMain.computeSelection(repo, golden, null, rows).reasons().get(TEST_ID));
        assertTrue(AxiomMain.computeSelection(repo, golden, null, rows).toSkip().contains(TEST_ID));
        // Generated: no source file says so, the task's classpath does
        Path generated = write("app/build/resources/test/android/icu/impl/data/icudt74b/fullLocaleNames.lst", "x");
        assertTrue(AxiomMain.computeSelection(repo, golden, null, rows).toRun().contains(TEST_ID));
        Files.delete(generated);
        assertTrue(AxiomMain.computeSelection(repo, golden, null, rows).toSkip().contains(TEST_ID));
        // The directory is listed, so a file of any name in it counts
        write("app/src/test/resources/android/icu/impl/data/icudt74b/xx.res", "x");
        assertTrue(AxiomMain.computeSelection(repo, golden, null, rows).toRun().contains(TEST_ID));

        for (String[] c : new String[][] {{"config/optional.json", "android/icu/impl/ICUData#get"}, {list, "com/demo/Locales#get"}}) {
            Path out = repo.resolve("taint" + c[0].length() + ".jsonl");
            AxiomProbes.configureOutput(out);
            AxiomProbes.beginTest(TEST_ID);
            AxiomProbes.recordResourceLookup(getClass().getClassLoader(), c[0], false, c[1]);
            AxiomProbes.endTest(TEST_ID, true, 10L);
            // Not the framework's: AbsentResourceTest has what it takes to track these
            assertEquals(List.of("CLASSPATH_RESOURCE_LOOKUP @ " + c[1]),
                    AxiomMain.readWitnesses(out, repo).unsealedTests().get(TEST_ID), c[0]);
        }
    }

    @Test
    void aHardTaintIsNeverLiftedByALookupOnTheSameTest() throws Exception {
        Path fixture = write("app/src/test/resources/fixtures/a.json", "{}");
        String line = "{\"test\":\"" + TEST_ID + "\",\"passed\":true,\"duration_us\":5,\"sealed\":false,"
                + "\"taints\":[\"ENV_VAR_LOOKUP:com/demo/Env#read\"],\"static_writes\":[],"
                + "\"lookups\":[\"" + lookup("FILE", fixture.toString(), "") + "\"],\"atoms\":[\"M:com/demo/Env#read()V\"]}\n";
        AxiomMain.WitnessSet ws = AxiomMain.readWitnesses(writeWitness(line), repo);
        assertFalse(ws.records().get(TEST_ID).sealed());
        assertEquals(List.of("ENV_VAR_LOOKUP @ com/demo/Env#read"), ws.unsealedTests().get(TEST_ID));
        assertTrue(select(snapshot(line)).toRun().contains(TEST_ID));
    }

    @Test
    void aLoadedByNameClassSelectsTheTestWhenThatClassChangesShape() throws Exception {
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/kotlin/main/com/demo"));
        Files.write(classes.resolve("Plugin.class"), pluginClass(false));
        Path golden = snapshot(witness(lookup("CLASS", "com.demo.Plugin", "")));
        assertTrue(select(golden).toSkip().contains(TEST_ID));

        Files.write(classes.resolve("Plugin.class"), pluginClass(true)); // a method was added
        AxiomMain.SelectionResult sel = select(golden);
        assertTrue(sel.toRun().contains(TEST_ID));
        assertEquals(List.of("H:com/demo/Plugin"), sel.reasons().get(TEST_ID));
    }

    @Test
    void namesWithSeparatorCharactersSurviveTheGoldenStore() throws Exception {
        Path odd = write("app/src/test/resources/fixtures/a, b|c 100%.json", "{}");
        Path golden = snapshot(witness(lookup("FILE", odd.toString(), "")));
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        Files.writeString(odd, "{\"changed\":true}");
        assertTrue(select(golden).toRun().contains(TEST_ID));
        assertEquals("a, b|c 100%.json", AxiomProbes.decodeField(AxiomProbes.encodeField("a, b|c 100%.json")));
    }

    @Test
    void witnessesReadWithoutARepositoryTreatEveryLookupAsUnsealed() throws Exception {
        Path fixture = write("app/src/test/resources/fixtures/a.json", "{}");
        AxiomMain.WitnessSet ws = AxiomMain.readWitnesses(writeWitness(witness(lookup("FILE", fixture.toString(), ""))), null);
        assertFalse(ws.records().get(TEST_ID).sealed(), "no repository to settle the lookup against: stay safe");
        assertNull(DynamicAtoms.Lookup.parse("garbage"));
    }

    // ---- ServiceLoader -----------------------------------------------------------------------

    private static final String SERVICE = "com.demo.Plugin";
    private static final String SERVICE_FILE = "META-INF/services/" + SERVICE;

    @Test
    void serviceLoaderCallsRecordWhichRegistrationFilesTheLoaderSaw() throws Exception {
        String json = runInstrumented(serviceLoadingClass("com/demo/Loader"), "com.demo.Loader", "unused");
        // junit-jupiter-engine registers a TestEngine; nothing registers a Runnable
        for (String method : List.of("loadDefault", "loadWithLoader")) {
            assertTrue(json.contains("\"SVC|org.junit.platform.engine.TestEngine|jar:file:"), json);
            assertTrue(json.contains("|com/demo/Loader#" + method + "\""), method + " must record its lookup: " + json);
        }
        assertTrue(json.contains("\"SVC|java.lang.Runnable||com/demo/Loader#loadNothing\""), json);
        assertTrue(json.contains("\"sealed\":true"), "ServiceLoader.load is no longer a taint: " + json);
        assertFalse(json.contains("REFLECTION_SERVICE_LOADER"), json);
    }

    @Test
    void aServiceWithOnlyLibraryProvidersIsSealedUntilTheRepositoryRegistersOne() throws Exception {
        Path jar = Files.createTempFile("lib", ".jar"); // java.io.tmpdir is outside the fake repo
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(SERVICE_FILE));
            out.write("org.lib.LibraryPlugin\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path golden = snapshot(witness(lookup("SVC", SERVICE, "jar:" + jar.toUri() + "!/" + SERVICE_FILE)));
        String stored = Files.readString(golden);
        assertTrue(stored.contains("A\tRES:" + SERVICE_FILE + "\tabsent"), stored);
        assertTrue(stored.contains("A\tSVC:" + SERVICE + "\tabsent"), stored);
        assertTrue(select(golden).toSkip().contains(TEST_ID), "library providers are trusted like library code");

        // A hand-written registration appears in some module
        Path source = write("feature/src/main/resources/" + SERVICE_FILE, "com.demo.PluginImpl\n");
        AxiomMain.SelectionResult sel = select(golden);
        assertTrue(sel.toRun().contains(TEST_ID));
        assertEquals(List.of("RES:" + SERVICE_FILE), sel.reasons().get(TEST_ID));
        Files.delete(source);
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        Files.delete(jar);
    }

    @Test
    void aRegistrationWrittenByAnAnnotationProcessorSelectsTestsThatLoadedTheService() throws Exception {
        // The test found no provider at all when it was recorded
        Path golden = snapshot(witness(lookup("SVC", SERVICE, "")));
        assertTrue(select(golden).toSkip().contains(TEST_ID));

        // A PR adds `@AutoService(Plugin::class) class PluginImpl`: there is no source file to
        // watch, only the processor's output in a build directory and the new class.
        Path generated = write("feature/build/generated/ksp/debug/resources/" + SERVICE_FILE, "com.demo.PluginImpl\n");
        assertTrue(select(golden).toSkip().contains(TEST_ID), "a name without a compiled class is not a provider yet");
        Path classes = Files.createDirectories(repo.resolve("feature/build/classes/kotlin/main/com/demo"));
        Files.write(classes.resolve("PluginImpl.class"), namedClass("com/demo/PluginImpl"));
        AxiomMain.SelectionResult sel = select(golden);
        assertTrue(sel.toRun().contains(TEST_ID));
        assertTrue(sel.reasons().get(TEST_ID).contains("SVC:" + SERVICE), sel.reasons().toString());

        // Removing the registration again restores the recorded state
        Files.delete(generated);
        assertTrue(select(golden).toSkip().contains(TEST_ID));
    }

    @Test
    void aHandWrittenRegistrationIsTrackedThroughItsSourceAndBuildCopiesDoNotMatter() throws Exception {
        Path classes = Files.createDirectories(repo.resolve("app/build/classes/kotlin/main/com/demo"));
        Files.write(classes.resolve("PluginImpl.class"), namedClass("com/demo/PluginImpl"));
        Files.write(classes.resolve("OtherPlugin.class"), namedClass("com/demo/OtherPlugin"));
        Path source = write("app/src/main/resources/" + SERVICE_FILE, "com.demo.PluginImpl\n");
        Path built = write("app/build/resources/main/" + SERVICE_FILE, "com.demo.PluginImpl\n");
        // What a full test run leaves behind and a compile-only PR job does not have: a merged
        // copy that also lists a provider from a library
        Path merged = write("app/build/intermediates/java_res/debug/out/" + SERVICE_FILE,
                "# merged\ncom.demo.PluginImpl\norg.lib.LibraryPlugin\n");

        Path golden = snapshot(witness(lookup("SVC", SERVICE, built.toUri().toString())));
        assertTrue(select(golden).toSkip().contains(TEST_ID));
        Files.delete(merged);
        Files.delete(built);
        assertTrue(select(golden).toSkip().contains(TEST_ID), "the same providers are registered: nothing changed");

        Files.writeString(source, "com.demo.PluginImpl\ncom.demo.OtherPlugin\n");
        assertTrue(select(golden).toRun().contains(TEST_ID), "a second provider was registered");
        Files.writeString(source, "com.demo.OtherPlugin\n");
        assertTrue(select(golden).toRun().contains(TEST_ID), "the provider was swapped");
    }

    @Test
    void aRegistrationThatWasGeneratedWhenTheTestRanKeepsItUnsealed() throws Exception {
        Path generated = write("app/build/generated/ksp/debugUnitTest/resources/" + SERVICE_FILE, "com.demo.PluginImpl\n");
        assertUnsealed(lookup("SVC", SERVICE, generated.toUri().toString()), "SERVICE_FILE_GENERATED");
    }

    @Test
    void aGradleUserHomeInsideTheWorkspaceHoldsLibrariesNotProjectFiles() throws Exception {
        Path jar = repo.resolve(".gradle/caches/modules-2/files-2.1/org.lib/lib/1.0/lib-1.0.jar");
        Files.createDirectories(jar.getParent());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(SERVICE_FILE));
            out.write("org.lib.LibraryPlugin\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path golden = snapshot(witness(lookup("SVC", SERVICE, "jar:" + jar.toUri() + "!/" + SERVICE_FILE)));
        assertTrue(select(golden).toSkip().contains(TEST_ID));
    }

    // ---- helpers ----------------------------------------------------------------------------

    private void assertUnsealed(String lookup, String reason) throws Exception {
        AxiomMain.WitnessSet ws = AxiomMain.readWitnesses(writeWitness(witness(lookup)), repo);
        assertFalse(ws.records().get(TEST_ID).sealed(), reason);
        assertEquals(List.of(reason + " @ com/demo/Fixtures#load"), ws.unsealedTests().get(TEST_ID));
    }

    private Path write(String rel, String content) throws Exception {
        Path p = repo.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private static String lookup(String kind, String target, String urls) {
        return kind + "|" + AxiomProbes.encodeField(target) + "|" + AxiomProbes.encodeField(urls) + "|com/demo/Fixtures#load";
    }

    private static String witness(String lookup) {
        return "{\"test\":\"" + TEST_ID + "\",\"passed\":true,\"duration_us\":5,\"sealed\":true,\"taints\":[],"
                + "\"static_writes\":[],\"lookups\":[\"" + lookup + "\"],\"atoms\":[\"M:com/demo/Fixtures#load()V\"]}\n";
    }

    private Path writeWitness(String line) throws Exception {
        Path dir = Files.createDirectories(repo.resolveSibling(repo.getFileName() + "-witnesses"));
        Path f = dir.resolve("w-" + System.nanoTime() + ".jsonl");
        Files.writeString(f, line, StandardCharsets.UTF_8);
        f.toFile().deleteOnExit();
        dir.toFile().deleteOnExit();
        return f;
    }

    private Path snapshot(String witnessLine) throws Exception {
        Path golden = repo.resolveSibling(repo.getFileName() + "-golden.axg");
        golden.toFile().deleteOnExit();
        AxiomMain.runSnapshot(repo, writeWitness(witnessLine), golden, null);
        return golden;
    }

    private AxiomMain.SelectionResult select(Path golden) throws Exception {
        return AxiomMain.computeSelection(repo, golden, null);
    }

    /** Runs {@code readAll(String path)} of an instrumented class inside a witness window; returns the witness line. */
    private String runInstrumented(byte[] raw, String className, String arg) throws Exception {
        AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/"), false);
        byte[] inst = transformer.transform(null, className.replace('.', '/'), null, null, raw);
        Class<?> cls = new ClassLoader(AxiomProbes.class.getClassLoader()) {
            Class<?> define(String name, byte[] b) {
                return defineClass(name, b, 0, b.length);
            }
        }.define(className, inst);
        Path out = repo.resolveSibling(repo.getFileName() + "-rec.jsonl");
        out.toFile().deleteOnExit();
        AxiomProbes.configureOutput(out);
        AxiomProbes.beginTest(TEST_ID);
        try {
            cls.getMethod("readAll", String.class).invoke(null, arg);
        } finally {
            AxiomProbes.endTest(TEST_ID, true, 10L);
        }
        return Files.readString(out, StandardCharsets.UTF_8);
    }

    /**
     * {@code readAll(String path)} calls one static method per instrumented call shape. Each is
     * its own method so the recorded call site names the shape. The JVM verifier checks the
     * stack juggling the transformer inserts when the class is defined.
     */
    private static byte[] readerClass(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        String[] throwsEx = {"java/lang/Exception"};
        String sig = "(Ljava/lang/String;)V";

        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "filesReadString", sig, null, throwsEx);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitInsn(Opcodes.ICONST_0);
        m.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", true);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "readString", "(Ljava/nio/file/Path;)Ljava/lang/String;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "filesReadStringCharset", sig, null, throwsEx);
        m.visitCode();
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitInsn(Opcodes.ICONST_0);
        m.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", true);
        m.visitFieldInsn(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "readString", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/lang/String;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "fileInputStreamString", sig, null, throwsEx);
        m.visitCode();
        m.visitTypeInsn(Opcodes.NEW, "java/io/FileInputStream");
        m.visitInsn(Opcodes.DUP);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/FileInputStream", "<init>", "(Ljava/lang/String;)V", false);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/FileInputStream", "close", "()V", false);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "fileReaderFileCharset", sig, null, throwsEx);
        m.visitCode();
        m.visitTypeInsn(Opcodes.NEW, "java/io/FileReader");
        m.visitInsn(Opcodes.DUP);
        m.visitTypeInsn(Opcodes.NEW, "java/io/File");
        m.visitInsn(Opcodes.DUP);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
        m.visitFieldInsn(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;");
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/FileReader", "<init>", "(Ljava/io/File;Ljava/nio/charset/Charset;)V", false);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/FileReader", "close", "()V", false);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        // Same argument shape as Kotlin's `FilesKt.readText$default(File, Charset, int, Object)`, the
        // deepest stack copy the transformer performs. kotlin-stdlib is not on this classpath, so the
        // callee is a local stand-in owned by kotlin/io/FilesKt only in name: see kotlinDefaultShape.
        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "kotlinDefaultShape", sig, null, throwsEx);
        m.visitCode();
        m.visitTypeInsn(Opcodes.NEW, "java/io/File");
        m.visitInsn(Opcodes.DUP);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitInsn(Opcodes.ICONST_1);
        m.visitInsn(Opcodes.ACONST_NULL);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/io/FilesKt", "readText$default",
                "(Ljava/io/File;Ljava/nio/charset/Charset;ILjava/lang/Object;)Ljava/lang/String;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "forName", sig, null, throwsEx);
        m.visitCode();
        m.visitLdcInsn("java.util.ArrayList");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "resources", sig, null, throwsEx);
        m.visitCode();
        m.visitLdcInsn(org.objectweb.asm.Type.getObjectType("java/lang/Object"));
        m.visitLdcInsn("Object.class"); // relative to java/lang
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getResource", "(Ljava/lang/String;)Ljava/net/URL;", false);
        m.visitInsn(Opcodes.POP);
        m.visitLdcInsn("java/lang/String.class");
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", false);
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "readAll", sig, null, throwsEx);
        m.visitCode();
        for (String callee : List.of(
                "filesReadString", "filesReadStringCharset", "fileInputStreamString", "fileReaderFileCharset", "forName", "resources")) {
            m.visitVarInsn(Opcodes.ALOAD, 0);
            m.visitMethodInsn(Opcodes.INVOKESTATIC, name, callee, sig, false);
        }
        // kotlin/io/FilesKt does not exist here: the probe runs first, then the call fails to link
        org.objectweb.asm.Label start = new org.objectweb.asm.Label();
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        org.objectweb.asm.Label handler = new org.objectweb.asm.Label();
        m.visitTryCatchBlock(start, end, handler, "java/lang/NoClassDefFoundError");
        m.visitLabel(start);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, name, "kotlinDefaultShape", sig, false);
        m.visitLabel(end);
        m.visitInsn(Opcodes.RETURN);
        m.visitLabel(handler);
        m.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {"java/lang/NoClassDefFoundError"});
        m.visitInsn(Opcodes.POP);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] pluginClass(boolean withExtraMethod) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/demo/Plugin", null, "java/lang/Object", null);
        for (String method : withExtraMethod ? List.of("run", "extra") : List.of("run")) {
            MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, method, "()V", null, null);
            m.visitCode();
            m.visitInsn(Opcodes.RETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] testClass(String internalName, String method) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC, method, "()V", null, null);
        m.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
        m.visitCode();
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 1);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] namedClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    /**
     * {@code readAll(String)} calls {@code ServiceLoader.load(Class)},
     * {@code ServiceLoader.load(Class, ClassLoader)} and a load that finds nothing, each from its
     * own method so the recorded call site names the shape.
     */
    private static byte[] serviceLoadingClass(String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        org.objectweb.asm.Type engine = org.objectweb.asm.Type.getObjectType("org/junit/platform/engine/TestEngine");
        org.objectweb.asm.Type runnable = org.objectweb.asm.Type.getObjectType("java/lang/Runnable");

        MethodVisitor a = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadDefault", "()V", null, null);
        a.visitCode();
        a.visitLdcInsn(engine);
        a.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/ServiceLoader", "load",
                "(Ljava/lang/Class;)Ljava/util/ServiceLoader;", false);
        a.visitInsn(Opcodes.POP);
        a.visitInsn(Opcodes.RETURN);
        a.visitMaxs(0, 0);
        a.visitEnd();

        MethodVisitor b = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadWithLoader", "()V", null, null);
        b.visitCode();
        b.visitLdcInsn(engine);
        b.visitInsn(Opcodes.ACONST_NULL); // null loader: the system class loader
        b.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/ServiceLoader", "load",
                "(Ljava/lang/Class;Ljava/lang/ClassLoader;)Ljava/util/ServiceLoader;", false);
        b.visitInsn(Opcodes.POP);
        b.visitInsn(Opcodes.RETURN);
        b.visitMaxs(0, 0);
        b.visitEnd();

        MethodVisitor c = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadNothing", "()V", null, null);
        c.visitCode();
        c.visitLdcInsn(runnable);
        c.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/ServiceLoader", "load",
                "(Ljava/lang/Class;)Ljava/util/ServiceLoader;", false);
        c.visitInsn(Opcodes.POP);
        c.visitInsn(Opcodes.RETURN);
        c.visitMaxs(0, 0);
        c.visitEnd();

        MethodVisitor all = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "readAll", "(Ljava/lang/String;)V", null, null);
        all.visitCode();
        for (String m : List.of("loadDefault", "loadWithLoader", "loadNothing")) {
            all.visitMethodInsn(Opcodes.INVOKESTATIC, name, m, "()V", false);
        }
        all.visitInsn(Opcodes.RETURN);
        all.visitMaxs(0, 0);
        all.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
