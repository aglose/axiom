package dev.axiom.hash;

import static dev.axiom.hash.SharedJarFixture.*;
import static dev.axiom.hash.TaskEnvironmentAnalysis.ChangeCategory.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.cli.AxiomMain;
import dev.axiom.hash.TaskEnvironmentAnalysis.ChangeCategory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.objectweb.asm.ClassReader;

class ProactiveSelectivityRegressionTest {
    private static final String CONSUMER = """
            package demo;
            public class %s {
                public Object result;
                @org.junit.Test public void value() { result = new Core().value(); }
                @org.junit.Test public void other() { result = new Core().other(); }
                @org.junit.Test public void unrelated() { result = 42; }
            }
            """;

    private enum Scope { NONE, VALUE, CORE, TASK }

    private enum Edit {
        FIRST_CONST(BASE, FACADE, Scope.NONE, JAR_INVENTORY, "demo/CoreKt"),
        LAST_CONST(FACADE, BASE, Scope.NONE, JAR_INVENTORY, "demo/CoreKt"),
        SECOND_CONST(FACADE, FACADE + "private const val EXTRA = 2", Scope.NONE),
        EDIT_CONST(FACADE, FACADE.replace("FLAG = 1", "FLAG = 2"), Scope.NONE),
        SUSPEND_JOB(BASE, SUSPEND, Scope.CORE, JAR_INVENTORY, "demo/Core$job$1"),
        LAMBDA_JOB(BASE, LAMBDA, Scope.CORE, JAR_INVENTORY, "demo/Core$job$1"),
        STALE_LAMBDA(LAMBDA, BASE, Scope.TASK, JAR_INVENTORY, "demo/Core$job$1"),
        REMOVE_SUSPEND(SUSPEND, BASE, Scope.CORE, JAR_INVENTORY, "demo/Core$job$1"),
        REMOVE_LAMBDA(LAMBDA, BASE, Scope.CORE, JAR_INVENTORY, "demo/Core$job$1"),
        PRIVATE_HELPER(BASE, member("private fun helper() = 3").replace("value() = 1", "value() = helper()"),
                Scope.CORE),
        BODY(BASE, BASE.replace("value() = 1", "value() = 3"), Scope.VALUE),
        COMMENT(BASE, BASE.replace("fun value()", "// comment\n\n      fun value()"), Scope.NONE),
        PUBLIC_CLASS(BASE, BASE + "public class Added", Scope.TASK, JAR_INVENTORY, "demo/Added"),
        // The synthetic enum switch table is neither a private-only facade nor an enclosed lambda.
        WHEN(BASE, member("fun choose(c: Choice) = when(c) { Choice.A -> 1; Choice.B -> 2 }"),
                Scope.TASK, JAR_INVENTORY, "demo/Core$WhenMappings"),
        RESOURCE_ADDED(BASE, BASE, Scope.TASK, JAR_RESOURCES, null),
        MANIFEST_EDIT(BASE, BASE, Scope.TASK, JAR_MANIFEST, null),
        DELETE_CLASS(BASE, BASE, Scope.TASK, JAR_INVENTORY, "demo/Core");

        final String before;
        final String after;
        final Scope scope;
        final ChangeCategory category;
        final String changedClass;

        Edit(String before, String after, Scope scope) {
            this(before, after, scope, null, null);
        }

        Edit(String before, String after, Scope scope, ChangeCategory category, String changedClass) {
            this.before = before;
            this.after = after;
            this.scope = scope;
            this.category = category;
            this.changedClass = changedClass;
        }
    }

    @ParameterizedTest
    @EnumSource(Edit.class)
    void selectBothConsumers(Edit edit, @TempDir Path root) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(edit.before);
        fixture.addConsumer("app", "AppTest", CONSUMER.formatted("AppTest"));
        fixture.addConsumer("featureB", "FeatureBTest", CONSUMER.formatted("FeatureBTest"));
        var before = fixture.snapshot(Map.of());
        assertEquals(6, before.size());
        assertTrue(fixture.select().toRun().isEmpty(), "Baseline must be fully sealed");

        var entries = fixture.compileLooseOutputs(edit.after);
        switch (edit) {
            case REMOVE_SUSPEND, REMOVE_LAMBDA, LAST_CONST ->
                    Files.delete(fixture.repo.resolve("core/build/classes/kotlin/debug/" + edit.changedClass + ".class"));
            case RESOURCE_ADDED -> entries.put(RESOURCE, new byte[] {1});
            case MANIFEST_EDIT -> entries.put(MANIFEST, manifest(2));
            case DELETE_CLASS -> entries.remove("demo/Core.class"); // Keep the loose output.
            case SUSPEND_JOB, LAMBDA_JOB -> assertEquals(edit == Edit.SUSPEND_JOB
                            ? "kotlin/coroutines/jvm/internal/SuspendLambda" : "kotlin/jvm/internal/Lambda",
                    new ClassReader(entries.get(edit.changedClass + ".class")).getSuperName());
            default -> {}
        }
        writeJar(fixture.coreJar, entries);
        var after = fixture.replay(Map.of());
        var selection = fixture.select();
        String diagnostic = edit + " taskChanges=" + selection.taskChanges() + " reasons=" + selection.reasons();
        assertEquals(before.keySet(), after.keySet(), diagnostic);
        for (String test : List.of("demo.AppTest", "demo.FeatureBTest")) {
            assertEquals(1, before.get(test + "#value"), diagnostic);
            assertEquals(2, before.get(test + "#other"), diagnostic);
            if (edit == Edit.BODY || edit == Edit.PRIVATE_HELPER) assertEquals(3, after.get(test + "#value"), diagnostic);
            if (edit == Edit.DELETE_CLASS) assertNotEquals(1, after.get(test + "#value"), diagnostic);
        }

