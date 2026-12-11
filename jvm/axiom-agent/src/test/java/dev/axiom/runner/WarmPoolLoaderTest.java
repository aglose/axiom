package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The class loaders a {@link AxiomRunner.WarmPool} makes for tests that run inside its JVM. */
class WarmPoolLoaderTest {

    private static final String JUNIT4 = "dev.axiom.fixtures.LoaderProbeJunit4Fixture";
    private static final String JUPITER = "dev.axiom.fixtures.LoaderProbeJupiterFixture";
    private static final String SEEN_LOADERS = "axiom.test.loaderProbe";

    /**
     * A thread keeps the loaders of the two modules it used last. The loader of a third module
     * back must be gone from memory, with every class it defined: a daemon that keeps a
     * reference to each loader it ever made grows with every module it is asked for.
     */
    @Test
    void aLoaderThatIsPushedOutCanBeCollected(@TempDir Path temp) throws Exception {
        // :a has a JUnit 4 class, :b and :c a Jupiter class: after :c the thread that ran them
        // must not hold :a's loader through the JUnit 4 helper it made for it either
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, row(temp, "a", JUNIT4) + row(temp, "b", JUPITER) + row(temp, "c", JUPITER), StandardCharsets.UTF_8);

        List<Object> seen = new CopyOnWriteArrayList<>();
        String inProcessBefore = System.getProperty("axiom.runner.inprocess");
        System.getProperties().put(SEEN_LOADERS, seen);
        System.setProperty("axiom.runner.inprocess", "true");
        try (AxiomRunner.WarmPool pool = AxiomRunner.createWarmPool(manifest, null, 1)) {
            AxiomRunner.RunSummary summary = pool.execute(List.of(JUNIT4 + "#reportsItsLoader", JUPITER + "#reportsItsLoader"));
            assertEquals(List.of(), summary.failures());
            assertEquals(3, summary.passed(), "one test in :a, one in :b, one in :c");
            assertEquals(3, seen.size());

            List<WeakReference<?>> loaders = new ArrayList<>();
            for (Object ref : seen) loaders.add((WeakReference<?>) ref);
            assertNull(afterCollection(loaders.get(0)), "the loader of :a is still in memory after :b and :c ran");
            assertNotNull(loaders.get(1).get(), "the loader of :b is one of the two the thread keeps");
            assertNotNull(loaders.get(2).get(), "the loader of :c is one of the two the thread keeps");

            // The pool still works with what it kept and with a loader it has to make again
            seen.clear();
            summary = pool.execute(List.of(JUNIT4 + "#reportsItsLoader", JUPITER + "#reportsItsLoader"));
            assertEquals(List.of(), summary.failures());
            assertEquals(3, summary.passed());
        } finally {
            System.getProperties().remove(SEEN_LOADERS);
            if (inProcessBefore == null) System.clearProperty("axiom.runner.inprocess");
            else System.setProperty("axiom.runner.inprocess", inProcessBefore);
        }
    }

    /** What {@code ref} refers to once the collector has had every chance to clear it. */
    private static Object afterCollection(WeakReference<?> ref) throws InterruptedException {
        for (int i = 0; i < 100 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(20L);
        }
        return ref.get();
    }

    /**
     * One manifest row whose only test class is {@code className}, over this JVM's test
     * classpath minus Axiom's own classes.
     */
    private static String row(Path temp, String module, String className) throws Exception {
        Path classesDir = Files.createDirectories(temp.resolve(module + "/classes/test"));
        String resource = className.replace('.', '/') + ".class";
        Path classFile = classesDir.resolve(resource);
        Files.createDirectories(classFile.getParent());
        try (InputStream in = WarmPoolLoaderTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, resource);
            Files.write(classFile, in.readAllBytes());
        }
        List<String> cp = new ArrayList<>();
        cp.add(classesDir.toString());
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String norm = entry.replace('\\', '/');
            boolean axiomMain = norm.contains("/axiom-boot/")
                    || norm.contains("/axiom-agent/build/classes/java/main")
                    || norm.contains("/axiom-agent/build/resources/main")
                    || norm.contains("/axiom-agent/build/libs/");
            if (!axiomMain && !entry.isBlank()) cp.add(entry);
        }
        // Only the row's own directory is scanned for test classes, so each row has one class
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of(), List.of(classesDir), 0L, null);
        return ":" + module + "\ttest\t" + temp.resolve(module) + "\t" + String.join(File.pathSeparator, cp) + "\t\t\t"
                + launch.encode() + "\n";
    }
}
