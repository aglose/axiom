package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** How work is cut into chunks and handed to forked workers. */
class WorkerSchedulingTest {

    private static AxiomRunner.TestSpec spec(String cls, String method, long ms) {
        return new AxiomRunner.TestSpec(cls, method, ms * 1_000L);
    }

    @Test
    void slowClassesGetTheirOwnChunkInsteadOfSharingOne() {
        // The shape that made one chunk take 22 s of a 22 s run: a few slow classes, many fast ones
        List<AxiomRunner.TestSpec> specs = new ArrayList<>();
        specs.add(spec("SlowA", "t", 8_800));
        specs.add(spec("SlowB", "t", 4_100));
        specs.add(spec("SlowC", "t", 2_400));
        for (int i = 0; i < 60; i++) specs.add(spec("Fast" + i, "t", 10));
        Map<String, List<AxiomRunner.TestSpec>> byModule = new TreeMap<>(Map.of(":shared", specs));

        List<AxiomRunner.ModuleChunk> chunks = AxiomRunner.planChunks(byModule, 8);

        long longest = chunks.stream().mapToLong(AxiomRunner.ModuleChunk::totalUs).max().orElseThrow();
        assertEquals(8_800_000L, longest, "no chunk may be longer than the slowest single class");
        Set<String> seen = new HashSet<>();
        for (AxiomRunner.ModuleChunk c : chunks) {
            Set<String> classes = new HashSet<>();
            for (AxiomRunner.TestSpec s : c.specs()) {
                classes.add(s.className());
                assertTrue(seen.add(s.id()), "every test is planned exactly once");
            }
            assertTrue(classes.size() <= 20, "class cap still holds");
        }
        assertEquals(63, seen.size());
        assertTrue(chunks.size() < 20, "fast classes are batched, not one chunk each: " + chunks.size());
    }

    @Test
    void unknownDurationsFallBackToTwentyClassesPerChunk() {
        List<AxiomRunner.TestSpec> specs = new ArrayList<>();
        for (int i = 0; i < 45; i++) specs.add(new AxiomRunner.TestSpec("C" + i, "t", 1_000L));
        List<AxiomRunner.ModuleChunk> chunks = AxiomRunner.planChunks(new TreeMap<>(Map.of(":m", specs)), 8);
        assertEquals(3, chunks.size());
    }

    @Test
    void aWorkerStaysOnItsModuleAndOthersStartUntouchedModulesFirst() {
        List<AxiomRunner.ModuleChunk> chunks = List.of(
                new AxiomRunner.ModuleChunk(":big", List.of(spec("B1", "t", 900)), 900_000L, 0),
                new AxiomRunner.ModuleChunk(":big", List.of(spec("B2", "t", 800)), 800_000L, 0),
                new AxiomRunner.ModuleChunk(":big", List.of(spec("B3", "t", 700)), 700_000L, 0),
                new AxiomRunner.ModuleChunk(":small", List.of(spec("S1", "t", 100)), 100_000L, 0));
        AxiomRunner.ChunkScheduler scheduler = new AxiomRunner.ChunkScheduler(chunks);

        AxiomRunner.ModuleChunk w1 = scheduler.next(null);
        assertEquals(":big", w1.moduleId(), "largest module first");
        assertEquals(900_000L, w1.totalUs(), "its longest chunk first");

        // 1.5 s left on :big with one worker (0.75 s per worker if joined) still beats 0.1 s on :small
        assertEquals(":big", scheduler.next(null).moduleId());
        // 0.7 s left on :big shared by three would be 0.23 s per worker; :small is untouched but tiny
        assertEquals(":big", scheduler.next(":big").moduleId(), "a worker keeps the module it has loaded");
        assertEquals(":small", scheduler.next(":big").moduleId(), "then moves to what is left");
        assertNull(scheduler.next(":small"));
        assertNull(scheduler.next(":big"));
    }

    @Test
    void aRequeuedChunkIsHandedOutAgainAsOneChunkPerClass() {
        AxiomRunner.ModuleChunk crashed = new AxiomRunner.ModuleChunk(
                ":m", List.of(spec("A", "t1", 1), spec("A", "t2", 1), spec("B", "t", 1)), 3_000L, 0);
        AxiomRunner.ChunkScheduler scheduler = new AxiomRunner.ChunkScheduler(List.of(crashed));
        assertEquals(crashed, scheduler.next(null));
        assertNull(scheduler.next(":m"));

        scheduler.requeue(AxiomRunner.splitByClass(crashed));
        AxiomRunner.ModuleChunk first = scheduler.next(null);
        AxiomRunner.ModuleChunk second = scheduler.next(":m");
        assertEquals(List.of("A", "A"), first.specs().stream().map(AxiomRunner.TestSpec::className).toList());
        assertEquals(List.of("B"), second.specs().stream().map(AxiomRunner.TestSpec::className).toList());
        assertEquals(1, first.attempt());
        assertNull(scheduler.next(":m"));
    }

    @Test
    void memoryPermitsCoverHeapPlusOverheadAndTheHeavyHeapFollowsTheGradleTask() {
        long gib = 1024L * 1024L * 1024L;
        AxiomRunner.MemoryPlan plan = AxiomRunner.MemoryPlan.of(10, "1g", "4g", 15 * gib);
        assertEquals(1536, plan.normalMb(), "1g heap + 512m outside the heap");
        assertEquals(15 * 1024, plan.totalMb());
        assertEquals(4608, plan.permitsFor("4g"));

        assertEquals("4g", plan.heavyHeapFor(""), "no heap in the manifest: the default");
        assertEquals("4g", plan.heavyHeapFor("2g"), "a smaller Gradle heap does not shrink it");
        assertEquals("6144m", plan.heavyHeapFor("6g"), "the module's Gradle test task asks for more");
        // never more than the budget holds, with a heavy worker's larger outside memory (an eighth of its heap) counted
        assertEquals("13653m", plan.heavyHeapFor("64g"));
        assertTrue(plan.heavyPermitsFor(plan.heavyHeapFor("64g")) <= 15 * 1024);

        // --threads and --worker-heap past the budget are honoured, and one heavy worker always fits
        assertEquals(15 * 2560, AxiomRunner.MemoryPlan.of(15, "2g", "4g", 10 * gib).totalMb());
        assertEquals(4608, AxiomRunner.MemoryPlan.of(1, "1g", "4g", -1L).totalMb());
        // A heavy heap below the worker heap is not a heavy heap
        assertEquals("2g", AxiomRunner.MemoryPlan.of(4, "2g", "1g", -1L).heavyHeap());
    }
}
