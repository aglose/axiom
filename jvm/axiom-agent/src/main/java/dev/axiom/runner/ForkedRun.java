package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ChunkScheduler;
import dev.axiom.runner.AxiomRunner.ClassLocation;
import dev.axiom.runner.AxiomRunner.MemoryPlan;
import dev.axiom.runner.AxiomRunner.ModuleChunk;
import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import dev.axiom.runner.AxiomRunner.RunSummary;
import dev.axiom.runner.AxiomRunner.TestSpec;
import dev.axiom.runner.WorkerLauncher.Worker;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One run of tests on forked worker JVMs.
 *
 * <p><b>One worker JVM per Gradle test task.</b> Tests are cut into time-balanced chunks
 * ({@link AxiomRunner#planChunks}) and handed out by a {@link ChunkScheduler} that keeps each
 * worker thread on the task it is on. A worker JVM is started by {@link WorkerLauncher} the
 * way Gradle starts that task's test JVM and serves only that task; when its thread moves to
 * another task it gets a new JVM. A task with {@code forkEvery} set gets a new JVM as often
 * as Gradle would give it one.
 *
 * <p><b>Worker deaths.</b> A worker JVM that dies (out of memory, {@code System.exit}, native
 * crash) is not a test result. The classes of its chunk are retried one per chunk on fresh
 * workers; a class that then kills its worker alone is a heavy class.
 *
 * <p><b>Heavy classes.</b> A class that needs more heap than a normal worker has runs alone on
 * a worker with the heavy heap: classes that use ArchUnit from the start, and classes that
 * killed a normal worker on their own. Only a class that also kills that worker is reported as
 * failed. The memory for the heavy heap is not set aside. Every worker JVM holds permits for
 * its heap while it is alive; a heavy class asks for its larger amount and, at their next
 * chunk boundary, as many normal workers as needed stop and wait until it is done.
 *
 * <p><b>Classes that fail after others.</b> Under Gradle a task's classes share a JVM too, but
 * in another order and in other company, so a class can fail here only because of what ran
 * before it in the same JVM (a leaked static, a Mockito matcher left on the thread). A class
 * that fails in a JVM that had already run other classes is therefore run once more, alone in
 * a fresh JVM, and that second result is the one that counts. A class that passes alone is
 * listed in the notes; a real failure fails twice and is reported once.
 *
 * <p><b>Memory pressure.</b> The plan made before the run cannot know what else will want
 * memory during it (a Gradle daemon that is still alive, worker memory outside the heap). The
 * {@link Governor} watches what is actually free and, when it runs low, takes workers out of
 * the run until it has recovered: first by letting one stop at its next chunk boundary, and if
 * memory is nearly gone by killing one and putting its chunk back. Losing a few seconds of
 * work is cheap; losing the CI machine is not.
 */
final class ForkedRun {

    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;
    private static final boolean TRACE = Boolean.getBoolean("axiom.runner.trace");
    private static final int DEFAULT_ISOLATED_RETRIES = 20;
    /** JVM messages that mean the worker never got as far as running a test. */
    private static final String[] LAUNCH_FAILURES = {
        "Could not create the Java Virtual Machine",
        "Could not find or load main class",
        "Error occurred during initialization of VM",
        "Unable to access jarfile"
    };

    /** Test hook: what "memory available now" reads, instead of the cgroup and /proc. */
    static volatile LongSupplier memoryProbeOverride;

    private final Map<String, ModuleClasspath> classpaths;
    private final Map<String, List<ClassLocation>> classIndex;
    private final int threads;
    private final ExecutorService executor;
    private final WorkerLauncher launcher;

    private ChunkScheduler scheduler;
    private final ConcurrentLinkedDeque<ModuleChunk> heavyQueue = new ConcurrentLinkedDeque<>();
    private MemoryPlan mem;
    private long tStart;
    /** Fair, so a heavy class that is waiting for memory is served before workers that restart. */
    private ResizableSemaphore memory;
    /** Normal workers that should stop at their next chunk boundary to make room for a heavy class. */
    private final AtomicInteger yieldTickets = new AtomicInteger();
    /** Normal workers that should stop at their next chunk boundary because memory is short. */
    private final AtomicInteger governorTickets = new AtomicInteger();
    private final AtomicInteger passedCount = new AtomicInteger();
    private final AtomicInteger failedCount = new AtomicInteger();
    private final AtomicInteger isolatedRetriesLeft =
            new AtomicInteger(Math.max(0, Integer.getInteger("axiom.runner.isolated.retries", DEFAULT_ISOLATED_RETRIES)));
    private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
    private final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger namesOfOtherTasks = new AtomicInteger();
    /** First failure of a class that is being run again alone, by row and class. */
    private final Map<String, String> firstAttemptFailure = new ConcurrentHashMap<>();
    /** Rows whose worker JVM cannot be started at all, and why. */
    private final Map<String, String> brokenRows = new ConcurrentHashMap<>();
    private final Set<Worker> liveNormalWorkers = ConcurrentHashMap.newKeySet();

    ForkedRun(
            Map<String, ModuleClasspath> classpaths,
            Map<String, List<ClassLocation>> classIndex,
            int threads,
            ExecutorService executor,
            WorkerLauncher launcher) {
        this.classpaths = classpaths;
        this.classIndex = classIndex;
        this.threads = threads;
        this.executor = executor;
        this.launcher = launcher;
    }

    /** A semaphore whose permits can be taken away without waiting for them. */
    private static final class ResizableSemaphore extends Semaphore {
        private static final long serialVersionUID = 1L;

        ResizableSemaphore(int permits) {
            super(permits, true);
        }

        void withhold(int permits) {
            reducePermits(permits);
        }
    }

    RunSummary run(Map<String, List<TestSpec>> byModule, int totalRequested, long tStart) throws Exception {
        this.tStart = tStart;
        this.mem = MemoryPlan.of(
                threads, AxiomRunner.workerHeap(), AxiomRunner.heavyWorkerHeap(),
                Long.getLong("axiom.worker.budget.bytes", -1L));
        this.memory = new ResizableSemaphore(mem.totalMb());

        // Classes known to need the large heap never go to a normal worker
        Map<String, List<TestSpec>> normal = new TreeMap<>();
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            ModuleClasspath mcp = classpaths.get(e.getKey());
            boolean largerHeapExists = mcp != null
                    && AxiomRunner.parseMemorySize(mem.heavyHeapFor(mcp.maxHeap())) > mem.heapBytes();
            Map<String, List<TestSpec>> heavyByClass = new LinkedHashMap<>();
            Map<String, Boolean> isHeavy = new HashMap<>();
            List<TestSpec> rest = new ArrayList<>();
            for (TestSpec spec : e.getValue()) {
                boolean heavy = largerHeapExists && isHeavy.computeIfAbsent(spec.className(), cls -> {
                    for (ClassLocation loc : AxiomRunner.locateAll(classIndex, cls)) {
                        if (loc.moduleId().equals(e.getKey())) return AxiomRunner.needsLargeHeap(loc.classFile());
                    }
                    return false;
                });
                if (heavy) heavyByClass.computeIfAbsent(spec.className(), k -> new ArrayList<>()).add(spec);
                else rest.add(spec);
            }
            if (!rest.isEmpty()) normal.put(e.getKey(), rest);
            for (List<TestSpec> specs : heavyByClass.values()) {
                long us = 0L;
                for (TestSpec spec : specs) us += spec.estimatedUs();
                heavyQueue.add(new ModuleChunk(e.getKey(), specs, us, 0));
                System.err.printf("[axiom-runner] %s uses ArchUnit: it runs on its own worker with -Xmx%s%n",
                        specs.get(0).className(), mem.heavyHeapFor(mcp.maxHeap()));
            }
        }

        List<ModuleChunk> chunks = AxiomRunner.planChunks(normal, threads, this::classCap);
        this.scheduler = new ChunkScheduler(chunks);
        int workerCount = Math.min(threads, Math.max(1, chunks.size() + heavyQueue.size()));
        List<Callable<Void>> workers = new ArrayList<>(workerCount);
        for (int w = 0; w < workerCount; w++) {
            workers.add(() -> {
                workerLoop();
                return null;
            });
        }
        Governor governor = Governor.startIfPossible(this, workerCount);
        try {
            List<Future<Void>> futures = executor.invokeAll(workers);
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            if (governor != null) governor.finish();
        }

        if (namesOfOtherTasks.get() > 0) {
            notes.add(namesOfOtherTasks.get() + " class(es) that several test tasks have (product flavors) were asked for test"
                    + " names that only another of those tasks has; each task ran the names it has");
        }
        long execMs = (System.nanoTime() - tStart) / 1_000_000L;
        return new RunSummary(
                totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs,
                new ArrayList<>(failures), new ArrayList<>(notes));
    }

    /** Classes per chunk for a row: Gradle's {@code forkEvery} when the task sets it. */
    private int classCap(String rowKey) {
        ModuleClasspath mcp = classpaths.get(rowKey);
        long forkEvery = mcp == null ? 0L : mcp.launch().forkEvery();
        return forkEvery > 0L ? (int) Math.min(Integer.MAX_VALUE, forkEvery) : Integer.MAX_VALUE;
    }

    private boolean forksEveryChunk(ModuleClasspath mcp) {
        return mcp.launch().forkEvery() > 0L;
    }

    /**
     * One worker thread. It never waits for memory while holding any: it gives its own
     * worker's permits back before it asks for the heavy amount, so the threads cannot
     * block each other. A thread that puts chunks back keeps looping, so queued work always
     * has a thread that will take it.
     */
    private void workerLoop() throws Exception {
        Worker worker = null;
        String loadedRow = null;
        try {
            while (true) {
                ModuleChunk heavy = heavyQueue.pollFirst();
                boolean yield = heavy == null && worker != null && (takeTicket(yieldTickets) || takeTicket(governorTickets));
                if (heavy != null || yield) {
                    if (worker != null) {
                        stop(worker);
                        worker = null;
                        memory.release(mem.normalMb());
                    }
                    scheduler.leave(loadedRow);
                    loadedRow = null;
                }
                if (heavy != null) {
                    runHeavy(heavy);
                    continue;
                }

                if (worker == null) {
                    memory.acquire(mem.normalMb());
                }
                ModuleChunk chunk;
                try {
                    chunk = scheduler.next(loadedRow);
                } catch (RuntimeException | Error e) {
                    if (worker == null) memory.release(mem.normalMb());
                    throw e;
                }
                ModuleClasspath mcp = chunk == null ? null : classpaths.get(chunk.moduleId());
                if (chunk == null || mcp == null) {
                    if (worker != null) {
                        stop(worker);
                        worker = null;
                    }
                    memory.release(mem.normalMb());
                    scheduler.leave(loadedRow);
                    loadedRow = null;
                    if (chunk != null) {
                        failChunk(chunk, "the manifest has no row " + chunk.moduleId());
                        continue;
                    }
                    if (heavyQueue.isEmpty()) break;
                    // Normal work is done but a heavy class is queued: take it next round
                    continue;
                }
                loadedRow = chunk.moduleId();

                String broken = brokenRows.get(chunk.moduleId());
                if (broken != null) {
                    if (worker != null) {
                        stop(worker);
                        worker = null;
                    }
                    memory.release(mem.normalMb());
                    scheduler.leave(loadedRow);
                    loadedRow = null;
                    failChunk(chunk, broken);
                    continue;
                }

                // A worker serves one row. An isolated class and a row with forkEvery get a JVM of their own.
                boolean fresh = worker == null || !worker.isAlive() || !worker.rowKey.equals(chunk.moduleId())
                        || chunk.isolated() || forksEveryChunk(mcp);
                if (fresh) {
                    if (worker != null) stop(worker);
                    worker = null; // the permits stay with this thread while the JVM is replaced
                    try {
                        worker = launcher.start(mcp, AxiomRunner.workerHeap());
                    } catch (IOException | RuntimeException e) {
                        memory.release(mem.normalMb());
                        throw e;
                    }
                    liveNormalWorkers.add(worker);
                }

                String reply = send(worker, chunk);
                if (reply == null) {
                    boolean preempted = worker.preempted;
                    String why = preempted ? "stopped to free memory" : AxiomRunner.describeExit(worker.proc, worker.heap);
                    String lastOutput = worker.lastOutput(4);
                    boolean ranNothingYet = worker.chunksDone == 0;
                    stop(worker);
                    worker = null;
                    memory.release(mem.normalMb());
                    scheduler.leave(loadedRow);
                    loadedRow = null;
                    if (preempted) {
                        // Not a crash and not the tests' doing: the same chunk runs again later
                        scheduler.requeue(List.of(chunk));
                    } else if (ranNothingYet && isLaunchFailure(lastOutput)) {
                        String reason = "its worker JVM could not be started (" + why + "): " + lastOutput;
                        brokenRows.put(chunk.moduleId(), reason);
                        failChunk(chunk, reason);
                    } else {
                        normalWorkerDied(chunk, mcp, why, lastOutput);
                    }
                    continue;
                }
                boolean alone = worker.chunksDone == 1 && chunk.classNames().size() == 1;
                record(reply, chunk, alone);
                if (chunk.isolated() || forksEveryChunk(mcp)) {
                    stop(worker);
                    worker = null;
                    memory.release(mem.normalMb());
                    scheduler.leave(loadedRow);
                    loadedRow = null;
                }
            }
        } finally {
            if (worker != null) {
                stop(worker);
                memory.release(mem.normalMb());
            }
        }
    }

    private void stop(Worker worker) {
        liveNormalWorkers.remove(worker);
        worker.stop();
    }

    private static boolean takeTicket(AtomicInteger tickets) {
        return tickets.getAndUpdate(t -> t > 0 ? t - 1 : 0) > 0;
    }

    private static boolean isLaunchFailure(String lastOutput) {
        for (String marker : LAUNCH_FAILURES) {
            if (lastOutput.contains(marker)) return true;
        }
        return false;
    }

    private void failChunk(ModuleChunk chunk, String reason) {
        failedCount.addAndGet(chunk.specs().size());
        failures.add(chunk.moduleId() + " -> " + chunk.specs().size() + " tests of "
                + String.join(", ", chunk.classNames()) + " did not run: " + reason);
    }

    /** Runs one class alone on a worker with the heavy heap; the caller holds no permits. */
    private void runHeavy(ModuleChunk chunk) throws Exception {
        ModuleClasspath mcp = classpaths.get(chunk.moduleId());
        if (mcp == null) return;
        String heap = mem.heavyHeapFor(mcp.maxHeap());
        int permits = mem.permitsFor(heap);
        int missing = permits - memory.availablePermits();
        int addedTickets = 0;
        if (missing > 0) {
            addedTickets = (missing + mem.normalMb() - 1) / mem.normalMb();
            yieldTickets.addAndGet(addedTickets);
        }
        memory.acquire(permits);
        if (addedTickets > 0) {
            int release = addedTickets;
            yieldTickets.getAndUpdate(t -> Math.max(0, t - release));
        }
        String reply;
        String why = null;
        String lastOutput = "";
        try {
            Worker worker = launcher.start(mcp, heap);
            try {
                reply = send(worker, chunk);
                if (reply == null) {
                    why = AxiomRunner.describeExit(worker.proc, heap);
                    lastOutput = worker.lastOutput(4);
                }
            } finally {
                worker.stop();
            }
        } finally {
            memory.release(permits);
        }
        if (reply == null) {
            failedCount.addAndGet(chunk.specs().size());
            failures.add(chunk.moduleId() + " -> forked worker terminated unexpectedly on "
                    + chunk.specs().get(0).className() + " (" + chunk.specs().size()
                    + " tests), run alone with -Xmx" + heap + ": " + why
                    + ". If the class needs more memory, raise --heavy-heap"
                    + (lastOutput.isEmpty() ? "" : ". Last output: " + lastOutput));
        } else {
            record(reply, chunk, true);
        }
    }

    /**
     * A normal worker died. A chunk of several classes is retried one class per chunk, so
     * the classes that merely shared the chunk pass on an ordinary worker. A class that
     * was alone when the worker died goes to the heavy queue.
     */
    private void normalWorkerDied(ModuleChunk chunk, ModuleClasspath mcp, String why, String lastOutput) {
        List<ModuleChunk> perClass = AxiomRunner.splitByClass(chunk);
        String tail = lastOutput.isEmpty() ? "" : "; last output: " + lastOutput;
        if (chunk.attempt() == 0 && perClass.size() > 1) {
            System.err.printf(
                    "[axiom-runner] Worker JVM died on %s (%d tests; %s%s); retrying each class on a fresh worker%n",
                    chunk.moduleId(), chunk.specs().size(), why, tail);
            scheduler.requeue(perClass);
            return;
        }
        System.err.printf(
                "[axiom-runner] Worker JVM died on %s (%s%s); retrying it on its own worker with -Xmx%s%n",
                chunk.specs().get(0).className(), why, tail, mem.heavyHeapFor(mcp.maxHeap()));
        for (int i = perClass.size() - 1; i >= 0; i--) heavyQueue.addFirst(perClass.get(i));
    }

    /** Sends one chunk and waits for the reply; null if the worker died first. */
    private String send(Worker worker, ModuleChunk chunk) {
        long chunkStart = System.nanoTime();
        String reply = worker.run(chunk.testIds());
        if (TRACE && reply != null) {
            System.err.printf("[axiom-trace] t=%6d ms | chunk %6d ms | %-28s | %4d tests | est %6d ms | -Xmx%s | worker %d%s%n",
                    (System.nanoTime() - tStart) / 1_000_000L,
                    (System.nanoTime() - chunkStart) / 1_000_000L,
                    chunk.moduleId(), chunk.specs().size(), chunk.totalUs() / 1_000L, worker.heap, worker.id,
                    chunk.isolated() ? " | alone" : "");
        }
        return reply;
    }

    /** What a worker reported for one class of a chunk. */
    record ClassOutcome(String className, int passed, int failed, List<String> failures, List<String> notes) {}

    static List<ClassOutcome> parseReply(String payload) {
        List<ClassOutcome> out = new ArrayList<>();
        for (String line : AxiomWorkerMain.unb64(payload).split("\n")) {
            if (line.isBlank()) continue;
            String[] p = line.split("\t", -1);
            if (p.length < 3) continue;
            out.add(new ClassOutcome(
                    p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                    p.length > 3 ? lines(AxiomWorkerMain.unb64(p[3])) : List.of(),
                    p.length > 4 ? lines(AxiomWorkerMain.unb64(p[4])) : List.of()));
        }
        return out;
    }

    private static List<String> lines(String text) {
        List<String> out = new ArrayList<>();
        for (String l : text.split("\n")) {
            if (!l.isBlank()) out.add(l);
        }
        return out;
    }

    /**
     * Counts what a worker reported for a chunk.
     *
     * @param alone the chunk was a single class and the first thing its JVM ran, so nothing
     *     that ran before can be the reason for a failure
     */
    private void record(String reply, ModuleChunk chunk, boolean alone) {
        Map<String, List<TestSpec>> specsByClass = new LinkedHashMap<>();
        for (TestSpec s : chunk.specs()) {
            specsByClass.computeIfAbsent(s.className(), k -> new ArrayList<>()).add(s);
        }
        List<ModuleChunk> runAgainAlone = new ArrayList<>();
        for (ClassOutcome o : parseReply(reply)) {
            List<TestSpec> specs = specsByClass.remove(o.className());
            if (specs == null) continue;
            String retryKey = chunk.moduleId() + "\t" + o.className();
            if (o.failed() > 0 && !alone && !chunk.isolated() && takeTicket(isolatedRetriesLeft)) {
                firstAttemptFailure.put(retryKey, o.failures().isEmpty() ? "" : o.failures().get(0));
                long us = 0L;
                for (TestSpec s : specs) us += s.estimatedUs();
                runAgainAlone.add(new ModuleChunk(chunk.moduleId(), specs, us, chunk.attempt(), true));
                continue;
            }
            passedCount.addAndGet(o.passed());
            failedCount.addAndGet(o.failed());
            failures.addAll(o.failures());
            // A class that several test tasks have was recorded once per task, and each task's
            // names were asked of all of them: a name of the free flavor is expected to be
            // missing from the paid one. One line for all of those instead of one per class.
            boolean inSeveralRows = AxiomRunner.locateAll(classIndex, o.className()).size() > 1;
            for (String note : o.notes()) {
                if (inSeveralRows && note.contains(TestExecution.GONE_MARKER)) namesOfOtherTasks.incrementAndGet();
                else notes.add(note);
            }
            if (chunk.isolated() && o.failed() == 0) {
                String first = firstAttemptFailure.get(retryKey);
                notes.add(o.className() + " failed after other classes had run in the same JVM and passed when run alone"
                        + " (it depends on what runs before it)" + (first == null || first.isEmpty() ? "" : ": " + first));
            }
        }
        // A class the worker did not report on was not run: that is never a pass
        for (Map.Entry<String, List<TestSpec>> missing : specsByClass.entrySet()) {
            failedCount.addAndGet(missing.getValue().size());
            failures.add(missing.getKey() + " -> the worker returned no result for " + missing.getValue().size() + " requested test(s)");
        }
        if (!runAgainAlone.isEmpty()) {
            scheduler.requeue(runAgainAlone);
        }
    }

    /**
     * Keeps the run inside the memory that is actually there.
     *
     * <p>Every 250 ms it reads what is available (the cgroup limit and {@code /proc/meminfo};
     * page cache counts as available). Below the low mark it withholds one worker's worth of
     * permits and asks a worker to stop at its next chunk boundary; that worker then waits
     * until the permits come back. Below the critical mark it does not wait for a boundary: it
     * kills the worker that has spent the least time on its current chunk and that chunk runs
     * again later. Once memory has stayed above the resume mark for two seconds, a worker's
     * worth of permits is given back. At least one worker (and the heavy class, if any) can
     * always run.
     */
    static final class Governor extends Thread {
        private final ForkedRun run;
        private final LongSupplier probe;
        private final long lowBytes;
        private final long criticalBytes;
        private final long resumeBytes;
        private final int maxWithheldMb;
        private final int workerCount;
        private int withheldMb;
        private int calmSamples;
        private long lastActionNanos;
        private boolean saidAtMinimum;
        private volatile boolean done;

        private Governor(ForkedRun run, LongSupplier probe, long startBytes, int workerCount) {
            super("axiom-memory-governor");
            setDaemon(true);
            this.run = run;
            this.probe = probe;
            this.workerCount = workerCount;
            long reserve = Long.getLong("axiom.worker.reserve.bytes", -1L);
            if (reserve < 0L) reserve = AxiomRunner.defaultMemoryReserve(startBytes);
            long[] marks = marks(startBytes, reserve, (long) run.mem.normalMb() * MIB);
            this.lowBytes = marks[0];
            this.criticalBytes = marks[1];
            this.resumeBytes = marks[2];
            // What one worker or the largest heavy class needs is never withheld
            int keep = Math.max(run.mem.normalMb(), run.mem.permitsFor(run.mem.heavyHeap()));
            for (ModuleClasspath mcp : run.classpaths.values()) {
                keep = Math.max(keep, run.mem.permitsFor(run.mem.heavyHeapFor(mcp.maxHeap())));
            }
            this.maxWithheldMb = Math.max(0, run.mem.totalMb() - keep);
        }

        /**
         * The low, critical and resume marks in bytes of available memory: low is half the
         * reserve (at least 768 MiB, never more than a third of what was available at the
         * start), critical is half of low, and resume leaves room for the worker that comes back.
         */
        static long[] marks(long startBytes, long reserveBytes, long workerBytes) {
            long low = Math.max(768L * MIB, reserveBytes / 2L);
            if (startBytes > 0L) low = Math.min(low, startBytes / 3L);
            long critical = low / 2L;
            long resume = low + workerBytes + 256L * MIB;
            return new long[] {low, critical, resume};
        }

        static Governor startIfPossible(ForkedRun run, int workerCount) {
            if (Boolean.parseBoolean(System.getProperty("axiom.runner.governor", "true")) == false) return null;
            LongSupplier probe = memoryProbeOverride;
            if (probe == null) {
                if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) return null;
                probe = () -> AxiomRunner.linuxAvailableBytes(java.nio.file.Path.of("/proc"), java.nio.file.Path.of("/sys/fs/cgroup"));
            }
            long start = probe.getAsLong();
            if (start <= 0L) return null;
            Governor g = new Governor(run, probe, start, workerCount);
            g.start();
            return g;
        }

        void finish() {
            done = true;
            interrupt();
        }

        @Override
        public void run() {
            try {
                while (!done) {
                    Thread.sleep(250L);
                    long available = probe.getAsLong();
                    if (available <= 0L) continue;
                    long sinceAction = System.nanoTime() - lastActionNanos;
                    if (available < criticalBytes) {
                        calmSamples = 0;
                        if (lastActionNanos == 0L || sinceAction > 1_000_000_000L) takeWorkerOut(available, true);
                    } else if (available < lowBytes) {
                        calmSamples = 0;
                        // A worker needs time to reach a chunk boundary and its memory to be returned
                        if (lastActionNanos == 0L || sinceAction > 3_000_000_000L) takeWorkerOut(available, false);
                    } else if (withheldMb > 0 && available > resumeBytes) {
                        if (++calmSamples >= 8) {
                            calmSamples = 0;
                            giveWorkerBack(available);
                        }
                    } else {
                        calmSamples = 0;
                    }
                }
            } catch (InterruptedException finished) {
                // the run is over
            }
        }

        private void takeWorkerOut(long available, boolean now) {
            int normalMb = run.mem.normalMb();
            if (withheldMb + normalMb > maxWithheldMb) {
                if (!saidAtMinimum) {
                    saidAtMinimum = true;
                    System.err.printf(
                            "[axiom-runner] Only %.1f GiB of memory is free and the run is already down to its minimum;"
                                    + " something else on this machine is using the memory%n",
                            available / (double) GIB);
                }
                return;
            }
            lastActionNanos = System.nanoTime();
            run.memory.withhold(normalMb);
            withheldMb += normalMb;
            int left = workerCount - withheldMb / normalMb;
            Worker victim = now ? youngestBusyWorker() : null;
            if (victim != null) {
                victim.preempted = true;
                victim.kill();
                System.err.printf(
                        "[axiom-runner] Only %.1f GiB of memory is free: stopped one worker now, its tests run again later"
                                + " (at most %d of %d workers until memory recovers)%n",
                        available / (double) GIB, left, workerCount);
            } else {
                run.governorTickets.incrementAndGet();
                System.err.printf(
                        "[axiom-runner] Only %.1f GiB of memory is free: one worker pauses after its current tests"
                                + " (at most %d of %d workers until memory recovers)%n",
                        available / (double) GIB, left, workerCount);
            }
        }

        private void giveWorkerBack(long available) {
            int normalMb = run.mem.normalMb();
            withheldMb -= normalMb;
            saidAtMinimum = false;
            // A worker that has not stopped yet no longer needs to
            run.governorTickets.getAndUpdate(t -> t > 0 ? t - 1 : 0);
            run.memory.release(normalMb);
            System.err.printf("[axiom-runner] %.1f GiB of memory is free again: one more worker may run (%d of %d)%n",
                    available / (double) GIB, workerCount - withheldMb / normalMb, workerCount);
        }

        /** The worker that loses the least work if it is stopped; null if at most one is busy. */
        private Worker youngestBusyWorker() {
            Worker youngest = null;
            int busy = 0;
            for (Worker w : run.liveNormalWorkers) {
                long started = w.chunkStartNanos;
                if (started == 0L || w.preempted) continue;
                busy++;
                if (youngest == null || started > youngest.chunkStartNanos) youngest = w;
            }
            return busy > 1 ? youngest : null;
        }
    }
}
