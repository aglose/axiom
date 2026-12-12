package com.demo.cached.junit4;

import static org.junit.Assert.assertEquals;

import com.demo.cached.PriceFloor;
import org.junit.Test;

/** JUnit 4 fixture: the control. Nothing it reads depends on the changed method. */
public class FloorControlTest {
    @Test
    public void readsTheFloor() {
        assertEquals(1, PriceFloor.FLOOR);
    }
}
