package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** Which generated Compose resource methods stand for a resource key ({@code R:compose:<key>}). */
class ComposeResourceKeyTest {

    @Test
    void accessorsAndTheInitializersOfTheirLazyValuesNameTheSameKey() {
        assertEquals("fitness_part_biceps", AxiomClassTransformer.composeResourceKey("getFitness_part_biceps"));
        assertEquals("fitness_part_biceps", AxiomClassTransformer.composeResourceKey("fitness_part_biceps_delegate$lambda$0"));
        assertEquals("fitness_part_biceps", AxiomClassTransformer.composeResourceKey("init_fitness_part_biceps"));
    }

    @Test
    void otherGeneratedMethodsNameNoKey() {
        assertNull(AxiomClassTransformer.composeResourceKey("_collectCommonMainString0Resources"));
        assertNull(AxiomClassTransformer.composeResourceKey("<clinit>"));
        assertNull(AxiomClassTransformer.composeResourceKey("get"));
    }
}
