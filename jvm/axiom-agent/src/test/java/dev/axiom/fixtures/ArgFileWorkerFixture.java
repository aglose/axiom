package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.management.ManagementFactory;
import org.junit.Test;

/** JUnit 4 fixture (never run by this build's own Jupiter-only test task): what WorkerArgFileTest's argument files set. */
public class ArgFileWorkerFixture {

    @Test
    public void theBuildsFileApplies() {
        assertEquals("winter sale", System.getProperty("price.list"));
        assertEquals("a later argument wins over the file", "build", System.getProperty("price.after"));
        assertEquals("the file wins over an earlier argument", "file", System.getProperty("price.before"));
        assertEquals("the file wins over systemProperty(...), as under Gradle", "file", System.getProperty("price.task"));
        assertTrue("the runner sizes the heap", Runtime.getRuntime().maxMemory() < 6L << 30);
        assertCollector("PS ");
    }

    @Test
    public void theWorkerJvmArgsFileWins() {
        assertEquals("winter sale", System.getProperty("price.list"));
        assertEquals("worker", System.getProperty("price.after"));
        assertCollector("G1 ");
    }

    private static void assertCollector(String prefix) {
        String name = ManagementFactory.getGarbageCollectorMXBeans().get(0).getName();
        assertTrue(name, name.startsWith(prefix));
    }
}
