package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.tools.ExecFileLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression suite for issue #37: loading Axiom's {@code -javaagent} before or after JaCoCo's
 * runtime agent must never unseal unchanged tests or corrupt JaCoCo's class-id coverage matching,
 * while preserving conservative selection for real application reflection, resource lookups, and
 * edits to live code.
 */
class JacocoAgentOrderTest {

    @TempDir
    Path tmp;

    private enum AgentOrder {
        AXIOM_ONLY,
        JACOCO_THEN_AXIOM,
        AXIOM_THEN_JACOCO
    }

    private static final String CORE_V1 = """
            package demo;
            public class Core {
                public int value() { return 1; }
            }
            """;

    private static final String CORE_V2 = """
            package demo;
            public class Core {
                public int value() { return 2; }
            }
            """;

    private static final String FIXTURE_TEST = """
            package app;
            import org.junit.Test;
            public class FixtureTest {
                @Test public void unrelated() { if (1 + 1 != 2) throw new AssertionError(); }
                @Test public void usesCore() { if (new demo.Core().value() != 1) throw new AssertionError(); }
            }
            """;

    private static final String REFLECTION_FIXTURE_TEST = """
            package app;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import org.junit.Test;
            public class AppReflectionTest {
                static final class AppLoader extends ClassLoader {
                    AppLoader(ClassLoader parent) { super(parent); }
                    Class<?> loadWithResolve(String name) throws ClassNotFoundException {
                        return super.loadClass(name, false);
                    }
                }

                @Test public void pureConstant() {
                    if (2 + 2 != 4) throw new AssertionError();
                }

                @Test public void customLoaderTwoArg() throws Exception {
                    AppLoader loader = new AppLoader(AppReflectionTest.class.getClassLoader());
                    Class<?> loaded = loader.loadWithResolve("demo.Core");
                    if (loaded == null) throw new AssertionError();
                }

                @Test public void resourceLookup() throws Exception {
                    try (InputStream in = AppReflectionTest.class.getClassLoader().getResourceAsStream("app/config.txt")) {
                        if (in == null) throw new AssertionError("missing resource");
                        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                        if (!"v1".equals(text)) throw new AssertionError("unexpected: " + text);
                    }
                }

                @Test public void classForNameLookup() throws Exception {
                    Class<?> cls = Class.forName("demo.Core");
                    if (cls == null) throw new AssertionError();
                }
            }
            """;

