package dev.axiom.hash;

import static dev.axiom.hash.SharedJarFixture.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class NarrowingSoundnessOracleTest {
    private enum Mutation {
        ADD_FACADE(FACADE, "demo.CoreKt"),
        ADD_SUSPEND(SUSPEND, "demo.Core$job$1"),
        ADD_LAMBDA(LAMBDA, "demo.Core$job$1"),
        REMOVE_FACADE(BASE, "demo.CoreKt"),
        REMOVE_LAMBDA(BASE, "demo.Core$job$1"),
        REMOVE_SUSPEND(BASE, "demo.Core$job$1"),
        RENAME_JOB(SUSPEND.replace("job()", "later()"), "demo.Core$job$1"),
        SHADOW(FACADE, "demo.CoreKt"),
        ADD_RESOURCE(BASE, null),
        EDIT_MANIFEST(BASE, null);

        final String source;
        final String className;

        Mutation(String source, String className) {
            this.source = source;
            this.className = className;
        }

        String entry() {
            return switch (this) {
                case ADD_RESOURCE -> RESOURCE;
                case EDIT_MANIFEST -> MANIFEST;
                default -> className.replace('.', '/') + ".class";
            };
        }
    }

    // Stratify the seed: always exercise the changed targets, misses and stable hits, while
    // varying which resource and class observations coexist in the same task.
    static Stream<Arguments> scenarios() {
        var random = new Random(0x29_31L);
        var cases = Stream.<Arguments>builder();
        for (var edit : Mutation.values()) {
            var entries = new ArrayList<>(List.of(edit.entry(), "demo/Core.class", "absent.txt", "demo/Choice.class"));
            Collections.shuffle(entries, random);
            String target = edit.className == null ? "demo.CoreKt" : edit.className;
            for (String name : List.of(target, "demo.Core", "demo.Missing", "demo.Choice")) {
                cases.add(Arguments.of(edit, name, entries.remove(0)));
            }
        }
        return cases.build();
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void noChangedObservationMayBeSkipped(Mutation edit, String name, String entry, @TempDir Path root)
            throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(switch (edit) {
            case REMOVE_FACADE -> FACADE;
            case REMOVE_LAMBDA -> LAMBDA;
            case REMOVE_SUSPEND, RENAME_JOB -> SUSPEND;
            default -> BASE;
        });
        Path[] extra = {};
        if (edit == Mutation.SHADOW) {
            // The later dependency wins at baseline. The new facade has one field instead of two.
            var shadow = fixture.compileCore(FACADE + "private const val OTHER = 2");
            extra = new Path[] {writeJar(root.resolve("dependency.jar"),
                    Map.of("demo/CoreKt.class", shadow.get("demo/CoreKt.class")))};
        }
        try (var in = getClass().getResourceAsStream("LookupTest.java")) {
            fixture.addConsumer("app", "LookupTest", new String(in.readAllBytes(), StandardCharsets.UTF_8), extra);
        }
        Map<String, Object> inputs = Map.of("name", name, "entry", entry, "jar", fixture.coreJar);
        var before = fixture.snapshot(inputs);
        var entries = fixture.compileLooseOutputs(edit.source);
        boolean removes = edit == Mutation.REMOVE_LAMBDA || edit == Mutation.REMOVE_SUSPEND
                || edit == Mutation.REMOVE_FACADE || edit == Mutation.RENAME_JOB;
        if (removes) Files.delete(fixture.repo.resolve("core/build/classes/kotlin/debug").resolve(edit.entry()));
        if (edit == Mutation.ADD_RESOURCE) entries.put(RESOURCE, new byte[] {1, 2, 3});
        if (edit == Mutation.EDIT_MANIFEST) entries.put(MANIFEST, manifest(2026));
        writeJar(fixture.coreJar, entries);

        var after = fixture.replay(inputs);
        var selection = fixture.select();
        String diagnostic = edit + " name=" + name + " entry=" + entry + " taskChanges=" + selection.taskChanges()
                + " reasons=" + selection.reasons();
        assertEquals(10, before.size(), diagnostic);
        assertEquals(before.keySet(), after.keySet(), diagnostic);
        for (String id : before.keySet()) {
            if (!before.get(id).equals(after.get(id))) {
                assertTrue(selection.toRun().contains(id), () -> "Missed " + id + " " + diagnostic);
            }
        }

        // Non-vacuity: the changed bytes must actually reach each API, even on a warm JVM.
        if (name.equals(edit.className)) {
            for (String api : List.of("forName", "loadClass", "invoke", "descriptor")) {
                assertNotEquals(before.get("demo.LookupTest#" + api), after.get("demo.LookupTest#" + api), diagnostic);
            }
        }
        if (entry.equals(edit.entry())) {
            for (String api : List.of("zipStream", "jarUrl", "resources", "findResource")) {
                if (edit == Mutation.EDIT_MANIFEST && (api.equals("resources") || api.equals("findResource"))) continue;
                assertNotEquals(before.get("demo.LookupTest#" + api), after.get("demo.LookupTest#" + api), diagnostic);
            }
        }
        assertEquals(1, selection.taskChanges().size(), diagnostic);
        var detail = selection.taskChanges().values().iterator().next();
        boolean narrow = removes || edit == Mutation.ADD_FACADE || edit == Mutation.ADD_SUSPEND || edit == Mutation.ADD_LAMBDA;
        assertEquals(narrow, detail.narrowed(), diagnostic);
        assertEquals(narrow, selection.toSkip().contains("demo.LookupTest#pure"), diagnostic);
        if (narrow) {
            assertNotEquals(before.get("demo.LookupTest#size"), after.get("demo.LookupTest#size"), diagnostic);
            if (name.equals(edit.className)) {
                for (String api : List.of("forName", "loadClass")) {
                    String type = name.replace('.', '/');
                    // forName initializes an existing singleton before deletion. Its constructor
                    // and static initializer disappear along with the class header.
                    List<String> expected = edit == Mutation.REMOVE_LAMBDA && api.equals("forName")
                            ? List.of("H:" + type, "M:" + type + "#<clinit>()V", "M:" + type + "#<init>()V")
                            : List.of("H:" + type);
                    assertEquals(expected, selection.reasons().get("demo.LookupTest#" + api), diagnostic);
                }
            }
        }
        if (edit == Mutation.SHADOW) {
            // Even a precisely attributed resource lookup must not bypass the task-wide shadow check.
            assertTrue(detail.narrowingStatus().contains("shadowing"), diagnostic);
            assertEquals(before.keySet(), selection.toRun(), diagnostic);
        }
    }

    @Test
    void whoeverListsTheClassesSeesAnAddedLambda(@TempDir Path root) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(BASE);
        Files.createDirectories(fixture.repo.resolve("core/src/main"));
        try (var in = getClass().getResourceAsStream("ListingTest.java")) {
            fixture.addConsumer("app", "ListingTest", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        Map<String, Object> inputs = Map.of("jar", fixture.coreJar, "module", fixture.repo.resolve("core"));
        var before = fixture.snapshot(inputs);
        fixture.install(LAMBDA);

        var after = fixture.replay(inputs);
        var selection = fixture.select();
        var missed = new TreeSet<String>();
        for (String id : before.keySet()) {
            if (id.endsWith("#pure") || id.endsWith("#walkSources")) continue;
            assertNotEquals(before.get(id), after.get(id), id);
            if (!selection.toRun().contains(id)) missed.add(id);
        }
        assertEquals(Set.of(), missed);
        assertEquals(Set.of("demo.ListingTest#pure", "demo.ListingTest#walkSources"), selection.toSkip(),
                () -> "" + selection.taskChanges());
    }

    // The library's own walk: Kotlin's File.walk and JUnit's scan ask for one directory at a time
    @Test
    void aListingOfBuildOutputsIsRemembered(@TempDir Path repo) throws Exception {
        for (String dir : List.of("core/build/classes", "core/src/main", "core/.gradle", "tool/.gradle")) {
            Files.createDirectories(repo.resolve(dir));
        }
        Files.createDirectories(repo.resolve("maven/target/classes"));
        Files.writeString(repo.resolve("maven/pom.xml"), "<project/>");
        var index = new DynamicAtoms.RepoIndex(repo.toRealPath());
        for (String own : List.of("own", "")) {
            assertEquals(List.of("TREE:core", "DIR:build"), listing(index, "TREE", "core", own));
            assertEquals(List.of("TREE:.", "DIR:build"), listing(index, "TREE", ".", own));
            assertEquals(List.of("TREE:maven", "DIR:build"), listing(index, "TREE", "maven", own));
            assertEquals(List.of("TREE:core/src"), listing(index, "TREE", "core/src", own));
            assertEquals(List.of("TREE:tool"), listing(index, "TREE", "tool", own)); // no outputs, only state of Gradle
            assertEquals(List.of("DIR:core"), listing(index, "DIR", "core", own));
        }
        assertEquals(List.of("DIR:build"), listing(index, "DIR", "core/build/classes", ""));
        assertEquals(List.of("DIR:build"), listing(index, "TREE", "maven/target", ""));
        assertEquals(List.of(), listing(index, "DIR", "core/build/classes", "temp"));
    }

    private static List<String> listing(DynamicAtoms.RepoIndex index, String kind, String dir, String about) {
        var target = index.repo().resolve(dir).normalize().toString();
        var resolution = DynamicAtoms.resolve(new DynamicAtoms.Lookup(kind, target, about, "Test#t"), index);
        assertNull(resolution.unsealedReason());
        return resolution.atoms();
    }
}
