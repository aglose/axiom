package dev.axiom.runner;

import dev.axiom.runner.AxiomRunner.ModuleClasspath;
import dev.axiom.runner.WorkerLauncher.Kind;
import dev.axiom.runner.WorkerLauncher.Worker;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** At most one idle JVM per task, and never more than the daemon's worker limit in total. */
final class PrewarmPool {
    private record Idle(String key, Worker worker) {}

    private final WorkerLauncher launcher;
    private final int limit;
    private final Map<String, Future<Idle>> idle = new HashMap<>();
    private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "axiom-worker-prewarm");
        t.setDaemon(true);
        return t;
    });

    PrewarmPool(WorkerLauncher launcher, int limit) {
        this.launcher = launcher;
        this.limit = limit;
    }

    private String key(ModuleClasspath row, String heap) throws IOException {
        List<String> args = launcher.jvmArgs(row, heap, 0, Kind.NORMAL);
        if (args.stream().anyMatch(a -> a.startsWith("-javaagent:")) || !WorkerLauncher.environmentOptions(row.envOverrides()).isEmpty()) {
            throw new IOException("startup agent or environment JVM options");
        }
        return WorkerKey.compute(row, launcher.javaFor(row), args, null);
    }

    synchronized void fill(List<ModuleClasspath> rows) {
        clear();
        for (ModuleClasspath row : rows) {
            if (idle.size() >= limit) break;
            String heap = AxiomRunner.workerHeap();
            idle.put(row.key(), background.submit(() -> {
                String token = key(row, heap);
                Worker worker = launcher.launch(row, heap, Kind.NORMAL, true);
                return new Idle(token, worker);
            }));
        }
    }

    synchronized void restrict(List<ModuleClasspath> rows) {
        for (String task : List.copyOf(idle.keySet())) {
            if (rows.stream().noneMatch(row -> row.key().equals(task))) retire(task);
        }
    }

    synchronized Worker take(ModuleClasspath row, String heap) {
        Idle slot = remove(row.key());
        if (slot == null) return null;
        Worker worker = slot.worker();
        try {
            if (worker.chunksDone == 0 && worker.isAlive() && slot.key().equals(key(row, heap))) {
                return worker;
            }
        } catch (IOException | RuntimeException ignored) {
            // Cannot establish that the JVM is still fresh. Launch a normal fork instead.
        }
        worker.stop();
        return null;
    }

    private Idle remove(String task) {
        Future<Idle> future = idle.remove(task);
        if (future == null) return null;
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (java.util.concurrent.ExecutionException e) {
                    return null;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void retire(String task) {
        Idle slot = remove(task);
        if (slot != null) slot.worker().stop();
    }

    synchronized void clear() {
        for (String task : List.copyOf(idle.keySet())) retire(task);
    }

    synchronized void close() {
        clear();
        background.shutdown();
    }
}
