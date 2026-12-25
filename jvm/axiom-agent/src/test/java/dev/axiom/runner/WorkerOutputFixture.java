package dev.axiom.runner;

/** Runs only in the forked JUnit 4 JVM used by WorkerFeaturesTest. */
public class WorkerOutputFixture {
    static boolean dirty;

    @org.junit.Test public void prints() {
        System.out.println("a & b < c\u0001");
        System.err.println("stderr");
    }

    @org.junit.Ignore @org.junit.Test public void skips() {}

    @org.junit.Test public void fails() {
        org.junit.Assert.fail("a < b & c");
    }

    @org.junit.Test public void pollutes() {
        dirty = true;
        System.setProperty("price.polluted", "true");
        Thread leaked = new Thread(() -> {
            try { Thread.sleep(20000); } catch (InterruptedException ignored) {}
        }, "price-fixture");
        leaked.setDaemon(true);
        leaked.start();
    }

    @org.junit.Test public void clean() {
        org.junit.Assert.assertFalse(dirty);
        org.junit.Assert.assertNull(System.getProperty("price.polluted"));
        org.junit.Assert.assertTrue(Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> "price-fixture".equals(t.getName())));
    }
}
