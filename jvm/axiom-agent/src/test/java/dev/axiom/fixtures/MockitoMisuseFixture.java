package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) with the two misuses
 * an adopter's suites had. Each misusing test passes; the test after it fails with Mockito's
 * report, which points back at the misuse. Run alone, the innocent tests pass.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class MockitoMisuseFixture {

    private final Runnable callback = mock(Runnable.class);

    @Test
    public void a_passes() {
        callback.run();
        verify(callback).run();
    }

    @Test
    public void b_verifyNamesNoCall() {
        verify(callback); // should be verify(callback).run()
    }

    @Test
    public void c_innocent() {
        callback.run();
        verify(callback).run();
    }

    @Test
    public void d_matcherInAssertion() {
        assertEquals(null, any()); // a matcher outside stubbing or verification
    }

    @Test
    public void e_innocent() {
        callback.run();
        verify(callback).run();
    }
}
