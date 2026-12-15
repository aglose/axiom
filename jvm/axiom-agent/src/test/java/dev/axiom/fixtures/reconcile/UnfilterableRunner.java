package dev.axiom.fixtures.reconcile;

import org.junit.runner.Description;
import org.junit.runner.Runner;
import org.junit.runner.notification.RunNotifier;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.InitializationError;

/** A runner that cannot be filtered: it always runs the whole class. */
public class UnfilterableRunner extends Runner {
    private final Runner delegate;

    public UnfilterableRunner(Class<?> testClass) throws InitializationError {
        this.delegate = new BlockJUnit4ClassRunner(testClass);
    }

    @Override
    public Description getDescription() {
        return delegate.getDescription();
    }

    @Override
    public void run(RunNotifier notifier) {
        delegate.run(notifier);
    }
}
