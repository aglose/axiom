package dev.axiom.dsl;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Phase 5A Opt-in Hermetic Unit Proof contract.
 *
 * <p>Tests annotated with {@code @UnitProof} run under pinned canonical environment defaults
 * (UTC timezone, {@code en_US} locale, deterministic {@link AxiomClock}) and enforce strict
 * purity: zero reflection taints and zero un-cleaned mutable static writes unless explicitly
 * opted in.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface UnitProof {
    /** Fixed initial epoch milliseconds for {@link AxiomClock}. */
    long fixedEpochMs() default 1_700_000_000_000L;

    /** Fixed PRNG seed for deterministic random generation. */
    long seed() default 42L;

    /** If false (default), any reflection taint fails the proof immediately. */
    boolean allowReflection() default false;
}
