package com.demo.cached;

/** Fills {@link Registry#value} from its own static initializer. */
public final class RegistryInstaller {
    static {
        Registry.value = RateFormula.rate(5);
    }

    private RegistryInstaller() {}

    public static void install() {}
}
