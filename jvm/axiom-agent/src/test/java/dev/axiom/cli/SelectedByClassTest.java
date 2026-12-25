package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.hash.TaskEnvironments;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.runner.AxiomRunner.Launch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ids and manifest lines of TestNG, Spock and Kotest. scripts/test-engine-fallback.sh runs the real engines. */
class SelectedByClassTest {

    private static Launch launch(String... lines) {
        return Launch.decode(Base64.getEncoder().encodeToString(String.join("\n", lines).getBytes()));
    }

    @Test void theNameOfAClassIsAnId() {
        for (String id : List.of("prices.RateSpec", "RateSpec", "prices.Outer$RateSpec")) {
            var spec = AxiomRunner.parseTestSpec(id, 0);
            assertEquals(id, spec.className());
            assertEquals(id, spec.id());
        }
        for (String id : List.of("prices.RateTest#", "not a class", "prices/RateSpec")) assertNull(AxiomRunner.parseTestSpec(id, 0), id);
        assertEquals(List.of("prices.RateSpec", "prices.RateTest#adds a, b", "prices.FeeSpec"),
                AxiomRunner.splitTestIdList("prices.RateSpec, prices.RateTest#adds a, b,prices.FeeSpec"));
    }

    @Test void theManifestSaysWhichEnginesAreSelectedByClass() {
        assertEquals(Set.of(), launch("workingDir=/rates").enginesByClass());
        assertEquals(Set.of("kotest", "spock"), launch("classEngine=spock", "classEngine=kotest").enginesByClass());
        // An engine that the build does not run has no tests to select
        assertEquals(Set.of("kotest"),
                launch("classEngine=spock", "classEngine=kotest", "excludeEngine=spock").enginesByClass());
        assertEquals(Set.of("spock"),
                launch("classEngine=spock", "classEngine=kotest", "includeEngine=spock").enginesByClass());
        var testNg = launch("classEngine=testng", "testngOption=parallel=methods");
        assertEquals(testNg, Launch.decode(testNg.encode()));
    }

    @Test void howTheBuildConfiguresTestNgIsPartOfTheTask(@TempDir Path repo) throws Exception {
        Path classes = Files.createDirectories(repo.resolve("build/classes"));
        assertNotEquals(taskAtoms(repo, classes, "classEngine=testng", "testngOption=parallel=null"),
                taskAtoms(repo, classes, "classEngine=testng", "testngOption=parallel=methods"));
    }

    private static Map<String, String> taskAtoms(Path repo, Path classes, String... lines) throws Exception {
        var row = new AxiomRunner.ModuleClasspath(":rates", "test", repo, List.of(), List.of(classes.toString()), Map.of(), "",
                launch(lines), ":rates");
        var atoms = TaskEnvironments.computeDetailed(repo, Map.of(":rates", row), Map.of(), null, false, null, null).atoms();
        assertTrue(TaskEnvironments.hasTaskAtoms(atoms), atoms.toString());
        return atoms;
    }
}
