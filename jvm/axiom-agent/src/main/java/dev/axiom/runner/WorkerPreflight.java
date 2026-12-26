package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;

/**
 * Finds the test tasks whose results under {@code axiom run} would mean nothing. Everything else is left to the launch:
 * the JVM names a bad flag or agent itself, and the failure is that task's alone.
 */
final class WorkerPreflight {
    private WorkerPreflight() {}

    /** Why the task's tests must not run here, or null when they can. */
    static String refusal(ModuleClasspath row) {
        String framework = row.launch().testFramework();
        if (framework != null && framework.contains("TestNG")) {
            // Its test methods would run without their @BeforeMethod
            return bad(row, "it uses TestNG, which axiomatic run does not support")
                    + " -I \"$(axiomatic path filter-init)\" -Daxiom.selected.file=<selection from axiomatic select --gradle-filter-out>";
        }
        if (row.launch().incompleteFields().contains("environment")) {
            return bad(row, "The export could not read the task's environment variables");
        }
        return null;
    }

    private static String bad(ModuleClasspath row, String reason) {
        return reason + ". Run the task with Gradle: gradle " + row.taskPath();
    }
}
