package dev.axiom.fixtures.reconcile;

import java.util.Arrays;
import java.util.Collection;
import org.junit.Assume;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/** Two parameter rows with the same name: every run of {@code assumes} stops on its assumption. */
@RunWith(Parameterized.class)
public class Junit4RowsFixture {

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> rows() {
        return Arrays.asList(new Object[][] {{"x"}, {"x"}});
    }

    public Junit4RowsFixture(String row) {}

    @Test
    public void assumes() {
        Assume.assumeTrue(false);
    }

    @Test
    @Ignore("on purpose")
    public void ignored() {
        throw new AssertionError("an ignored test must not run");
    }
}
