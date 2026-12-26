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
 * a fresh JVM. The original result still counts, including in XML. The retry distinguishes
 * a repeatable failure from one seen only after another class. How many classes may
 * be run again alone grows with the run ({@link #isolatedRetryBudget}).
 *
 * <p><b>Every failure says how it came about.</b> Its message starts with a tag in brackets
 * (failed alone, failed in a shared JVM and again alone, failed in a shared JVM and not retried,
 * worker died, did not run, no result from worker), and the notes count the failures per tag.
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
    /** Fewest classes that may be run again alone, however small the run. */
    private static final int MIN_ISOLATED_RETRIES = 20;
    /** One class in this many of the run may be run again alone. */
    private static final int CLASSES_PER_ISOLATED_RETRY = 25;
    private static final long DEFAULT_MEMORY_LOG_MS = 30_000L;
    /** Failures that are printed when they happen; all of them are listed at the end of the run. */
    static final int EARLY_FAILURE_LINES = 20;
    private static final int EARLY_FAILURE_CHARS = 300;
    /** What a test is estimated at when the golden has no duration for it ({@code AxiomRunner.WarmPool}). */
    private static final long UNRECORDED_TEST_US = 1_000L;

    // How a failure came about: the tag at the start of its message
    static final String FAILED_ALONE = "failed alone";
    static final String FAILED_ONLY_SHARED = "failed in a shared JVM, not reproduced alone";
    static final String FAILED_AGAIN_ALONE = "failed in a shared JVM and again alone";
    static final String NOT_RETRIED_BUDGET = "failed in a shared JVM; not retried: isolated-retry budget used up";
    static final String NOT_RETRIED_OFF = "failed in a shared JVM; not retried: isolated retries are off";
    static final String WORKER_DIED = "worker died";
    static final String NO_RESULT = "no result from worker";
    static final String DID_NOT_RUN_NO_ROW = "did not run: no manifest row";
    static final String DID_NOT_RUN_NO_JVM = "did not run: worker JVM could not start";
    static final String DID_NOT_RUN_REFUSED = "did not run: axiom run does not support its test task";
    /** Prefix of the note that counts failures per tag. */
    static final String FAILURES_BY_PATH = "failures by path: ";
    /** Prefix of the note (and stdout line) about each heavy class. */
    static final String HEAVY_CLASS = AxiomRunner.HEAVY_CLASS_NOTE;
    /** JVM messages that mean the worker never got as far as running a test. */
    private static final String[] LAUNCH_FAILURES = {
        "Could not create the Java Virtual Machine",
        "Could not find or load main class",
        "Error: could not open `", // an @argfile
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
    /** One worker thread: nothing runs next to a heavy class. */
    private boolean oneAtATime;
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
    private final AtomicInteger skippedCount = new AtomicInteger();
    /** What became of each requested id; every count above is also recorded here, per id. */
    private final Reconciliation reconciliation;
    /** Classes that may still be run again alone; set when the run knows how many classes it has. */
    private int isolatedRetries;
    private final AtomicInteger isolatedRetriesLeft = new AtomicInteger();
    /** Classes that failed in a shared JVM after the isolated-retry budget was used up. */
    private final AtomicInteger notRetriedForBudget = new AtomicInteger();
    private final Map<String, AtomicInteger> failuresByTag = new ConcurrentHashMap<>();
    private final List<HeavyRun> heavyRuns = Collections.synchronizedList(new ArrayList<>());
    private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
    private final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger namesOfOtherTasks = new AtomicInteger();
    /** First failure of a class that is being run again alone, by row and class. */
    private final Map<String, ClassOutcome> firstAttemptFailure = new ConcurrentHashMap<>();
    /** Rows whose worker JVM cannot be started at all, and why. */
    private final Map<String, String> brokenRows = new ConcurrentHashMap<>();
    private final Set<Worker> liveNormalWorkers = ConcurrentHashMap.newKeySet();
    private final Set<Worker> liveHeavyWorkers = ConcurrentHashMap.newKeySet();
    private final RunTimeline timeline = new RunTimeline();
    private final AtomicInteger earlyFailureLines = new AtomicInteger();

    private final JunitXml xml;

    ForkedRun(
            Map<String, ModuleClasspath> classpaths,
            Map<String, List<ClassLocation>> classIndex,
            int threads,
            ExecutorService executor,
            WorkerLauncher launcher) {
        this(classpaths, classIndex, threads, executor, launcher, null, null);
    }

    ForkedRun(
            Map<String, ModuleClasspath> classpaths,
            Map<String, List<ClassLocation>> classIndex,
            int threads,
            ExecutorService executor,
            WorkerLauncher launcher,
            Reconciliation reconciliation, JunitXml xml) {
        this.xml = xml;
        this.classpaths = classpaths;
        this.classIndex = classIndex;
        this.threads = threads;
        this.executor = executor;
        this.launcher = launcher;
        this.reconciliation = reconciliation == null ? new Reconciliation() : reconciliation;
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
        timeline.start(tStart);
        WorkerLauncher.JvmStats.Snapshot jvmsBefore = launcher.stats.snapshot();
        long budgetBytes = Long.getLong("axiom.worker.budget.bytes", -1L);
        this.mem = MemoryPlan.of(threads, AxiomRunner.workerHeap(), AxiomRunner.heavyWorkerHeap(), budgetBytes);

        Set<String> distinctClasses = new java.util.HashSet<>();
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            for (TestSpec spec : e.getValue()) distinctClasses.add(e.getKey() + "\t" + spec.className());
        }
        this.isolatedRetries = isolatedRetryBudget(distinctClasses.size(), System.getProperty("axiom.runner.isolated.retries"));
        this.isolatedRetriesLeft.set(isolatedRetries);

        // Classes known to need the large heap never go to a normal worker. That holds even when
        // the heavy heap is no larger than a normal one (--worker-heap at or above --heavy-heap):
        // the heavy worker also differs in its collector and initial heap (WorkerLauncher.Kind),
        // its heap may still grow into the room the run leaves, and --lane heavy / select
        // --heavy-out name exactly these classes.
        Map<String, List<TestSpec>> normal = new TreeMap<>();
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            ModuleClasspath mcp = classpaths.get(e.getKey());
            boolean rowKnown = mcp != null;
            String refused = rowKnown ? WorkerPreflight.refusal(mcp) : null;
            if (refused != null) {
                // Only this task's tests fail; the other tasks run
                failChunk(new ModuleChunk(e.getKey(), e.getValue(), 0L, 0), DID_NOT_RUN_REFUSED, refused);
                continue;
            }
            Map<String, List<TestSpec>> heavyByClass = new LinkedHashMap<>();
            Map<String, Boolean> isHeavy = new HashMap<>();
            List<TestSpec> rest = new ArrayList<>();
            for (TestSpec spec : e.getValue()) {
                boolean heavy = rowKnown && isHeavy.computeIfAbsent(spec.className(), cls -> {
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
            }
        }

        List<ModuleChunk> chunks = AxiomRunner.planChunks(normal, threads, this::classCap);
        this.scheduler = new ChunkScheduler(chunks);
        int workerCount = Math.min(threads, Math.max(1, chunks.size() + heavyQueue.size()));
        if (!heavyQueue.isEmpty() && Boolean.getBoolean(MemoryPlan.HEAVY_AUTO_PROPERTY)) {
            // The heavy heap was not asked for: give it what the normal workers of this run leave
            int heavyAtOnce = Math.min(heavyQueue.size(), workerCount);
            int normalAtOnce = Math.min(workerCount - heavyAtOnce, chunks.size());
            this.mem = mem.withHeavyRoom(normalAtOnce, heavyAtOnce, budgetBytes);
        }
        this.memory = new ResizableSemaphore(mem.totalMb());
        for (ModuleChunk heavy : heavyQueue) {
            System.err.printf("[axiom-runner] %s uses ArchUnit: it runs on its own worker with -Xmx%s%n",
                    heavy.specs().get(0).className(), mem.heavyHeapFor(classpaths.get(heavy.moduleId()).maxHeap()));
        }
        this.oneAtATime = workerCount == 1;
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
        if (notRetriedForBudget.get() > 0) {
            notes.add(notRetriedForBudget.get() + " class(es) failed in a JVM that had run other classes first and were not"
                    + " run again alone: the isolated-retry budget of " + isolatedRetries + " was used up. Some of them may"
                    + " pass alone, as under Gradle; raise the budget with --isolated-retries");
        }
        String byPath = failuresByPath();
        if (!byPath.isEmpty()) notes.add(byPath);
        // What the per-PR critical path cost and why; `axiom run` prints these next to the summary
        notes.addAll(heavyReport());
        long execMs = (System.nanoTime() - tStart) / 1_000_000L;
        return new RunSummary(
                totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs,
                new ArrayList<>(failures), new ArrayList<>(notes),
                timeline.snapshot(launcher.stats.snapshot().minus(jvmsBefore)), skippedCount.get(), null);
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
                ModuleChunk heavy = nextHeavy();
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
                        failChunk(chunk, DID_NOT_RUN_NO_ROW, "the manifest has no row " + chunk.moduleId());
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
                    failChunk(chunk, DID_NOT_RUN_NO_JVM, broken);
                    continue;
                }

                // A worker serves one row. An isolated class and a row with forkEvery get a JVM of their own.
                boolean fresh = worker == null || !worker.isAlive() || !worker.rowKey.equals(chunk.moduleId())
                        || chunk.isolated() || forksEveryChunk(mcp);
                if (fresh) {
                    if (worker != null) stop(worker);
                    worker = null; // the permits stay with this thread while the JVM is replaced
                    try {
                        worker = launcher.start(mcp, AxiomRunner.workerHeap(), WorkerLauncher.Kind.NORMAL);
                    } catch (IOException | RuntimeException e) {
                        // This task's JVM cannot be started; that says nothing about the other tasks
                        memory.release(mem.normalMb());
                        scheduler.leave(loadedRow);
                        loadedRow = null;
                        failChunk(chunk, DID_NOT_RUN_NO_JVM, cannotStart(chunk.moduleId(), e));
                        continue;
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
                        failChunk(chunk, DID_NOT_RUN_NO_JVM, reason);
                    } else {
                        normalWorkerDied(chunk, mcp, why, lastOutput);
                    }
                    continue;
                }
                boolean alone = worker.chunksDone == 1 && chunk.classNames().size() == 1;
                record(reply, chunk, alone);
                timeline.normalDone();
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

    /**
     * The heavy class to run now, if any. A heavy class that nothing can run next to (there is
     * one worker thread, or its memory and one normal worker's do not fit together) waits until
     * the other tests are handed out: the run takes as long in either order, the other tests
     * are most of its results, and a failure among them is then known before the slow class
     * starts instead of after it. A heavy class that leaves room for normal workers starts at
     * once and runs next to them.
     */
    private ModuleChunk nextHeavy() {
        ModuleChunk heavy = heavyQueue.pollFirst();
        if (heavy != null && runsAlone(heavy) && scheduler.hasPending()) {
            heavyQueue.addFirst(heavy);
            return null;
        }
        return heavy;
    }

    private boolean runsAlone(ModuleChunk heavy) {
        if (oneAtATime) return true;
        ModuleClasspath mcp = classpaths.get(heavy.moduleId());
        // Without a row it fails at once (runHeavy): nothing to wait for
        if (mcp == null) return false;
        return mem.heavyPermitsFor(mem.heavyHeapFor(mcp.maxHeap())) + mem.normalMb() > mem.totalMb();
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

    /** Remembers why no JVM can be started for a row, so its other chunks fail without another attempt. */
    private String cannotStart(String rowKey, Exception e) {
        String reason = "its worker JVM could not be started: " + (e.getMessage() == null ? e : e.getMessage());
        brokenRows.put(rowKey, reason);
        return reason;
    }

    private void failChunk(ModuleChunk chunk, String tag, String reason) {
        failedCount.addAndGet(chunk.specs().size());
        if (xml != null) xml.error(chunk.moduleId(), chunk.specs(), reason);
        reportAll(chunk.specs(), "did not run: " + reason);
        addFailure(tag, chunk.moduleId() + " -> " + chunk.specs().size() + " tests of "
                + AxiomRunner.sampleOf(chunk.classNames(), 10) + " did not run: " + reason);
    }

    /** Adds one failure with the tag that says how it came about, and counts it. */
    private void addFailure(String tag, String failure) {
        String line = tagged(tag, failure);
        failures.add(line);
        failuresByTag.computeIfAbsent(tag, t -> new AtomicInteger()).incrementAndGet();
        // A failure is known long before a run ends that still waits for a slow class: say so now
        double seconds = timeline.failure();
        int shown = earlyFailureLines.incrementAndGet();
        if (shown <= EARLY_FAILURE_LINES) {
            System.err.println(earlyFailureLine(seconds, line));
        } else if (shown == EARLY_FAILURE_LINES + 1) {
            System.err.println("[axiom-runner] more failures follow; every failure is listed at the end of the run");
        }
    }

    /** One line for a failure at the moment it is final: its first line, cut to a readable length. */
    static String earlyFailureLine(double seconds, String failure) {
        String first = failure.lines().findFirst().orElse("").strip();
        if (first.length() > EARLY_FAILURE_CHARS) first = first.substring(0, EARLY_FAILURE_CHARS) + "...";
        return String.format(java.util.Locale.ROOT, "[axiom-runner] FAIL at %.1f s: %s", seconds, first);
    }

    /**
     * A failure line with {@code [tag]} at the start of its message: {@code id -> [tag] message}.
     * The id stays first, so a line still starts with the test it is about, and the message
     * is otherwise unchanged. A line without {@code " -> "} gets the tag in front.
     */
    static String tagged(String tag, String failure) {
        int arrow = failure.indexOf(" -> ");
        if (arrow < 0) return "[" + tag + "] " + failure;
        return failure.substring(0, arrow + 4) + "[" + tag + "] " + failure.substring(arrow + 4);
    }

    /** One line that counts the failures per tag, in a fixed order; empty if nothing failed. */
    private String failuresByPath() {
        List<String> parts = new ArrayList<>();
        for (String tag : new TreeMap<>(failuresByTag).keySet()) {
            parts.add(failuresByTag.get(tag).get() + " [" + tag + "]");
        }
        return parts.isEmpty() ? "" : FAILURES_BY_PATH + String.join(", ", parts);
    }

    /**
     * How many classes that failed in a JVM that had run others first may be run again alone:
     * an explicit {@code axiom.runner.isolated.retries} ({@code --isolated-retries}) as given,
     * otherwise one class in {@value #CLASSES_PER_ISOLATED_RETRY} of the run and never fewer
     * than {@value #MIN_ISOLATED_RETRIES}. A full suite of thousands of classes in shared JVMs
     * has more classes that depend on what ran before them than a fixed 20.
     */
    static int isolatedRetryBudget(int distinctClasses, String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            try {
                return Math.max(0, Integer.parseInt(explicit.trim()));
            } catch (NumberFormatException e) {
                // not a number: the default applies
            }
        }
        return Math.max(MIN_ISOLATED_RETRIES, distinctClasses / CLASSES_PER_ISOLATED_RETRY);
    }

    /**
     * What one heavy class cost.
     *
     * @param stats what its worker measured, or null if the worker died
     * @param recordedUs its duration in the golden (recorded at snapshot time), or -1 if unknown
     */
    record HeavyRun(String moduleId, String className, String heap, long wallMs, ClassStats stats, long recordedUs) {}

    /** One line per heavy class, in the order they finished. */
    List<String> heavyReport() {
        List<String> out = new ArrayList<>();
        synchronized (heavyRuns) {
            for (HeavyRun h : heavyRuns) out.add(describe(h));
        }
        return out;
    }

    static String describe(HeavyRun h) {
        StringBuilder sb = new StringBuilder(HEAVY_CLASS).append(h.className())
                .append(" (").append(h.moduleId()).append(", -Xmx").append(h.heap()).append("): ");
        ClassStats s = h.stats();
        if (s == null) {
            sb.append(String.format(java.util.Locale.ROOT, "worker died after %.1f s", h.wallMs() / 1000.0));
        } else {
            sb.append(String.format(java.util.Locale.ROOT, "%.1f s wall, GC %.1f s", h.wallMs() / 1000.0, s.gcMs() / 1000.0));
            if (h.wallMs() > 0L) sb.append(String.format(java.util.Locale.ROOT, " (%d%%)", Math.min(100L, s.gcMs() * 100L / h.wallMs())));
            sb.append(" in ").append(s.gcCount()).append(" collections");
            if (s.peakHeapBytes() >= 0L) {
                sb.append(String.format(java.util.Locale.ROOT, ", peak heap %.2f of %.2f GiB",
                        s.peakHeapBytes() / (double) GIB, s.maxHeapBytes() / (double) GIB));
            }
        }
        if (h.recordedUs() >= 0L) {
            sb.append(String.format(java.util.Locale.ROOT, "; recorded at snapshot time: %.1f s", h.recordedUs() / 1_000_000.0));
        } else {
            sb.append("; no duration recorded at snapshot time");
        }
        return sb.toString();
    }

    /** The golden's duration of a chunk, or -1 if none of its tests has one. */
    private static long recordedUs(ModuleChunk chunk) {
        long us = 0L;
        boolean known = false;
        for (TestSpec s : chunk.specs()) {
            us += s.estimatedUs();
            if (s.estimatedUs() != UNRECORDED_TEST_US) known = true;
        }
        return known ? us : -1L;
    }

    /** Runs one class alone on a worker with the heavy heap; the caller holds no permits. */
    private void runHeavy(ModuleChunk chunk) throws Exception {
        ModuleClasspath mcp = classpaths.get(chunk.moduleId());
        if (mcp == null) {
            failChunk(chunk, DID_NOT_RUN_NO_ROW, "the manifest has no row " + chunk.moduleId());
            return;
        }
        String broken = brokenRows.get(chunk.moduleId());
        if (broken != null) {
            failChunk(chunk, DID_NOT_RUN_NO_JVM, broken);
            return;
        }
        String heap = mem.heavyHeapFor(mcp.maxHeap());
        int permits = mem.heavyPermitsFor(heap);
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
        long started = System.nanoTime();
        try {
            Worker worker;
            try {
                worker = launcher.start(mcp, heap, WorkerLauncher.Kind.HEAVY);
            } catch (IOException | RuntimeException e) {
                failChunk(chunk, DID_NOT_RUN_NO_JVM, cannotStart(chunk.moduleId(), e));
                return;
            }
            liveHeavyWorkers.add(worker);
            try {
                reply = send(worker, chunk);
                if (reply == null) {
                    why = AxiomRunner.describeExit(worker.proc, heap);
                    lastOutput = worker.lastOutput(4);
                }
            } finally {
                liveHeavyWorkers.remove(worker);
                worker.stop();
            }
        } finally {
            memory.release(permits);
        }
        long wallMs = (System.nanoTime() - started) / 1_000_000L;
        String className = chunk.specs().get(0).className();
        ClassStats stats = null;
        if (reply != null) {
            for (ClassOutcome o : parseReply(reply)) {
                if (o.className().equals(className)) stats = o.stats();
            }
            // A reply without stats (it cannot happen with this worker) still says the class ran
            if (stats == null) stats = new ClassStats(wallMs, 0L, 0L, -1L, AxiomRunner.parseMemorySize(heap));
        }
        heavyRuns.add(new HeavyRun(chunk.moduleId(), className, heap, wallMs, stats, recordedUs(chunk)));
        if (reply == null) {
            failedCount.addAndGet(chunk.specs().size());
            if (xml != null) xml.error(chunk.moduleId(), chunk.specs(), "Worker died: " + why + " " + lastOutput);
            reportAll(chunk.specs(), "its worker died: " + why);
            addFailure(WORKER_DIED, chunk.moduleId() + " -> forked worker terminated unexpectedly on "
                    + className + " (" + chunk.specs().size()
                    + " tests), run alone with -Xmx" + heap + ": " + why
                    + ". If the class needs more memory, raise --heavy-heap"
                    + (lastOutput.isEmpty() ? "" : ". Last output: " + lastOutput));
        } else {
            record(reply, chunk, true);
        }
        timeline.heavyDone();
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
        String reply = worker.run(chunk.requests());
        if (TRACE && reply != null) {
            System.err.printf("[axiom-trace] t=%6d ms | chunk %6d ms | %-28s | %4d tests | est %6d ms | -Xmx%s | worker %d%s%n",
                    (System.nanoTime() - tStart) / 1_000_000L,
                    (System.nanoTime() - chunkStart) / 1_000_000L,
                    chunk.moduleId(), chunk.specs().size(), chunk.totalUs() / 1_000L, worker.heap, worker.id,
                    chunk.isolated() ? " | alone" : "");
        }
        return reply;
    }

    /**
     * What a worker measured while one class ran.
     *
     * @param peakHeapBytes the most heap in use, or -1 if it was not measured
     */
    record ClassStats(long wallMs, long gcMs, long gcCount, long peakHeapBytes, long maxHeapBytes) {

        /** Parses the stats column of a reply; keys it does not know are skipped, missing ones are -1 (0 for GC). */
        static ClassStats parse(String column) {
            Map<String, Long> values = new HashMap<>();
            for (String pair : column.split(",")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                try {
                    values.put(pair.substring(0, eq).trim(), Long.parseLong(pair.substring(eq + 1).trim()));
                } catch (NumberFormatException e) {
                    // a value of a newer worker this coordinator does not read
                }
            }
            return new ClassStats(
                    values.getOrDefault("wallMs", -1L), values.getOrDefault("gcMs", 0L), values.getOrDefault("gcCount", 0L),
                    values.getOrDefault("peakHeap", -1L), values.getOrDefault("maxHeap", -1L));
        }
    }

    /** Every spec failed without an outcome of its own (its chunk did not run, or its worker died). */
    private void reportAll(List<TestSpec> specs, String why) {
        for (TestSpec spec : specs) reconciliation.reported(spec.id(), TestExecution.FAILED, 0, why);
    }

    /**
     * Records what each requested test of a class came to. A reply without outcomes (it cannot
     * happen with this worker) is read from the class's counts; a requested test the reply has
     * no outcome for fails, as a test that cannot be shown to have run must.
     */
    private void reportOutcomes(ClassOutcome o, List<TestSpec> specs) {
        if (o.outcomes() == null) {
            // Never a pass on the strength of counts alone: only what the class's counts can cover passes
            String kind = o.failed() > 0 || o.passed() < specs.size() ? TestExecution.FAILED : TestExecution.PASSED;
            if (TestExecution.FAILED.equals(kind)) {
                // record() already counted the reply's own numbers: every requested test now counts once, as failed
                passedCount.addAndGet(-o.passed());
                skippedCount.addAndGet(-o.skipped());
                failedCount.addAndGet(specs.size() - o.failed());
            }
            if (TestExecution.FAILED.equals(kind) && o.failed() == 0) {
                addFailure(NO_RESULT, o.className() + " -> the worker sent no readable outcome for its "
                        + specs.size() + " requested test(s)");
            }
            for (TestSpec spec : specs) reconciliation.reported(spec.id(), kind, 1, null);
            return;
        }
        List<String> missing = new ArrayList<>();
        for (TestSpec spec : specs) {
            TestExecution.Outcome outcome = o.outcomes().get(spec.id());
            if (outcome == null) {
                missing.add(spec.id());
                reconciliation.reported(spec.id(), TestExecution.FAILED, 0, "the worker sent no outcome for it");
            } else {
                reconciliation.reported(spec.id(), outcome.kind(), outcome.invocations(), null);
            }
        }
        if (!missing.isEmpty()) {
            failedCount.addAndGet(missing.size());
            addFailure(NO_RESULT, o.className() + " -> the worker sent no outcome for " + missing.size()
                    + " requested test(s), e.g. " + missing.subList(0, Math.min(3, missing.size())));
        }
    }

    /**
     * What a worker reported for one class of a chunk.
     *
     * @param stats what the class cost, or null in a reply without the stats column
     * @param outcomes what each requested test came to, by id, or null in a reply without them
     * @param skipped requested tests that were skipped or aborted
     * @param failuresById for a JUnit XML report: the entries of {@code failures} that belong to each requested
     *     test, in the order they were sent; empty where the engine did not say
     */
    record ClassOutcome(
            String className, int passed, int failed, List<String> failures, List<String> notes, ClassStats stats,
            Map<String, TestExecution.Outcome> outcomes, int skipped, String stdout, String stderr, List<Long> nanos,
            List<List<String>> failuresById) {
        ClassOutcome(String className, int passed, int failed, List<String> failures, List<String> notes) {
            this(className, passed, failed, failures, notes, null, null, 0, "", "", List.of(), List.of());
        }

        ClassOutcome(String className, int passed, int failed, List<String> failures, List<String> notes, ClassStats stats) {
            this(className, passed, failed, failures, notes, stats, null, 0, "", "", List.of(), List.of());
        }
    }

    /** Parses a worker's reply; a reply of a worker without the stats column (or the notes column) is read as well. */
    static List<ClassOutcome> parseReply(String payload) {
        List<ClassOutcome> out = new ArrayList<>();
        for (String line : AxiomWorkerMain.unb64(payload).split("\n")) {
            if (line.isBlank()) continue;
            String[] p = line.split("\t", -1);
            if (p.length < 3) continue;
            Map<String, TestExecution.Outcome> outcomes = p.length > 6 ? parseOutcomes(p[6]) : null;
            int skipped = 0;
            if (p.length > 7) {
                try {
                    skipped = Integer.parseInt(p[7].trim());
                } catch (NumberFormatException e) {
                    // a column of a newer worker this coordinator does not read
                }
            }
            out.add(new ClassOutcome(
                    p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                    p.length > 3 ? lines(AxiomWorkerMain.unb64(p[3])) : List.of(),
                    p.length > 4 ? lines(AxiomWorkerMain.unb64(p[4])) : List.of(),
                    p.length > 5 && !p[5].isBlank() ? ClassStats.parse(p[5]) : null,
                    outcomes, skipped, p.length > 8 ? AxiomWorkerMain.unb64(p[8]) : "",
                    p.length > 9 ? AxiomWorkerMain.unb64(p[9]) : "",
                    p.length > 10 && !p[10].isEmpty()
                            ? java.util.Arrays.stream(p[10].split(",")).map(Long::valueOf).toList() : List.of(),
                    p.length > 11 ? java.util.Arrays.stream(p[11].split(",", -1))
                            .map(f -> lines(AxiomWorkerMain.unb64(f))).toList() : List.of()));
        }
        return out;
    }

    /** The outcomes column: {@code kind \t invocations \t id} per line; null if it is not one. */
    static Map<String, TestExecution.Outcome> parseOutcomes(String column) {
        String text;
        try {
            text = AxiomWorkerMain.unb64(column);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Map<String, TestExecution.Outcome> out = new LinkedHashMap<>();
        for (String l : text.split("\n")) {
            if (l.isEmpty()) continue;
            String[] f = l.split("\t", 3);
            if (f.length < 3) return null;
            int invocations;
            try {
                invocations = Integer.parseInt(f[1]);
            } catch (NumberFormatException e) {
                return null;
            }
            out.put(f[2], new TestExecution.Outcome(f[0], invocations));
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
            boolean shared = !alone && !chunk.isolated();
            if (o.failed() > 0 && shared && takeTicket(isolatedRetriesLeft)) {
                firstAttemptFailure.put(retryKey, o);
                long us = 0L;
                for (TestSpec s : specs) us += s.estimatedUs();
                runAgainAlone.add(new ModuleChunk(chunk.moduleId(), specs, us, chunk.attempt(), true));
                continue;
            }
            ClassOutcome original = firstAttemptFailure.remove(retryKey);
            ClassOutcome retry = o;
            boolean reproduced = retry.failed() > 0;
            if (original != null) {
                if (!reproduced) {
                    notes.add(o.className() + " failed after other classes had run in the same JVM and "
                            + (o.skipped() > 0 ? "skipped tests when run alone" : "passed when run alone")
                            + ". The original failure counts.");
                }
                if (reproduced && o.failed() != original.failed()) {
                    notes.add(o.className() + " had " + original.failed() + " failures in the shared JVM and "
                            + o.failed() + " alone. The original failures count.");
                }
                o = original;
            }
            passedCount.addAndGet(o.passed());
            failedCount.addAndGet(o.failed());
            skippedCount.addAndGet(o.skipped());
            reportOutcomes(o, specs);
            if (xml != null) xml.completed(chunk.moduleId(), specs, o);
            String tag;
            if (original != null) {
                tag = reproduced ? FAILED_AGAIN_ALONE : FAILED_ONLY_SHARED;
            } else if (!shared) {
                tag = FAILED_ALONE;
            } else if (isolatedRetries == 0) {
                tag = NOT_RETRIED_OFF;
            } else {
                tag = NOT_RETRIED_BUDGET;
                if (o.failed() > 0) notRetriedForBudget.incrementAndGet();
            }
            for (String failure : o.failures()) {
                // A class can have both an order-dependent failure and a repeatable one.
                int separator = failure.indexOf(" -> ");
                if (original != null && reproduced && separator >= 0) {
                    String prefix = failure.substring(0, separator + 4);
                    addFailure(retry.failures().stream().anyMatch(f -> f.startsWith(prefix))
                            ? FAILED_AGAIN_ALONE : FAILED_ONLY_SHARED, failure);
                } else {
                    addFailure(tag, failure);
                }
            }
            // A class that several test tasks have was recorded once per task, and each task's
            // names were asked of all of them: a name of the free flavor is expected to be
            // missing from the paid one. One line for all of those instead of one per class.
            boolean inSeveralRows = AxiomRunner.locateAll(classIndex, o.className()).size() > 1;
            for (String note : o.notes()) {
                if (inSeveralRows && note.contains(TestExecution.GONE_MARKER)) namesOfOtherTasks.incrementAndGet();
                else notes.add(note);
            }
        }
        // A class the worker did not report on was not run: that is never a pass
        for (Map.Entry<String, List<TestSpec>> missing : specsByClass.entrySet()) {
            failedCount.addAndGet(missing.getValue().size());
            if (xml != null) xml.error(chunk.moduleId(), missing.getValue(), "No result from worker");
            reportAll(missing.getValue(), "the worker returned no result for its class");
            addFailure(NO_RESULT, missing.getKey() + " -> the worker returned no result for "
                    + missing.getValue().size() + " requested test(s)");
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
     *
     * <p>Every 30 s ({@code axiom.runner.memory.log.seconds}, 0 for never) it writes one line
     * to stderr with what is available, the worker JVMs that are alive and what it withholds,
     * so a CI runner that is lost mid-run leaves a trail in the log up to the moment it went.
     */
    static final class Governor extends Thread {
        private final ForkedRun run;
        private final LongSupplier probe;
        private final long lowBytes;
        private final long criticalBytes;
        private final long resumeBytes;
        private final int maxWithheldMb;
        private final int workerCount;
        private final long logIntervalNanos;
        private int withheldMb;
        private int calmSamples;
        private long lastActionNanos;
        private long lastLogNanos;
        private boolean saidAtMinimum;
        private volatile boolean done;

        private Governor(ForkedRun run, LongSupplier probe, long startBytes, int workerCount) {
            super("axiom-memory-governor");
            setDaemon(true);
            this.run = run;
            this.probe = probe;
            this.workerCount = workerCount;
            this.logIntervalNanos = memoryLogIntervalMs(System.getProperty("axiom.runner.memory.log.seconds")) * 1_000_000L;
            this.lastLogNanos = System.nanoTime();
            long reserve = Long.getLong("axiom.worker.reserve.bytes", -1L);
            if (reserve < 0L) reserve = AxiomRunner.defaultMemoryReserve(startBytes);
            long[] marks = marks(startBytes, reserve, (long) run.mem.normalMb() * MIB);
            this.lowBytes = marks[0];
            this.criticalBytes = marks[1];
            this.resumeBytes = marks[2];
            // What one worker or the largest heavy class needs is never withheld
            int keep = Math.max(run.mem.normalMb(), run.mem.heavyPermitsFor(run.mem.heavyHeap()));
            for (ModuleClasspath mcp : run.classpaths.values()) {
                keep = Math.max(keep, run.mem.heavyPermitsFor(run.mem.heavyHeapFor(mcp.maxHeap())));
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
                    logIfDue(available);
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

        /**
         * Milliseconds between two memory lines from {@code axiom.runner.memory.log.seconds}:
         * 30 s when it is not set or not a number, 0 (no lines) for 0 or less. Fractions of a
         * second are allowed.
         */
        static long memoryLogIntervalMs(String seconds) {
            if (seconds == null || seconds.isBlank()) return DEFAULT_MEMORY_LOG_MS;
            double s;
            try {
                s = Double.parseDouble(seconds.trim());
            } catch (NumberFormatException e) {
                return DEFAULT_MEMORY_LOG_MS;
            }
            if (Double.isNaN(s)) return DEFAULT_MEMORY_LOG_MS;
            if (s <= 0.0) return 0L;
            return Math.max(1L, (long) Math.min(Long.MAX_VALUE / 1_000_000L, Math.round(s * 1000.0)));
        }

        private void logIfDue(long available) {
            if (logIntervalNanos <= 0L) return;
            long now = System.nanoTime();
            if (now - lastLogNanos < logIntervalNanos) return;
            lastLogNanos = now;
            System.err.println(memoryLine(
                    (now - run.tStart) / 1_000_000_000L, available, run.liveNormalWorkers.size(), run.liveHeavyWorkers.size(),
                    withheldMb, run.mem.normalMb()));
        }

        /** The periodic memory line; {@code availableBytes <= 0} when it could not be read. */
        static String memoryLine(long elapsedSeconds, long availableBytes, int normalWorkers, int heavyWorkers,
                int withheldMb, int normalMb) {
            return String.format(java.util.Locale.ROOT,
                    "[axiom-runner] memory at %d s: %s available, worker JVMs alive: %d normal + %d heavy,"
                            + " withheld: %d MiB (%d worker(s))",
                    elapsedSeconds,
                    availableBytes > 0L ? String.format(java.util.Locale.ROOT, "%.1f GiB", availableBytes / (double) GIB) : "unknown",
                    normalWorkers, heavyWorkers, withheldMb, normalMb <= 0 ? 0 : withheldMb / normalMb);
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
