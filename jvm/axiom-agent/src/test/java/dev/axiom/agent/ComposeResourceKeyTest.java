package dev.axiom.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Which generated Compose resource methods stand for a resource key ({@code R:compose:<key>}). */
class ComposeResourceKeyTest {

    @Test
    void accessorsAndTheInitializersOfTheirLazyValuesNameTheSameKey() {
        assertEquals("rate_label", AxiomClassTransformer.composeResourceKey("getRate_label"));
        assertEquals("rate_label", AxiomClassTransformer.composeResourceKey("rate_label_delegate$lambda$0"));
        assertEquals("rate_label", AxiomClassTransformer.composeResourceKey("init_rate_label"));
    }

    @Test
    void otherGeneratedMethodsNameNoKey() {
        assertNull(AxiomClassTransformer.composeResourceKey("_collectCommonMainString0Resources"));
        assertNull(AxiomClassTransformer.composeResourceKey("<clinit>"));
        assertNull(AxiomClassTransformer.composeResourceKey("get"));
    }

    @Test
    void theInitializerOfAKeyThatStartsWithGetIsNotAnAccessor() {
        assertEquals("get_started", AxiomClassTransformer.composeResourceKey("get_started_delegate$lambda$0"));
        assertFalse(AxiomClassTransformer.isComposeAccessor("get_started_delegate$lambda$0"));
        assertTrue(AxiomClassTransformer.isComposeAccessor("getGet_started"));
    }

    @Test
    void onlyTextResourcesAreRecordedByKey() {
        // A drawable's or a font's bytes are not hashed per key: its initializer stays code
        assertTrue(AxiomClassTransformer.isComposeStringResource("()Lorg/jetbrains/compose/resources/StringResource;"));
        assertTrue(AxiomClassTransformer.isComposeStringResource("()Lorg/jetbrains/compose/resources/StringArrayResource;"));
        assertFalse(AxiomClassTransformer.isComposeStringResource("()Lorg/jetbrains/compose/resources/DrawableResource;"));
        assertFalse(AxiomClassTransformer.isComposeStringResource("()Lorg/jetbrains/compose/resources/FontResource;"));
    }

    @Test
    void methodsD8MovedOffAnInterfaceNameTheCompiledMethod() {
        assertEquals("M:demo/Shape#area(I)V",
                AxiomClassTransformer.compiledMethodAtom("demo/Shape$-CC", "$default$area", "(Ldemo/Shape;I)V"));
        assertEquals("M:demo/Shape#of(I)Ldemo/Shape;",
                AxiomClassTransformer.compiledMethodAtom("demo/Shape$-CC", "of", "(I)Ldemo/Shape;"));
        assertEquals("M:demo/Shape#area(I)V",
                AxiomClassTransformer.compiledMethodAtom("demo/Shape", "area", "(I)V"));
    }
}
