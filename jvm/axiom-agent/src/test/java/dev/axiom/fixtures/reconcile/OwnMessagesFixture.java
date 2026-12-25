package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Jupiter tests that each fail for a reason of their own. */
public class OwnMessagesFixture {
    @Test
    void wrongRate() {
        assertEquals("rate 5", "rate 7");
    }

    @Test
    void wrongPrice() {
        assertEquals("price 10", "price 12");
    }

    @ParameterizedTest
    @ValueSource(strings = {"summer", "winter", "spring"})
    void season(String name) {
        assertEquals("summer", name);
    }

    @Test
    void passes() {}

    @Nested
    class Closed {
        @BeforeAll
        static void open() {
            throw new IllegalStateException("shop closed");
        }

        @Test
        void sells() {}
    }
}
