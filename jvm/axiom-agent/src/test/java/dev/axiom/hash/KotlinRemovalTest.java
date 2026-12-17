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

    @Test void unattributedLookupStillProtectsAllConsumers() throws Exception {
        var fixture = baseline();
        var golden = AxiomMain.readGolden(fixture.golden);
        removeLambda(fixture);
        var rows = AxiomRunner.readManifest(fixture.manifest);
        for (String key : Set.of("SVC:demo.Service", "RES:" + GENERATED)) {
            var atoms = new TreeMap<>(golden.atoms());
            atoms.put(key, "absent");
            Path old = root.resolve("unattributed.axb");
            AxiomBinaryStore.writeBinary(old, new AxiomMain.GoldenStore(atoms, golden.tests()));
            var result = AxiomMain.computeSelection(fixture.repo, old, "android", rows);
            assertFalse(result.taskChanges().get("TASK:app:test").narrowed(), key);
            assertEquals(Set.of("demo.AppTest#pure"), result.toRun(), key);
        }
    }

    @Test void dormantArchUnitRequiresPositiveEvidenceFromEveryExecution() throws Exception {
        Path jar = writeJar(root.resolve("archunit-1.0.1.jar"), Map.of(
                "com/tngtech/archunit/core/importer/ClassFileImporter.class", new byte[] {1}));
        var fixture = baseline(jar);
        Path witnesses = root.resolve("baseline");
        Path events = witnesses.resolve("app.jsonl");
        String old = Files.readString(events);
        String observed = old.replace("\"rec_v\":2", "\"rec_v\":2,\"archunit_absent\":true");
        Files.writeString(events, observed);
        Path proof = root.resolve("proof.axg");
        AxiomMain.runSnapshot(fixture.repo, witnesses, proof, "android", null, true, fixture.manifest);
        Files.writeString(witnesses.resolve("retry.jsonl"), old);
        Path mixed = root.resolve("mixed.axg");
        AxiomMain.runSnapshot(fixture.repo, witnesses, mixed, "android", null, true, fixture.manifest);
        removeLambda(fixture);
        var rows = AxiomRunner.readManifest(fixture.manifest);
        for (Path store : java.util.List.of(fixture.golden, mixed)) {
            var result = AxiomMain.computeSelection(fixture.repo, store, "android", rows);
            assertEquals(Set.of("demo.AppTest#pure"), result.toRun());
            assertTrue(result.taskChanges().get("TASK:app:test").narrowingStatus().contains("scanner"));
        }
        assertTrue(AxiomMain.computeSelection(fixture.repo, proof, "android", rows).toRun().isEmpty());
    }

    @Test void everyServiceObserverFollowsTheRawTaskEvenWhenItsNeighborCanSkip() throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(SUSPEND);
        String source = TEST.formatted("AppTest").replace("public Object result;", """
                public Object result;
                @org.junit.Test public void service() { result = 7; }
                """);
        fixture.addConsumer("app", "AppTest", source);
        fixture.snapshot(Map.of());
        var events = root.resolve("baseline/app.jsonl");
        var lines = new java.util.ArrayList<String>();
        for (String line : Files.readAllLines(events)) {
            if (line.contains("AppTest#service")) {
                line = line.replace("\"lookups\":[]", "\"lookups\":[\"SVC|demo.Service||AppTest#service\"]");
            }
            lines.add(line.replace("\"rec_v\":2", "\"rec_v\":2,\"archunit_absent\":true"));
        }
        Files.write(events, lines);
        AxiomMain.runSnapshot(fixture.repo, events.getParent(), fixture.golden, "android", null, true, fixture.manifest);
        removeLambda(fixture);
        var result = fixture.select();
        assertEquals(Set.of("demo.AppTest#service"), result.toRun());
        assertEquals(Set.of("demo.AppTest#pure"), result.toSkip());
        assertEquals(java.util.List.of("TASK:app:test"), result.reasons().get("demo.AppTest#service"));
    }

    @Test void deletingLambdaWithABrokenCallerSelectsTheActualFailure() throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(LAMBDA);
        fixture.addConsumer("app", "AppTest", TEST.formatted("AppTest").replace("public Object result;", """
                public Object result;
                @org.junit.Test public void value() { org.junit.Assert.assertEquals(1, new Core().value()); }
                """));
        fixture.snapshot(Map.of());
        fixture.install(BASE.replace("value() = 1", "value() = 3"));
        Files.delete(fixture.repo.resolve("core/build/classes/kotlin/debug").resolve(GENERATED));
        var selection = fixture.select();
        assertEquals(Set.of("demo.AppTest#value"), selection.toRun());
        assertEquals(Set.of("demo.AppTest#pure"), selection.toSkip());

        var task = AxiomRunner.readManifest(fixture.manifest).values().iterator().next();
        try (var loader = new java.net.URLClassLoader(task.urls().toArray(java.net.URL[]::new),
                getClass().getClassLoader())) {
            var suite = org.junit.runner.JUnitCore.runClasses(loader.loadClass("demo.AppTest"));
            assertEquals(2, suite.getRunCount());
            assertEquals(1, suite.getFailureCount());
            var failure = suite.getFailures().get(0);
            assertInstanceOf(AssertionError.class, failure.getException());
            var description = failure.getDescription();
            assertEquals(Set.of(description.getClassName() + "#" + description.getMethodName()), selection.toRun());
        }
    }
}
