package dev.axiom.hash;

import static dev.axiom.hash.SharedJarFixture.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KotlinRemovalTest {
    private static final String TEST = """
            package demo;
            public class %s {
                public Object result;
                @org.junit.Test public void pure() { result = 42; }
            }
            """;
    private static final String GENERATED = "demo/Core$job$1.class";

    @TempDir Path root;

    private SharedJarFixture baseline(Path... extra) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(LAMBDA);
        fixture.addConsumer("app", "AppTest", TEST.formatted("AppTest"), extra);
        fixture.snapshot(Map.of());
        return fixture;
    }

    private static void removeLambda(SharedJarFixture fixture) throws Exception {
        fixture.install(BASE);
        Files.delete(fixture.repo.resolve("core/build/classes/kotlin/debug").resolve(GENERATED));
    }

    @Test void versionOneInventoryCannotProveARemoval() throws Exception {
        var fixture = baseline();
        var before = AxiomMain.readGolden(fixture.golden);
        var legacy = new TreeMap<>(before.atoms());
        legacy.keySet().removeIf(k -> k.startsWith(TaskEnvironments.TENV_ENTRY_PREFIX));
        var inventory = TaskEnvironments.readEntryInventory(TaskEnvironments.EntryKind.REPO_MOD_JAR, fixture.coreJar);
        legacy.putAll(TaskEnvironmentAnalysis.encodeAllMetadata(Map.of(), Map.of("core/build/libs/core.jar", inventory)));
        Path old = root.resolve("legacy.axb");
        AxiomBinaryStore.writeBinary(old, new AxiomMain.GoldenStore(legacy, before.tests()));
        Path packed = root.resolve("current.axb");
        AxiomBinaryStore.writeBinary(packed, before);
        removeLambda(fixture);

        var rows = AxiomRunner.readManifest(fixture.manifest);
        var original = AxiomMain.computeSelection(fixture.repo, old, "android", rows);
        assertEquals(Set.of("demo.AppTest#pure"), original.toRun());
        assertTrue(original.taskChanges().get("TASK:app:test").narrowingStatus().contains("without verified"));
        assertTrue(AxiomMain.computeSelection(fixture.repo, packed, "android", rows).toRun().isEmpty());
    }

    @Test void deletionExposingADifferentDefinitionCannotNarrow() throws Exception {
        Path other = writeJar(root.resolve("other.jar"), Map.of(GENERATED,
                new SharedJarFixture(root).compileCore(SUSPEND).get(GENERATED)));
        var fixture = baseline(other);
        removeLambda(fixture);
        var result = fixture.select();
        assertEquals(Set.of("demo.AppTest#pure"), result.toRun());
        var reason = result.taskChanges().get("TASK:app:test").narrowingStatus();
        assertTrue(reason.contains("shadow"), reason);
    }

    @Test void lookupInAnotherTaskDoesNotVetoEveryConsumer() throws Exception {
        var fixture = baseline();
        fixture.addConsumer("feature", "FeatureTest", TEST.formatted("FeatureTest"));
        var witnesses = root.resolve("baseline");
        Files.writeString(witnesses.resolve("feature.jsonl"),
                """
                {"test":"demo.FeatureTest#pure","passed":true,"sealed":true,"rec_v":2,"atoms":["H:demo/FeatureTest"],"taints":[],"lookups":["SVC|demo.Service||FeatureTest#pure"],"duration_us":1}
                """);
        AxiomMain.runSnapshot(fixture.repo, witnesses, fixture.golden, "android", null, true, fixture.manifest);
        removeLambda(fixture);
        var result = fixture.select();
        assertEquals(Set.of("demo.FeatureTest#pure"), result.toRun());
        assertTrue(result.taskChanges().get("TASK:app:test").narrowed());
        assertTrue(result.taskChanges().get("TASK:feature:test").narrowingStatus().contains("ServiceLoader"));
    }
}
