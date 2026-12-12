package com.demo.cached.junit4;

import static org.junit.Assert.assertEquals;

import com.demo.cached.PriceIndex;
import com.demo.cached.PriceList;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/** JUnit 4 fixture: readers in another class than the one that initialized the value. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class OtherClassReaderTest {
    @Test
    public void readsTheIndex() {
        assertEquals(14, PriceIndex.DOUBLED);
    }

    @Test
    public void readsTheList() {
        assertEquals(7, PriceList.TOTAL);
    }
}