    @Test
    void bothAgentOrdersStaySealedCollectMatchedCoverageAndSelectOnEdit() throws Exception {
        AgentJars jars = requireAgentJars();
        Map<AgentOrder, Map<String, Set<String>>> atomsByOrder = new LinkedHashMap<>();

        for (AgentOrder order : AgentOrder.values()) {
            Path caseDir = tmp.resolve("order-" + order.name().toLowerCase());
            Path repo = caseDir.resolve("repo");
            Path coreClasses = repo.resolve("core/build/classes/java/main");
            Path coreJar = repo.resolve("core/build/libs/core.jar");
            Path appTestClasses = repo.resolve("app/build/classes/java/test");

            Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of(), "17");
            writeJar(coreJar, coreV1);
            compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()), "17");

            List<Path> runtimeCp = List.of(appTestClasses, coreJar, junitJar(), hamcrestJar());
            Path manifest = writeAppManifest(repo, caseDir.resolve("classpaths.tsv"), appTestClasses, runtimeCp);
            Path witnessDir = caseDir.resolve("witnesses");
            Path execFile = caseDir.resolve("jacoco.exec");

            RunResult run = runJUnitCoreWithAgents(
                    jars, order, witnessDir, execFile, repo.resolve("app"), "test",
                    runtimeCp, "app.FixtureTest");
            assertEquals(0, run.exitCode(), order + " JUnitCore failed:\n" + run.output());

            Path witnessFile = witnessDir.resolve("app.jsonl");
            List<String> lines = Files.readAllLines(witnessFile, StandardCharsets.UTF_8);
            assertEquals(2, lines.size(), order + ": expected 2 witness records:\n" + String.join("\n", lines));
            for (String line : lines) {
                assertTrue(line.contains("\"sealed\":true"), order + " must stay sealed: " + line);
                assertTrue(line.contains("\"taints\":[]"), order + " must have no taints: " + line);
                assertTrue(line.contains("\"lookups\":[]"), order + " must have no spurious lookups: " + line);
                assertFalse(line.contains("org/jacoco/"), order + " must not record JaCoCo atoms: " + line);
                assertFalse(line.contains("$jacoco"), order + " must not record $jacoco members: " + line);
            }

            Path golden = caseDir.resolve("golden.axg");
            Path packed = caseDir.resolve("golden.axb");
            AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
            AxiomMain.GoldenStore store = AxiomMain.readGolden(golden);
            AxiomBinaryStore.writeBinary(packed, store);

            Map<String, Set<String>> testAtoms = new TreeMap<>();
            for (var entry : store.tests().entrySet()) {
                assertTrue(entry.getValue().sealed(), order + ": store witness must be sealed for " + entry.getKey());
                testAtoms.put(entry.getKey(), new TreeSet<>(entry.getValue().atoms()));
            }
            atomsByOrder.put(order, testAtoms);

            // Unchanged bytecode -> 0/2 selected on both .axg and packed .axb
            Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
            AxiomMain.SelectionResult unchanged = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertTrue(unchanged.toRun().isEmpty(),
                    order + " unchanged must select 0/2, got " + unchanged.toRun() + " reasons=" + unchanged.reasons());
            assertEquals(Set.of("app.FixtureTest#unrelated", "app.FixtureTest#usesCore"), unchanged.toSkip(), order.name());

            // Confirm JaCoCo actually collected matched coverage for demo/Core
            if (order != AgentOrder.AXIOM_ONLY) {
                assertMatchedCoreCoverage(execFile, coreJar, order.name());
            }

            // Edit live method demo.Core#value() -> surgically selects usesCore (1/2) and skips unrelated
            Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", coreClasses, List.of(), "17");
            writeJar(coreJar, coreV2);
            AxiomMain.SelectionResult edited = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertEquals(Set.of("app.FixtureTest#usesCore"), edited.toRun(),
                    order + " edit to Core.value() must select only usesCore, reasons=" + edited.reasons());
            assertEquals(Set.of("app.FixtureTest#unrelated"), edited.toSkip(), order.name());
        }

        // All three agent orders must produce identical witness atom sets
        assertEquals(atomsByOrder.get(AgentOrder.AXIOM_ONLY), atomsByOrder.get(AgentOrder.JACOCO_THEN_AXIOM),
                "JaCoCo then Axiomatic must record the same witness atoms as Axiomatic only");
        assertEquals(atomsByOrder.get(AgentOrder.AXIOM_ONLY), atomsByOrder.get(AgentOrder.AXIOM_THEN_JACOCO),
                "Axiomatic then JaCoCo must record the same witness atoms as Axiomatic only");
    }

    @Test
    void java8BytecodeWithoutCondyStaysSealedAndCollectsMatchedCoverageInBothOrders() throws Exception {
        AgentJars jars = requireAgentJars();

        for (AgentOrder order : List.of(AgentOrder.JACOCO_THEN_AXIOM, AgentOrder.AXIOM_THEN_JACOCO)) {
            Path caseDir = tmp.resolve("java8-" + order.name().toLowerCase());
            Path repo = caseDir.resolve("repo");
            Path coreClasses = repo.resolve("core/build/classes/java/main");
            Path coreJar = repo.resolve("core/build/libs/core.jar");
            Path appTestClasses = repo.resolve("app/build/classes/java/test");

            // Java 8 classfiles (v52) cause JaCoCo to inject $jacocoData static field + $jacocoInit() instead of Condy
            Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of(), "8");
            writeJar(coreJar, coreV1);
            compileJava(FIXTURE_TEST, "app/FixtureTest.java", appTestClasses, List.of(coreJar, junitJar()), "8");

            List<Path> runtimeCp = List.of(appTestClasses, coreJar, junitJar(), hamcrestJar());
            Path manifest = writeAppManifest(repo, caseDir.resolve("classpaths.tsv"), appTestClasses, runtimeCp);
            Path witnessDir = caseDir.resolve("witnesses");
            Path execFile = caseDir.resolve("jacoco.exec");

            RunResult run = runJUnitCoreWithAgents(
                    jars, order, witnessDir, execFile, repo.resolve("app"), "test",
                    runtimeCp, "app.FixtureTest");
            assertEquals(0, run.exitCode(), order + " Java 8 JUnitCore failed:\n" + run.output());

            String witnessText = Files.readString(witnessDir.resolve("app.jsonl"), StandardCharsets.UTF_8);
            assertFalse(witnessText.contains("$jacoco"), order + " Java 8 must not record $jacocoData/$jacocoInit: " + witnessText);
            assertFalse(witnessText.contains("org/jacoco/"), order + " Java 8 must not record org/jacoco/: " + witnessText);

            Path golden = caseDir.resolve("golden.axg");
            Path packed = caseDir.resolve("golden.axb");
            AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
            AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));

            Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
            AxiomMain.SelectionResult unchanged = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertTrue(unchanged.toRun().isEmpty(), order + " Java 8 unchanged must select 0/2: " + unchanged.reasons());
            assertMatchedCoreCoverage(execFile, coreJar, order + " Java 8");

            Map<String, byte[]> coreV2 = compileJava(CORE_V2, "demo/Core.java", coreClasses, List.of(), "8");
            writeJar(coreJar, coreV2);
            AxiomMain.SelectionResult edited = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertEquals(Set.of("app.FixtureTest#usesCore"), edited.toRun(), order + " Java 8 edit must select usesCore");
            assertEquals(Set.of("app.FixtureTest#unrelated"), edited.toSkip(), order + " Java 8 edit must skip unrelated");
        }
    }

    @Test
    void applicationReflectionAndResourceLookupsStayConservativeInBothAgentOrders() throws Exception {
        AgentJars jars = requireAgentJars();

        for (AgentOrder order : List.of(AgentOrder.JACOCO_THEN_AXIOM, AgentOrder.AXIOM_THEN_JACOCO)) {
            Path caseDir = tmp.resolve("refl-" + order.name().toLowerCase());
            Path repo = caseDir.resolve("repo");
            Path coreClasses = repo.resolve("core/build/classes/java/main");
            Path coreJar = repo.resolve("core/build/libs/core.jar");
            Path appTestClasses = repo.resolve("app/build/classes/java/test");
            Path appTestResources = repo.resolve("app/build/resources/test");
            Path appSrcResources = repo.resolve("app/src/test/resources");

            Map<String, byte[]> coreV1 = compileJava(CORE_V1, "demo/Core.java", coreClasses, List.of(), "17");
            writeJar(coreJar, coreV1);
            compileJava(REFLECTION_FIXTURE_TEST, "app/AppReflectionTest.java", appTestClasses, List.of(coreJar, junitJar()), "17");
            Path srcConfigRes = appSrcResources.resolve("app/config.txt");
            Path configRes = appTestResources.resolve("app/config.txt");
            Files.createDirectories(srcConfigRes.getParent());
            Files.createDirectories(configRes.getParent());
            Files.writeString(srcConfigRes, "v1\n", StandardCharsets.UTF_8);
            Files.writeString(configRes, "v1\n", StandardCharsets.UTF_8);

            List<Path> runtimeCp = List.of(appTestClasses, appTestResources, coreJar, junitJar(), hamcrestJar());
            Path manifest = writeAppManifest(repo, caseDir.resolve("classpaths.tsv"), appTestClasses, runtimeCp);
            Path witnessDir = caseDir.resolve("witnesses");
            Path execFile = caseDir.resolve("jacoco.exec");

            RunResult run = runJUnitCoreWithAgents(
                    jars, order, witnessDir, execFile, repo.resolve("app"), "test",
                    runtimeCp, "app.AppReflectionTest");
            assertEquals(0, run.exitCode(), order + " AppReflectionTest failed:\n" + run.output());

            Map<String, String> byTest = new LinkedHashMap<>();
            for (String line : Files.readAllLines(witnessDir.resolve("app.jsonl"), StandardCharsets.UTF_8)) {
                String test = between(line, "\"test\":\"", "\"");
                byTest.put(test, line);
                assertFalse(line.contains("org/jacoco/"), order + " must not leak JaCoCo into " + test + ": " + line);
            }
            assertEquals(4, byTest.size(), order + " expected 4 reflection fixture witnesses");

            String customLoaderLine = byTest.get("app.AppReflectionTest#customLoaderTwoArg");
            assertTrue(customLoaderLine.contains("\"sealed\":false"),
                    order + ": real app ClassLoader.loadClass(String,boolean) must unseal: " + customLoaderLine);
            assertTrue(customLoaderLine.contains("REFLECTION_CLASS_LOAD:app/AppReflectionTest$AppLoader#loadWithResolve"),
                    order + ": real app loader must log REFLECTION_CLASS_LOAD: " + customLoaderLine);

            String resourceLine = byTest.get("app.AppReflectionTest#resourceLookup");
            assertTrue(resourceLine.contains("\"sealed\":true"), order + ": exact resource lookup stays sealed: " + resourceLine);
            assertTrue(resourceLine.contains("RES|app/config.txt|"), order + ": must record exact resource lookup: " + resourceLine);

            String forNameLine = byTest.get("app.AppReflectionTest#classForNameLookup");
            assertTrue(forNameLine.contains("\"sealed\":true"), order + ": exact Class.forName stays sealed: " + forNameLine);
            assertTrue(forNameLine.contains("CLASS|demo.Core|"), order + ": must record exact class lookup: " + forNameLine);

            String constantLine = byTest.get("app.AppReflectionTest#pureConstant");
            assertTrue(constantLine.contains("\"sealed\":true"), order + ": pure constant stays sealed: " + constantLine);

            Path golden = caseDir.resolve("golden.axg");
            Path packed = caseDir.resolve("golden.axb");
            AxiomMain.runSnapshot(repo, witnessDir, golden, "android", null, true, manifest);
            AxiomBinaryStore.writeBinary(packed, AxiomMain.readGolden(golden));
            Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

            // Unchanged: ONLY customLoaderTwoArg is selected (UNSEALED); the other 3 are skipped
            AxiomMain.SelectionResult unchanged = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertEquals(Set.of("app.AppReflectionTest#customLoaderTwoArg"), unchanged.toRun(),
                    order + ": unchanged must select only unsealed app loader test, reasons=" + unchanged.reasons());
            assertTrue(unchanged.reasons().get("app.AppReflectionTest#customLoaderTwoArg").contains("UNSEALED"));

            // Editing source app/config.txt selects resourceLookup via RES:app/config.txt (plus unsealed test), NOT pureConstant
            Files.writeString(srcConfigRes, "v2\n", StandardCharsets.UTF_8);
            AxiomMain.SelectionResult resEdited = AxiomMain.computeSelection(repo, packed, "android", rows);
            assertEquals(
                    Set.of("app.AppReflectionTest#resourceLookup", "app.AppReflectionTest#customLoaderTwoArg"),
                    resEdited.toRun(),
                    order + ": editing source config.txt must select resourceLookup and customLoaderTwoArg, reasons=" + resEdited.reasons());
            assertTrue(resEdited.reasons().get("app.AppReflectionTest#resourceLookup").contains("RES:app/config.txt"),
                    order + ": expected RES:app/config.txt reason, got " + resEdited.reasons());
            assertTrue(resEdited.toSkip().contains("app.AppReflectionTest#pureConstant"),
                    order + ": editing source config.txt must skip pureConstant");
        }
    }

    @Test
    void shadowInitScriptWithGradleJacocoArgumentProviderStaysSealedAndCollectsMatchedCoverage() throws Exception {
        AgentJars jars = requireAgentJars();
        Path shadowInit = locateInitScript("axiom-shadow.init.gradle.kts");
        Path axiomHome = tmp.resolve("axiom-home");
        Path libexec = axiomHome.resolve("libexec");
        Files.createDirectories(libexec);
        Files.copy(jars.agentJar(), libexec.resolve("axiom-agent-all.jar"));
        Files.copy(jars.bootJar(), libexec.resolve("axiom-boot.jar"));

        Path projectDir = tmp.resolve("gradle-project");
        Files.createDirectories(projectDir.resolve("src/main/java/demo"));
        Files.createDirectories(projectDir.resolve("src/test/java/app"));
        Files.writeString(projectDir.resolve("settings.gradle"), "rootProject.name = 'jacoco-order'\n");
        Files.writeString(projectDir.resolve("src/main/java/demo/Core.java"), CORE_V1);
        Files.writeString(projectDir.resolve("src/test/java/app/FixtureTest.java"), FIXTURE_TEST);

        Path execFile = projectDir.resolve("build/jacoco/test.exec");
        // Mirrors Gradle's JaCoCo plugin: appends -javaagent:jacoco via jvmArgumentProviders,
        // which Gradle evaluates AFTER Test.jvmArgs (where axiom-shadow.init.gradle.kts adds Axiom).
        String buildGradle = """
                plugins { id 'java' }
                dependencies {
                    testImplementation files('%s', '%s')
                }
                tasks.named('test', Test) {
                    def jacocoJar = '%s'
                    def dest = '%s'
                    jvmArgumentProviders.add(new CommandLineArgumentProvider() {
                        @Override Iterable<String> asArguments() {
                            return ["-javaagent:" + jacocoJar + "=destfile=" + dest]
                        }
                    })
                }
                """.formatted(
                escapeGroovy(junitJar().toString()),
                escapeGroovy(hamcrestJar().toString()),
                escapeGroovy(jacocoRuntimeJar().toString()),
                escapeGroovy(execFile.toString()));
        Files.writeString(projectDir.resolve("build.gradle"), buildGradle);

        for (String ccFlag : List.of("--no-configuration-cache", "--configuration-cache")) {
            Files.deleteIfExists(execFile);
            Path witnessOut = tmp.resolve("gradle-witnesses-" + ccFlag.replace("-", ""));
            BuildResult result = GradleRunner.create()
                    .withProjectDir(projectDir.toFile())
                    .withArguments(
                            "-I", shadowInit.toString(),
                            "-Daxiom.home=" + axiomHome,
                            "-Daxiom.out=" + witnessOut,
                            "test", "--rerun-tasks", ccFlag, "--stacktrace")
                    .forwardOutput()
                    .build();
            assertTrue(result.getOutput().contains("BUILD SUCCESSFUL"), ccFlag + ":\n" + result.getOutput());

            List<Path> jsonlFiles;
            try (Stream<Path> s = Files.list(witnessOut)) {
                jsonlFiles = s.filter(p -> p.toString().endsWith(".jsonl")).toList();
            }
            assertEquals(1, jsonlFiles.size(), ccFlag + ": expected 1 witness file in " + witnessOut);
            List<String> lines = Files.readAllLines(jsonlFiles.get(0), StandardCharsets.UTF_8);
            assertEquals(2, lines.size(), ccFlag + ": expected 2 witnesses:\n" + String.join("\n", lines));
            for (String line : lines) {
                assertTrue(line.contains("\"passed\":true"), ccFlag + ": " + line);
                assertTrue(line.contains("\"sealed\":true"), ccFlag + ": " + line);
                assertTrue(line.contains("\"taints\":[]"), ccFlag + ": " + line);
                assertFalse(line.contains("org/jacoco/"), ccFlag + ": " + line);
                assertFalse(line.contains("$jacoco"), ccFlag + ": " + line);
            }

            Path mainClasses = projectDir.resolve("build/classes/java/main");
            assertMatchedCoreCoverage(execFile, mainClasses, "Gradle shadow init (" + ccFlag + ")");
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------

    private record AgentJars(Path agentJar, Path bootJar) {}

    private record RunResult(int exitCode, String output) {}

    private static AgentJars requireAgentJars() {
        String agent = System.getProperty("axiom.test.agentJar");
        String boot = System.getProperty("axiom.test.bootJar");
        assumeTrue(agent != null && Files.isRegularFile(Path.of(agent))
                        && boot != null && Files.isRegularFile(Path.of(boot)),
                "needs the built agent and boot jars (the Gradle test task passes them)");
        return new AgentJars(Path.of(agent), Path.of(boot));
    }

    private static Path locateInitScript(String name) {
        String dir = System.getProperty("axiom.test.initScripts");
        Path base = dir != null ? Path.of(dir) : Path.of("../../gradle").toAbsolutePath().normalize();
        Path script = base.resolve(name);
        assertTrue(Files.isRegularFile(script), "missing init script at " + script);
        return script;
    }

    private static RunResult runJUnitCoreWithAgents(
            AgentJars jars,
            AgentOrder order,
            Path witnessDir,
            Path execFile,
            Path moduleDir,
            String taskName,
            List<Path> classpath,
            String testClassName) throws Exception {
        Files.createDirectories(witnessDir);
        String taskPayload = moduleDir.toAbsolutePath().normalize() + "\n" + taskName;
        String taskB64 = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(taskPayload.getBytes(StandardCharsets.UTF_8));
        String axiomArg = "-javaagent:" + jars.agentJar()
                + "=boot=" + jars.bootJar()
                + ",out=" + witnessDir.resolve("app.jsonl")
                + ",isolation=jvm"
                + ",taskB64=" + taskB64;
        String jacocoArg = "-javaagent:" + jacocoRuntimeJar() + "=destfile=" + execFile;

        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        switch (order) {
            case AXIOM_ONLY -> cmd.add(axiomArg);
            case JACOCO_THEN_AXIOM -> {
                cmd.add(jacocoArg);
                cmd.add(axiomArg);
            }
            case AXIOM_THEN_JACOCO -> {
                cmd.add(axiomArg);
                cmd.add(jacocoArg);
            }
        }
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()));
        cmd.add("org.junit.runner.JUnitCore");
        cmd.add(testClassName);

        Path log = witnessDir.resolve("junit.log");
        Process p = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "JUnitCore timed out");
        return new RunResult(p.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
    }

    private static void assertMatchedCoreCoverage(Path execFile, Path classesOrJar, String context) throws IOException {
        assertTrue(Files.isRegularFile(execFile), context + ": JaCoCo exec file missing at " + execFile);
        assertTrue(Files.size(execFile) > 0, context + ": JaCoCo exec file is empty");
        ExecFileLoader loader = new ExecFileLoader();
        loader.load(execFile.toFile());
        CoverageBuilder cb = new CoverageBuilder();
        Analyzer analyzer = new Analyzer(loader.getExecutionDataStore(), cb);
        analyzer.analyzeAll(classesOrJar.toFile());
        IClassCoverage core = cb.getClasses().stream()
                .filter(c -> "demo/Core".equals(c.getName()))
                .findFirst()
                .orElse(null);
        assertNotNull(core, context + ": demo/Core missing from JaCoCo analysis");
        assertFalse(core.isNoMatch(),
                context + ": JaCoCo class ID mismatch for demo/Core (agent transformed bytes before JaCoCo)");
        assertTrue(core.getInstructionCounter().getCoveredCount() > 0,
                context + ": demo/Core must have covered instructions, got " + core.getInstructionCounter());
        assertEquals(2, core.getMethodCounter().getCoveredCount(),
                context + ": demo/Core <init> and value() must both be covered");
    }

    private static Map<String, byte[]> compileJava(
            String source, String relSourcePath, Path outDir, List<Path> classpath, String release) throws Exception {
        Path srcRoot = Files.createTempDirectory("axiom-jacoco-order-src");
        try {
            Path srcFile = srcRoot.resolve(relSourcePath);
            Files.createDirectories(srcFile.getParent());
            Files.writeString(srcFile, source, StandardCharsets.UTF_8);
            Files.createDirectories(outDir);

            List<String> args = new ArrayList<>();
            args.add("--release");
            args.add(release);
            args.add("-proc:none");
            if (!classpath.isEmpty()) {
                args.add("-cp");
                args.add(String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()));
            }
            args.add("-d");
            args.add(outDir.toString());
            args.add(srcFile.toString());

            var javac = ToolProvider.getSystemJavaCompiler();
            assertNotNull(javac, "JDK compiler required");
            int rc = javac.run(null, null, null, args.toArray(String[]::new));
            assertEquals(0, rc, "javac failed for " + relSourcePath);

            Map<String, byte[]> classes = new TreeMap<>();
            try (Stream<Path> walk = Files.walk(outDir)) {
                for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                    if (p.toString().endsWith(".class")) {
                        String rel = outDir.relativize(p).toString().replace('\\', '/');
                        classes.put(rel, Files.readAllBytes(p));
                    }
                }
            }
            return classes;
        } finally {
            deleteRecursively(srcRoot);
        }
    }

    private static Path writeJar(Path jarFile, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                JarEntry entry = new JarEntry(e.getKey());
                entry.setTime(0);
                jos.putNextEntry(entry);
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarFile;
    }

    private static Path writeAppManifest(
            Path repo, Path manifestFile, Path testClassesDir, List<Path> classpath) throws IOException {
        Path appDir = repo.resolve("app");
        Files.createDirectories(appDir);
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                appDir, null, List.of("-ea"), List.of(testClassesDir), 0L, appDir.resolve("build/tmp/test"));
        String cpStr = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        String row = ":app\ttest\t" + appDir + "\t" + cpStr + "\t\t2g\t" + launch.encode() + "\n";
        Files.writeString(manifestFile, row, StandardCharsets.UTF_8);
        return manifestFile;
    }

    private static Path junitJar() throws Exception {
        return Path.of(org.junit.Test.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path hamcrestJar() throws Exception {
        return Path.of(org.hamcrest.SelfDescribing.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path jacocoRuntimeJar() throws Exception {
        return Path.of(org.jacoco.agent.rt.RT.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String escapeGroovy(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String between(String text, String start, String end) {
        int i = text.indexOf(start);
        assertTrue(i >= 0, "missing " + start + " in " + text);
        int j = text.indexOf(end, i + start.length());
        assertTrue(j >= 0, "missing " + end + " in " + text);
        return text.substring(i + start.length(), j);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
