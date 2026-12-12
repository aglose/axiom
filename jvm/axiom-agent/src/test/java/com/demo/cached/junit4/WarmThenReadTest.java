package com.demo.cached.junit4;

import static org.junit.Assert.assertEquals;

import com.demo.cached.PriceList;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/**
 * JUnit 4 fixture, run only in a forked JVM by {@code JUnit4StaticInitializerEndToEndTest}:
 * the first test initializes the class and asserts nothing, the second only reads the value.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class WarmThenReadTest {
    @Test
    public void aWarm() {
        int ignored = PriceList.TOTAL;
    }

    @Test
    public void bReader() {
        assertEquals(7, PriceList.TOTAL);
    }
}