        Set<String> expected = new TreeSet<>();
        for (String id : before.keySet()) {
            if (!before.get(id).equals(after.get(id))) {
                assertTrue(selection.toRun().contains(id), "Missed changed result for " + id + " " + diagnostic);
            }
            boolean run = switch (edit.scope) {
                case NONE -> false;
                case VALUE -> id.endsWith("#value");
                case CORE -> !id.endsWith("#unrelated");
                case TASK -> true;
            };
            if (run) expected.add(id);
        }
        assertEquals(expected, selection.toRun(), diagnostic);
        var skipped = new TreeSet<>(before.keySet());
        skipped.removeAll(expected);
        assertEquals(skipped, selection.toSkip(), diagnostic);
        assertEquals(edit.category == null ? 0 : 2, selection.taskChanges().size(), diagnostic);
        for (var detail : selection.taskChanges().values()) {
            assertEquals(edit.scope != Scope.TASK, detail.narrowed(), diagnostic);
            assertEquals(1, detail.changes().size(), diagnostic);
            var delta = detail.changes().get(0);
            assertEquals(edit.category, delta.category(), diagnostic);
            if (edit.changedClass != null) {
                assertEquals(List.of(edit.changedClass),
                        switch (edit) {
                            case DELETE_CLASS, LAST_CONST, REMOVE_SUSPEND, REMOVE_LAMBDA, STALE_LAMBDA -> delta.removedClasses();
                            default -> delta.addedClasses();
                        }, diagnostic);
            }
        }
    }

    @Test
    void onlyTestsWithRelevantLookupsRunAcrossConsumers(@TempDir Path root) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(BASE);
        var resources = writeJar(root.resolve("resources.jar"), Map.of(
                "META-INF/sample.kotlin_module", new byte[] {1}, "other.txt", new byte[] {2}));
        fixture.addConsumer("app", "AppTest", CONSUMER.formatted("AppTest").replace("public Object result;", """
                public Object result;
                @org.junit.Test public void services() {
                    result = java.util.ServiceLoader.load(Runnable.class, getClass().getClassLoader()).iterator().hasNext();
                }
                @org.junit.Test public void resource() {
                    result = getClass().getClassLoader().getResource("META-INF/sample.kotlin_module") != null;
                }
                @org.junit.Test public void otherResource() {
                    result = getClass().getClassLoader().getResource("other.txt") != null;
                }
                """), resources);
        fixture.addConsumer("featureB", "FeatureBTest", CONSUMER.formatted("FeatureBTest"));
        var before = fixture.snapshot(Map.of());
        assertEquals(9, before.size());
        assertEquals(Set.of(), fixture.select().toRun(), "Lookups must be sealed");
        var events = root.resolve("baseline/app.jsonl");
        Files.writeString(events, Files.readString(events).replace("\"rec_v\":2", "\"rec_v\":2,\"archunit_absent\":true"));
        AxiomMain.runSnapshot(fixture.repo, events.getParent(), fixture.golden, "android", null, true, fixture.manifest);
        fixture.install(FACADE);
        assertEquals(true, before.get("demo.AppTest#resource"));
        assertEquals(before, fixture.replay(Map.of()));
        var selected = fixture.select();
        assertEquals(Set.of("demo.AppTest#services", "demo.AppTest#resource"), selected.toRun(),
                () -> selected.reasons() + " " + selected.taskChanges());
        assertEquals(7, selected.toSkip().size());
    }

    @Test
    void removeNestedLambdaKeepsDirectClassLookup(@TempDir Path root) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(member("private fun job(): () -> () -> Int = { { 7 } }"));
        fixture.addConsumer("app", "AppTest", CONSUMER.formatted("AppTest").replace("public Object result;", """
                public Object result;
                @org.junit.Test public void nested() {
                    try {
                        Class.forName("demo.Core$job$1$1");
                        result = true;
                    } catch (ClassNotFoundException e) {
                        result = false;
                    }
                }
                """));
        var before = fixture.snapshot(Map.of());
        assertEquals(true, before.get("demo.AppTest#nested"));
        assertTrue(fixture.select().toRun().isEmpty());
        fixture.install(BASE);
        for (String name : List.of("Core$job$1", "Core$job$1$1")) {
            Files.delete(fixture.repo.resolve("core/build/classes/kotlin/debug/demo/" + name + ".class"));
        }
        assertEquals(false, fixture.replay(Map.of()).get("demo.AppTest#nested"));
        var selected = fixture.select();
        assertEquals(Set.of("demo.AppTest#value", "demo.AppTest#other", "demo.AppTest#nested"), selected.toRun(),
                () -> selected.reasons() + " " + selected.taskChanges());
        assertTrue(selected.reasons().get("demo.AppTest#nested").contains("H:demo/Core$job$1$1"));
    }
}
