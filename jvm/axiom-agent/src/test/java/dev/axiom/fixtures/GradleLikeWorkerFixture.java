package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) with tests that only
 * pass in a JVM that was started the way Gradle starts a test JVM: in the module directory,
 * with the test classpath as the application class path, with assertions on and with the
 * task's system properties and JVM arguments on the command line.
 */
public class GradleLikeWorkerFixture {

    /** What an ArchUnit freeze store, a golden file or {@code src/test/resources/x.json} needs. */
    @Test
    public void relativePathsResolveAgainstTheModuleDirectory() throws Exception {
        File store = new File("axiom-fixture-store/stored.rules");
        assertTrue("not found from " + new File("").getAbsolutePath(), store.isFile());
        try (FileInputStream in = new FileInputStream("axiom-fixture-store/stored.rules")) {
            assertTrue(in.read() >= 0);
        }
        assertTrue(Files.exists(Path.of("axiom-fixture-store", "stored.rules")));
        assertEquals(new File("").getAbsolutePath(), System.getProperty("user.dir"));
    }

    @Test
    public void testClassesAreOnTheApplicationClassPath() {
        String self = GradleLikeWorkerFixture.class.getName().replace('.', '/') + ".class";
        assertNotNull("system class loader", ClassLoader.getSystemResource(self));
        assertEquals(ClassLoader.getSystemClassLoader(), GradleLikeWorkerFixture.class.getClassLoader());
        assertTrue(System.getProperty("java.class.path").split(File.pathSeparator).length > 1);
    }

    @Test
    public void assertionsAreEnabled() {
        boolean thrown = false;
        try {
            assert false : "enabled";
        } catch (AssertionError expected) {
            thrown = true;
        }
        assertTrue("Gradle runs tests with -ea", thrown);
    }

    @Test
    public void systemPropertiesOfTheTaskAreRealJvmProperties() {
        assertEquals("from the task", System.getProperty("fixture.task.property"));
        assertNotNull("Gradle numbers its test workers", System.getProperty("org.gradle.test.worker"));
    }

    @Test
    public void jvmArgumentsOfTheTaskAreApplied() {
        assertEquals("from jvmArgs", System.getProperty("fixture.jvm.arg"));
        if (Runtime.getRuntime().maxMemory() > 3L * 1024 * 1024 * 1024) {
            fail("the task's -Xmx8g must not override the runner's worker heap");
        }
    }

    @Test
    public void axiomItselfIsNotVisibleToTests() {
        for (String name : new String[] {"dev.axiom.cli.AxiomMain", "dev.axiom.agent.AxiomAgent", "dev.axiom.runner.AxiomRunner"}) {
            try {
                Class.forName(name);
                fail(name + " must not be on the test classpath");
            } catch (ClassNotFoundException expected) {
                // good
            }
        }
    }
}
