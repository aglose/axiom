package dev.axiom.apksim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApksimBridgeTest {

    @Test
    void parsesGzippedApksimDepsNarrowsByBytecodeAndHandlesFallback(@TempDir Path temp) throws Exception {
        String depsJson = """
                {
                  "classes": ["com/app/HomeScreen", "com/app/SettingsScreen", "com/app/SharedTheme"],
                  "tests": {
                    "com.app.HomeUiTest#opensHome": [0, 2],
                    "com.app.HomeUiTest#tapsCard": [0, 2],
                    "com.app.SettingsUiTest#togglesDark": [1, 2]
                  }
                }
                """;
        Path depsGz = temp.resolve("deps.json.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(depsGz))) {
            out.write(depsJson.getBytes(StandardCharsets.UTF_8));
        }

        ApksimBridge.ApksimDeps deps = ApksimBridge.readDeps(depsGz);
        assertEquals(3, deps.classes().size());
        assertEquals(Set.of("com/app/HomeScreen", "com/app/SharedTheme"), deps.testToClasses().get("com.app.HomeUiTest#opensHome"));

        Map<String, String> base = Map.of(
                "M:com/app/HomeScreen#render()V", "h1",
                "M:com/app/SettingsScreen#toggle()V", "h2",
                "ENV:robolectric", "env1");

        // 1. Comment/formatting no-op -> 0 UI tests selected!
        ApksimBridge.ApksimSelection noOp = ApksimBridge.selectFromAtoms(base, base, deps);
        assertFalse(noOp.fullSuiteFallback());
        assertTrue(noOp.selectedTests().isEmpty());
        assertEquals(3, noOp.skippedTests().size());
        assertEquals("", noOp.amInstrumentClassArg());

        // 2. Edit ONLY HomeScreen -> selects both HomeUiTest methods (collapsed to class!) and skips SettingsUiTest!
        Map<String, String> editHome = Map.of(
                "M:com/app/HomeScreen#render()V", "h1_v2",
                "M:com/app/SettingsScreen#toggle()V", "h2",
                "ENV:robolectric", "env1");
        ApksimBridge.ApksimSelection homeSel = ApksimBridge.selectFromAtoms(base, editHome, deps);
        assertFalse(homeSel.fullSuiteFallback());
        assertEquals(Set.of("com.app.HomeUiTest#opensHome", "com.app.HomeUiTest#tapsCard"), homeSel.selectedTests());
        assertEquals(Set.of("com.app.SettingsUiTest#togglesDark"), homeSel.skippedTests());
        assertEquals("com.app.HomeUiTest", homeSel.amInstrumentClassArg());

        // 3. Manifest edit (ENV:robolectric) -> conservative full-suite fallback (0 false negatives!)
        Map<String, String> editManifest = Map.of(
                "M:com/app/HomeScreen#render()V", "h1",
                "M:com/app/SettingsScreen#toggle()V", "h2",
                "ENV:robolectric", "env2");
        ApksimBridge.ApksimSelection fb = ApksimBridge.selectFromAtoms(base, editManifest, deps);
        assertTrue(fb.fullSuiteFallback());
        assertEquals(3, fb.selectedTests().size());
        assertTrue(fb.skippedTests().isEmpty());
    }
}
