package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import java.util.Arrays;
import java.util.Collection;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/** Two rows with the same name: the first stops on an assumption, the second passes. */
@RunWith(Parameterized.class)
public class SameNameRowsFixture {

    @Parameterized.Parameters(name = "same")
    public static Collection<Object[]> rows() {
        return Arrays.asList(new Object[][] {{0}, {1}});
    }

    private final int p;

    public SameNameRowsFixture(int p) {
        this.p = p;
    }

    @Test
    public void row() {
        assumeTrue(p == 1);
    }
}
