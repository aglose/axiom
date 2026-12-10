package dev.axiom.fixtures;

import org.junit.runner.Description;
import org.junit.runner.RunWith;
import org.junit.runner.Runner;
import org.junit.runner.notification.RunNotifier;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) whose tests exist
 * only through its runner, like an ArchUnit class with {@code @ArchTest} fields or a Cucumber
 * class: it has no {@code @Test} method at all.
 */
@RunWith(RunWithOnlyFixture.RulesRunner.class)
public class RunWithOnlyFixture {

    public static final class RulesRunner extends Runner {
        private final Class<?> testClass;

        public RulesRunner(Class<?> testClass) {
            this.testClass = testClass;
        }

        @Override
        public Description getDescription() {
            Description suite = Description.createSuiteDescription(testClass);
            suite.addChild(Description.createTestDescription(testClass, "rule_one"));
            suite.addChild(Description.createTestDescription(testClass, "rule_two"));
            return suite;
        }

        @Override
        public void run(RunNotifier notifier) {
            for (Description d : getDescription().getChildren()) {
                notifier.fireTestStarted(d);
                notifier.fireTestFinished(d);
            }
        }
    }
}
