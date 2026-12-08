package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AxiomRunnerSysPropsTest {

    @Test
    void readManifestDecodesFiveColumnRobolectricSysPropsAndSupportsLegacyFourColumn(@TempDir Path temp) throws Exception {
        Path modA = Files.createDirectories(temp.resolve("modA"));
        Path modB = Files.createDirectories(temp.resolve("modB"));
        String encodedProps = Base64.getEncoder().encodeToString(
                "robolectric.offline=true\nrobolectric.resourcesMode=BINARY\n".getBytes(StandardCharsets.UTF_8));

        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(
                manifest,
                ":modA\ttestDebugUnitTest\t" + modA + "\t" + modA + "\t" + encodedProps + "\n"
                        + ":modB\ttest\t" + modB + "\t" + modB + "\n");

        Map<String, AxiomRunner.ModuleClasspath> parsed = AxiomRunner.readManifest(manifest);
        assertEquals(2, parsed.size());
        assertEquals("true", parsed.get(":modA").systemProperties().get("robolectric.offline"));
        assertEquals("BINARY", parsed.get(":modA").systemProperties().get("robolectric.resourcesMode"));
        assertTrue(parsed.get(":modB").systemProperties().isEmpty());
    }
}
