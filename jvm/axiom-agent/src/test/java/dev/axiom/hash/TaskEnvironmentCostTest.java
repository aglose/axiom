package dev.axiom.hash;

import static dev.axiom.hash.SharedJarFixture.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class TaskEnvironmentCostTest {
    // Allow some variation in DEFLATE output while staying comfortably over one 24K chunk.
    private static final int LARGE = 5120;
    private static final int SMALL = 512;
    private static final double MAX_BYTES_PER_CLASS = 7.5;
    private static final String CONSUMER = """
            package demo;
            public class %s {
                public int result;
                @org.junit.Test public void read() { result = new Core().value(); }
            }
            """;

    @Test
    void boundedMetadataAndLazyCleanSelectThenShrinkInventory(@TempDir Path root) throws Exception {
        var fixture = new SharedJarFixture(root);
        fixture.install(BASE);
        Path large = fixture.repo.resolve("catalog/build/libs/catalog.jar");
        Path small = fixture.repo.resolve("common/build/libs/common.jar");
        var catalog = generateModule(large, "catalog", LARGE);
        generateModule(small, "common", SMALL);
        fixture.addConsumer("app", "AppTest", CONSUMER.formatted("AppTest"), large, small);
        fixture.addConsumer("featureB", "FeatureBTest", CONSUMER.formatted("FeatureBTest"), large, small);
        fixture.snapshot(Map.of());
        var baseline = AxiomMain.readGolden(fixture.golden);

        // Count the actual on-disk AXG records, including keys, chunk headers, Base64 and newlines.
        long bytes;
        try (var lines = Files.lines(fixture.golden)) {
            bytes = lines.filter(line -> line.startsWith("A\tTENV_"))
                    .mapToLong(line -> line.getBytes(StandardCharsets.UTF_8).length + 1L).sum();
        }
        // About 6.4 bytes/class with prefix compression and DEFLATE. Storing full names
        // before DEFLATE alone exceeds this budget even with the same repeated package.
        assertTrue(bytes > 0 && bytes < MAX_BYTES_PER_CLASS * (LARGE + SMALL),
                "TENV metadata used " + bytes + " bytes for " + (LARGE + SMALL) + " generated classes");
        String prefix = TaskEnvironments.TENV_ENTRY_PREFIX
                + AxiomProbes.encodeField("catalog/build/libs/catalog.jar") + "|";
        assertTrue(baseline.atoms().keySet().stream().filter(k -> k.startsWith(prefix)).count() > 1,
                "Catalog must span multiple chunks");
        assertEquals(2, baseline.atoms().keySet().stream().filter(k -> k.startsWith(TaskEnvironments.TENV_TASK_PREFIX)).count());

        var rows = AxiomRunner.readManifest(fixture.manifest);
        var stats = AxiomCanonicalHasher.hashRepositoryWithStats(fixture.repo, "android");
        assertTrue(stats.classFileCount() >= LARGE + SMALL);
        var clean = TaskEnvironments.computeDetailed(fixture.repo, rows,
                stats.looseClassByteHashes(), stats.looseFileByteHashes(), false);
        assertTrue(clean.entrySnapshots().isEmpty(), "Clean select retained per-entry class inventories");
        assertEquals(2, clean.taskSnapshots().size());
        for (var task : clean.taskSnapshots().values()) {
            assertEquals(3, task.entries().stream()
                    .filter(e -> e.kind() == TaskEnvironments.EntryKind.REPO_MOD_JAR).count());
        }
        var selection = fixture.select();
        assertTrue(selection.taskChanges().isEmpty());
        assertTrue(selection.toRun().isEmpty());
        assertEquals(baseline.tests().keySet(), selection.toSkip());

        // A packaging-only change forces lazy decoding. Compare every name, including the tail chunk.
        var keep = catalog.pollFirstEntry();
        writeJar(large, Map.of(keep.getKey(), keep.getValue()));
        var removed = catalog.keySet().stream().map(k -> k.substring(0, k.length() - ".class".length())).toList();
        var changed = fixture.select();
        assertEquals(baseline.tests().keySet(), changed.toRun());
        assertEquals(2, changed.taskChanges().size());
        for (var task : changed.taskChanges().values()) {
            assertEquals(1, task.changes().size());
            assertEquals(removed, task.changes().get(0).removedClasses());
        }

        Path headFile = root.resolve("small.axg");
        AxiomMain.runSnapshot(fixture.repo, root.resolve("baseline"), headFile, "android", null, true, fixture.manifest);
        var head = AxiomMain.readGolden(headFile);
        assertEquals(1, head.atoms().keySet().stream().filter(k -> k.startsWith(prefix)).count());
        Path delta = root.resolve("shrink.axd");
        AxiomBinaryStore.writeDelta(delta, AxiomBinaryStore.computeDelta("base", "head", baseline, head));
        assertEquals(head, AxiomBinaryStore.applyDelta(baseline, AxiomBinaryStore.readDelta(delta)));
    }

    private static TreeMap<String, byte[]> generateModule(Path jar, String module, int count) throws Exception {
        Path classes = jar.getParent().getParent().resolve("classes/java/main");
        var entries = new TreeMap<String, byte[]>();
        for (int i = 0; i < count; i++) {
            // Long shared prefixes plus a deterministic, poorly compressible generated suffix.
            String name = "com/example/" + module + "/data/internal/generated/Model_" + Integer.toHexString(i * 0x9e3779b9);
            var writer = new ClassWriter(0);
            writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            Path file = classes.resolve(name + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
            entries.put(name + ".class", bytes);
        }
        writeJar(jar, entries);
        return entries;
    }
}
