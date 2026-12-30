package dev.axiom.hash;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;

/** Loose outputs are hashed, but each consumer executes only the packaged dependency. */
final class SharedJarFixture {
    static final String BASE = """
            package demo
            enum class Choice { A, B }
            class Core {
                fun value() = 1
                fun other() = 2
            }
            """;
    static final String FACADE = BASE + "private const val FLAG = 1\n";
    static final String SUSPEND = member("private fun job(): suspend () -> Int = { 7 }");
    static final String LAMBDA = member("private fun job(): () -> Int = { 7 }");
    static final String MANIFEST = "META-INF/MANIFEST.MF";
    static final String RESOURCE = "demo/config.txt";

    static String member(String declaration) {
        return BASE.replace("fun other()", declaration + "\n    fun other()");
    }

    private static final Map<String, Map<String, byte[]>> COMPILED = new HashMap<>();
    private final Path root;
    final Path repo;
    final Path coreJar;
    final Path golden;
    final Path manifest;
    private final Map<String, String> consumers = new HashMap<>();
    private final List<String> rows = new ArrayList<>();

    SharedJarFixture(Path root) {
        this.root = root;
        repo = root.resolve("repo");
        coreJar = repo.resolve("core/build/libs/core.jar");
        golden = root.resolve("golden.axg");
        manifest = root.resolve("classpaths.tsv");
    }

