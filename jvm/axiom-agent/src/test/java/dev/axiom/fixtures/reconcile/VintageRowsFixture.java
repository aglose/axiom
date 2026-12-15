package dev.axiom.fixtures.reconcile;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collection;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/** Rows 1 and 2: t passes for row 1 and fails for row 2; u passes. */
@RunWith(Parameterized.class)
public class VintageRowsFixture {

    @Parameterized.Parameters
    public static Collection<Object[]> rows() {
        return Arrays.asList(new Object[][] {{1}, {2}});
    }

    private final int x;

    public VintageRowsFixture(int x) {
        this.x = x;
    }

    @Test
    public void t() {
        assertEquals(1, x);
    }

    @Test
    public void u() {}
}
