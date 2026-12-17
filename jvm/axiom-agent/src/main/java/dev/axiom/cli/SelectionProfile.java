package dev.axiom.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Opt-in internal phase timings, counts, and byte totals for {@link AxiomMain#computeSelection}
 * and {@code axiom select}.
 *
 * <p>Disabled by default. Reports only phase durations, counts, and sizes; local filesystem paths,
 * class names, and property values are never recorded.
 */
public final class SelectionProfile {

    public static final String HEADER = "axiom-select-profile 1";

    private final long startNanos = System.nanoTime();
    private volatile long peakHeapUsedBytes = currentHeapUsedBytes();

    // Manifest reading & shared traversal
    public volatile long manifestReadMs;
    public volatile long manifestBytes;
    public volatile int manifestRows;
    public volatile int manifestEntriesTotal;
    public volatile int manifestEntriesUnique;
    public volatile long manifestTraversalMs;
    public volatile int coveredClassDirs;

    // Overlapped golden loading + repository hashing
    public volatile long loadAndHashWallMs;
    public volatile long goldenLoadMs;
    public volatile long goldenBytes;
    public volatile int goldenAtoms;
    public volatile int goldenTests;
    public volatile String goldenFormat = "none";
    public volatile boolean goldenIndexedMode;
    public volatile long repoHashMs;
    public volatile int repoClassFiles;
    public volatile long repoClassBytes;
    public volatile int repoXmlResources;
    public volatile int repoManifestsAndAssets;
    public volatile int repoCurrentAtoms;

    // Subsequent selection phases
    public volatile long dynamicLookupsMs;
    public volatile int dynamicKeys;

    public volatile long taskEnvironmentsMs;
    public volatile int taskRows;
    public volatile int taskUniqueJobs;
    public final AtomicInteger taskExternalJars = new AtomicInteger();
    public final AtomicLong taskExternalJarBytes = new AtomicLong();
    public final AtomicInteger taskZipCacheHits = new AtomicInteger();
    public final AtomicInteger taskZipCacheMisses = new AtomicInteger();
    public final AtomicInteger taskModuleJars = new AtomicInteger();
    public final AtomicLong taskModuleJarBytes = new AtomicLong();
    public final AtomicInteger taskModJarCacheHits = new AtomicInteger();
    public final AtomicInteger taskModJarCacheMisses = new AtomicInteger();
    public final AtomicInteger taskClassesDirs = new AtomicInteger();
    public final AtomicInteger taskLooseHashReuses = new AtomicInteger();
    public final AtomicInteger taskLooseHashFallbacks = new AtomicInteger();

    public volatile long membershipDiscoveryMs;
    public volatile int membershipClasses;
    public volatile int membershipTests;
    public final AtomicInteger membershipJarIndexOpens = new AtomicInteger();
    public volatile int membershipTmemAtoms;

    public volatile long atomDiffMs;
    public volatile int changedAtoms;
    public volatile int missingFromCurrent;

    public volatile long taskChangeAnalysisMs;
    public volatile int changedTasks;
    public volatile int narrowedTasks;
    public volatile int invalidatedTasks;

    public volatile long impactedSelectionMs;
    public volatile int witnessSelected;
    public volatile int floorSelected;
    public volatile int newTestSelected;
    public volatile int newTaskMemberSelected;
    public volatile int totalSelected;
    public volatile int totalSkipped;

    public volatile long postSelectMs;
    public volatile int heavySelected;
    public volatile int deletedFiltered;
    public volatile int patternFiltered;

    public volatile long computeSelectionWallMs;
    public volatile long totalSelectWallMs;

    public void sampleHeap() {
        long used = currentHeapUsedBytes();
        if (used > peakHeapUsedBytes) {
            peakHeapUsedBytes = used;
        }
    }

    public long peakHeapUsedBytes() {
        return peakHeapUsedBytes;
    }

    public long loadHashOverlapMs() {
        long summed = goldenLoadMs + repoHashMs;
        return Math.max(0L, summed - loadAndHashWallMs);
    }

    public void finishTotal() {
        sampleHeap();
        totalSelectWallMs = nanosToMs(System.nanoTime() - startNanos);
    }

    public static long nanosToMs(long nanos) {
        return Math.max(0L, nanos / 1_000_000L);
    }

    private static long currentHeapUsedBytes() {
        Runtime rt = Runtime.getRuntime();
        return Math.max(0L, rt.totalMemory() - rt.freeMemory());
    }

    /** Formats structured {@code key=value} metrics with no local paths or property values. */
    public List<String> toLines() {
        List<String> out = new ArrayList<>();
        out.add(HEADER);
        out.add("totalSelectWallMs=" + totalSelectWallMs);
        out.add("computeSelectionWallMs=" + computeSelectionWallMs);
        out.add("manifestReadMs=" + manifestReadMs);
        out.add("manifestBytes=" + manifestBytes);
        out.add("manifestRows=" + manifestRows);
        out.add("manifestEntriesTotal=" + manifestEntriesTotal);
        out.add("manifestEntriesUnique=" + manifestEntriesUnique);
        out.add("manifestTraversalMs=" + manifestTraversalMs);
        out.add("coveredClassDirs=" + coveredClassDirs);
        out.add("loadAndHashWallMs=" + loadAndHashWallMs);
        out.add("goldenLoadMs=" + goldenLoadMs);
        out.add("repoHashMs=" + repoHashMs);
        out.add("loadHashOverlapMs=" + loadHashOverlapMs());
        out.add("goldenFormat=" + goldenFormat);
        out.add("goldenIndexedMode=" + (goldenIndexedMode ? 1 : 0));
        out.add("goldenBytes=" + goldenBytes);
        out.add("goldenAtoms=" + goldenAtoms);
        out.add("goldenTests=" + goldenTests);
        out.add("repoClassFiles=" + repoClassFiles);
        out.add("repoClassBytes=" + repoClassBytes);
        out.add("repoXmlResources=" + repoXmlResources);
        out.add("repoManifestsAndAssets=" + repoManifestsAndAssets);
        out.add("repoCurrentAtoms=" + repoCurrentAtoms);
        out.add("dynamicLookupsMs=" + dynamicLookupsMs);
        out.add("dynamicKeys=" + dynamicKeys);
        out.add("taskEnvironmentsMs=" + taskEnvironmentsMs);
        out.add("taskRows=" + taskRows);
        out.add("taskUniqueJobs=" + taskUniqueJobs);
        out.add("taskExternalJars=" + taskExternalJars.get());
        out.add("taskExternalJarBytes=" + taskExternalJarBytes.get());
        out.add("taskZipCacheHits=" + taskZipCacheHits.get());
        out.add("taskZipCacheMisses=" + taskZipCacheMisses.get());
        out.add("taskModuleJars=" + taskModuleJars.get());
        out.add("taskModuleJarBytes=" + taskModuleJarBytes.get());
        out.add("taskModJarCacheHits=" + taskModJarCacheHits.get());
        out.add("taskModJarCacheMisses=" + taskModJarCacheMisses.get());
        out.add("taskClassesDirs=" + taskClassesDirs.get());
        out.add("taskLooseHashReuses=" + taskLooseHashReuses.get());
        out.add("taskLooseHashFallbacks=" + taskLooseHashFallbacks.get());
        out.add("membershipDiscoveryMs=" + membershipDiscoveryMs);
        out.add("membershipClasses=" + membershipClasses);
        out.add("membershipTests=" + membershipTests);
        out.add("membershipJarIndexOpens=" + membershipJarIndexOpens.get());
        out.add("membershipTmemAtoms=" + membershipTmemAtoms);
        out.add("atomDiffMs=" + atomDiffMs);
        out.add("changedAtoms=" + changedAtoms);
        out.add("missingFromCurrent=" + missingFromCurrent);
        out.add("taskChangeAnalysisMs=" + taskChangeAnalysisMs);
        out.add("changedTasks=" + changedTasks);
        out.add("narrowedTasks=" + narrowedTasks);
        out.add("invalidatedTasks=" + invalidatedTasks);
        out.add("impactedSelectionMs=" + impactedSelectionMs);
        out.add("witnessSelected=" + witnessSelected);
        out.add("floorSelected=" + floorSelected);
        out.add("newTestSelected=" + newTestSelected);
        out.add("newTaskMemberSelected=" + newTaskMemberSelected);
        out.add("totalSelected=" + totalSelected);
        out.add("totalSkipped=" + totalSkipped);
        out.add("postSelectMs=" + postSelectMs);
        out.add("heavySelected=" + heavySelected);
        out.add("deletedFiltered=" + deletedFiltered);
        out.add("patternFiltered=" + patternFiltered);
        out.add("peakHeapUsedBytes=" + peakHeapUsedBytes);
        return out;
    }

    public void write(Path outFile) throws IOException {
        if (outFile.toAbsolutePath().getParent() != null) {
            Files.createDirectories(outFile.toAbsolutePath().getParent());
        }
        Files.write(outFile, toLines(), StandardCharsets.UTF_8);
    }

    /** Formats a compact multi-line report suitable for stdout when {@code --profile} is enabled. */
    public String formatSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "[axiom-profile] select total=%d ms (compute=%d ms, peakHeap=%.1f MiB)%n",
                totalSelectWallMs, computeSelectionWallMs, peakHeapUsedBytes / (1024.0 * 1024.0)));
        sb.append(String.format(Locale.ROOT,
                "  manifest-read      : %6d ms | rows=%d entries=%d (unique=%d) bytes=%d%n",
                manifestReadMs, manifestRows, manifestEntriesTotal, manifestEntriesUnique, manifestBytes));
        sb.append(String.format(Locale.ROOT,
                "  manifest-traversal : %6d ms | coveredClassDirs=%d%n",
                manifestTraversalMs, coveredClassDirs));
        sb.append(String.format(Locale.ROOT,
                "  load+hash (wall)   : %6d ms | golden=%d ms (%s indexed=%d bytes=%d atoms=%d tests=%d) | repo=%d ms (classes=%d bytes=%d atoms=%d) | overlap=%d ms%n",
                loadAndHashWallMs, goldenLoadMs, goldenFormat, goldenIndexedMode ? 1 : 0, goldenBytes, goldenAtoms, goldenTests,
                repoHashMs, repoClassFiles, repoClassBytes, repoCurrentAtoms, loadHashOverlapMs()));
        sb.append(String.format(Locale.ROOT,
                "  dynamic-lookups    : %6d ms | keys=%d%n",
                dynamicLookupsMs, dynamicKeys));
        sb.append(String.format(Locale.ROOT,
                "  task-environments  : %6d ms | rows=%d jobs=%d extJars=%d (bytes=%d zipHit=%d zipMiss=%d) modJars=%d (bytes=%d hit=%d miss=%d) classDirs=%d (looseReuse=%d fallback=%d)%n",
                taskEnvironmentsMs, taskRows, taskUniqueJobs,
                taskExternalJars.get(), taskExternalJarBytes.get(), taskZipCacheHits.get(), taskZipCacheMisses.get(),
                taskModuleJars.get(), taskModuleJarBytes.get(), taskModJarCacheHits.get(), taskModJarCacheMisses.get(),
                taskClassesDirs.get(), taskLooseHashReuses.get(), taskLooseHashFallbacks.get()));
        sb.append(String.format(Locale.ROOT,
                "  membership-discov  : %6d ms | classes=%d tests=%d jarOpens=%d tmem=%d%n",
                membershipDiscoveryMs, membershipClasses, membershipTests,
                membershipJarIndexOpens.get(), membershipTmemAtoms));
        sb.append(String.format(Locale.ROOT,
                "  atom-diff          : %6d ms | changed=%d missing=%d%n",
                atomDiffMs, changedAtoms, missingFromCurrent));
        sb.append(String.format(Locale.ROOT,
                "  task-change-analys : %6d ms | changed=%d narrowed=%d invalidated=%d%n",
                taskChangeAnalysisMs, changedTasks, narrowedTasks, invalidatedTasks));
        sb.append(String.format(Locale.ROOT,
                "  impacted-selection : %6d ms | run=%d (witness=%d floor=%d newTest=%d newTaskMember=%d) skip=%d%n",
                impactedSelectionMs, totalSelected, witnessSelected, floorSelected,
                newTestSelected, newTaskMemberSelected, totalSkipped));
        sb.append(String.format(Locale.ROOT,
                "  post-select        : %6d ms | heavy=%d deleted=%d filtered=%d",
                postSelectMs, heavySelected, deletedFiltered, patternFiltered));
        return sb.toString();
    }
}