    // Cache only immutable compiler outputs. Each scenario has its own repo, JARs and class loaders.
    Map<String, byte[]> compileCore(String source) throws Exception {
        if (!COMPILED.containsKey(source)) {
            Path scratch = Files.createTempDirectory(root, "compile");
            Path file = Files.writeString(scratch.resolve("Core.kt"), source);
            Path out = scratch.resolve("classes");
            KotlinTestCompiler.compile(file, out);
            Map<String, byte[]> entries = new TreeMap<>();
            try (var walk = Files.walk(out)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    entries.put(out.relativize(p).toString().replace(File.separatorChar, '/'), Files.readAllBytes(p));
                }
            }
            COMPILED.put(source, Map.copyOf(entries));
        }
        return new TreeMap<>(COMPILED.get(source));
    }

    static byte[] manifest(int version) {
        return ("Manifest-Version: 1.0\nImplementation-Version: " + version + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    void install(String source) throws Exception {
        writeJar(coreJar, compileLooseOutputs(source));
    }

    Map<String, byte[]> compileLooseOutputs(String source) throws Exception {
        var entries = compileCore(source);
        Path classes = repo.resolve("core/build/classes/kotlin/debug");
        for (var e : entries.entrySet()) {
            Path file = classes.resolve(e.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, e.getValue());
        }
        entries.put(MANIFEST, manifest(1));
        entries.put("demo/", new byte[0]); // as Gradle does: without it nothing finds the package in the JAR
        return entries;
    }

    void addConsumer(String module, String name, String source, Path... dependencies) throws Exception {
        Path dir = repo.resolve(module);
        Path tests = dir.resolve("build/classes/java/test");
        Path sourceFile = Files.writeString(root.resolve(name + ".java"), source);
        var libraries = new ArrayList<>(List.of(coreJar.toString()));
        for (var type : List.of(org.junit.Test.class, org.junit.platform.commons.support.ReflectionSupport.class, kotlin.Unit.class)) {
            libraries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", String.join(File.pathSeparator, libraries),
                "-d", tests.toString(), sourceFile.toString()));
        var cp = new ArrayList<>(List.of(tests, coreJar));
        cp.addAll(List.of(dependencies));
        rows.add(row(":" + module, "test", dir, cp, List.of(tests)));
        consumers.put(":" + module, "demo." + name);
        Files.write(manifest, rows);
    }

    Map<String, Object> snapshot(Map<String, Object> inputs) throws Exception {
        Path witnesses = root.resolve("baseline");
        var results = execute(witnesses, inputs);
        AxiomMain.runSnapshot(repo, witnesses, golden, "android", null, true, manifest);
        assertEquals(results.keySet(), AxiomMain.readGolden(golden).tests().keySet());
        return results;
    }

    AxiomMain.SelectionResult select() throws IOException {
        return AxiomMain.computeSelection(repo, golden, "android", AxiomRunner.readManifest(manifest));
    }

    Map<String, Object> replay(Map<String, Object> inputs) throws Exception {
        return execute(root.resolve("replay"), inputs);
    }

    private Map<String, Object> execute(Path witnesses, Map<String, Object> inputs) throws Exception {
        Map<String, Object> results = new TreeMap<>();
        for (var task : AxiomRunner.readManifest(manifest).values()) {
            AxiomProbes.reset();
            AxiomProbes.configureTask(task.moduleDir().toString(), task.taskName());
            AxiomProbes.configureRecorderCapability(AxiomProbes.RECORDER_CAPABILITY_VERSION);
            Path output = witnesses.resolve(task.moduleId().substring(1) + ".jsonl");
            AxiomProbes.configureOutput(output);
            try (var loader = new InstrumentedLoader(task.urls())) {
                Class<?> test = loader.loadClass(consumers.get(task.moduleId()));
                for (Method method : test.getDeclaredMethods()) {
                    if (!method.isAnnotationPresent(org.junit.Test.class)) continue;
                    String id = test.getName() + "#" + method.getName();
                    Object instance = test.getConstructor().newInstance();
                    for (var input : inputs.entrySet()) test.getField(input.getKey()).set(instance, input.getValue());
                    boolean passed = false;
                    AxiomProbes.beginTest(id);
                    try {
                        method.invoke(instance);
                        results.put(id, test.getField("result").get(instance));
                        passed = true;
                    } catch (InvocationTargetException e) {
                        // A packaging deletion can turn a previously successful direct call into a linkage error.
                        if (!(e.getCause() instanceof NoClassDefFoundError error)
                                || !"demo/Core".equals(error.getMessage()) || !Files.exists(golden)) throw e;
                        results.put(id, e.getCause().toString());
                    } finally {
                        AxiomProbes.endTest(id, passed, 1L);
                    }
                }
                for (String line : Files.readAllLines(output)) assertTrue(line.contains("\"rec_v\":2"), line);
            } finally {
                AxiomProbes.configureRecorderCapability(0);
                AxiomProbes.configureTask(null, null);
                AxiomProbes.reset();
            }
        }
        return results;
    }

    private static final class InstrumentedLoader extends URLClassLoader {
        private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("demo/"), true);

        InstrumentedLoader(List<URL> urls) {
            super(urls.toArray(URL[]::new), SharedJarFixture.class.getClassLoader());
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            String internal = name.replace('.', '/');
            URL url = findResource(internal + ".class");
            if (url == null) throw new ClassNotFoundException(name);
            try {
                var connection = url.openConnection();
                connection.setUseCaches(false); // Never replay cached bytes from the previous core.jar.
                try (var in = connection.getInputStream()) {
                    byte[] bytes = transformer.transform(this, internal, null, null, in.readAllBytes());
                    assertNotNull(bytes, "Missing transform for " + name);
                    return defineClass(name, bytes, 0, bytes.length);
                }
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    static String row(String mod, String task, Path modDir, List<Path> cp, List<Path> testClassesDirs) {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                modDir, null, List.of("-ea"), testClassesDirs, 0L, modDir.resolve("build/tmp/" + task));
        String cpStr = String.join(File.pathSeparator, cp.stream().map(Path::toString).toList());
        return mod + "\t" + task + "\t" + modDir + "\t" + cpStr + "\t\t2g\t" + launch.encode();
    }

    static Path writeJar(Path jarFile, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            for (var e : entries.entrySet()) {
                JarEntry entry = new JarEntry(e.getKey());
                entry.setTime(0);
                jos.putNextEntry(entry);
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarFile;
    }
}
