package dev.axiom.dsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Locale;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(AxiomProofExtension.class)
class AxiomDslTest {

    interface PriceRepo {
        int fetchCents(String sku);
    }

    @Test
    @UnitProof(fixedEpochMs = 1_750_000_000_000L, seed = 99L)
    void unitProofPinsClockTimezoneLocaleAndRandomDeterministically() {
        assertEquals("UTC", TimeZone.getDefault().getID());
        assertEquals(Locale.US, Locale.getDefault());
        assertEquals(1_750_000_000_000L, AxiomProofExtension.clock().millis());
        AxiomProofExtension.clock().advanceMillis(5_000L);
        assertEquals(1_750_000_005_000L, AxiomProofExtension.clock().millis());
        assertEquals(new java.util.Random(99L).nextInt(), AxiomProofExtension.random().nextInt());
    }

    @Test
    @UnitProof
    void axiomFakesStubsAndRecordsWithoutByteBuddy() {
        var builder = AxiomFakes.fake(PriceRepo.class)
                .on("fetchCents", args -> "pro".equals(args[0]) ? 10000 : 500);
        PriceRepo repo = builder.build();

        assertEquals(10000, repo.fetchCents("pro"));
        assertEquals(500, repo.fetchCents("basic"));
        assertEquals(2, builder.invocations().size());
        assertEquals("fetchCents", builder.invocations().get(0).methodName());
        assertEquals("pro", builder.invocations().get(0).args().get(0));
    }

    @Test
    void axiomFakesRejectsConcreteClassesToPreventByteBuddyBloat() {
        assertThrows(IllegalArgumentException.class, () -> AxiomFakes.fake(String.class));
    }
}
