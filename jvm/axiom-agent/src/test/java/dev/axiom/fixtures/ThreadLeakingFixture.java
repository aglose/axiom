package dev.axiom.fixtures;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) that leaves a
 * non-daemon thread running, as a test with an executor or an HTTP client it never shuts down
 * does, and that says through a shutdown hook whether its JVM was allowed to exit in order.
 */
public class ThreadLeakingFixture {

    @Test
    public void leavesAThreadRunning() {
        String marker = System.getProperty("fixture.exit.marker");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Files.writeString(Path.of(marker), "exited in order");
            } catch (Exception ignored) {
                // the test that reads the marker fails
            }
        }));
        Thread left = new Thread(() -> {
            try {
                Thread.sleep(120_000L);
            } catch (InterruptedException ignored) {
                // never interrupted
            }
        }, "left-behind-by-a-test");
        left.setDaemon(false);
        left.start();
    }
}
