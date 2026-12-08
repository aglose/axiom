package dev.axiom.dsl;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/** Deterministic virtual clock for {@link UnitProof} tests (zero wall-clock drift). */
public final class AxiomClock extends Clock {

    private final AtomicLong epochMillis;
    private final ZoneId zone;

    public AxiomClock(long initialEpochMs) {
        this(initialEpochMs, ZoneOffset.UTC);
    }

    public AxiomClock(long initialEpochMs, ZoneId zone) {
        this.epochMillis = new AtomicLong(initialEpochMs);
        this.zone = zone;
    }

    public void advanceMillis(long deltaMs) {
        epochMillis.addAndGet(deltaMs);
    }

    public void setEpochMillis(long newEpochMs) {
        epochMillis.set(newEpochMs);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new AxiomClock(epochMillis.get(), newZone);
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(epochMillis.get());
    }
}
