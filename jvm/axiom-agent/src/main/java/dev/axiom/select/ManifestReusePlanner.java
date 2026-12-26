package dev.axiom.select;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.axiom.runner.AxiomRunner;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Connects a {@link Stage1Selector.Stage1Plan} to a local baseline classpath manifest
 * ({@code classpaths.tsv} + optional {@code classpaths.tsv.env} sidecar), verifying every
 * unaffected row before allowing reuse and failing closed (expanding the plan or falling back
 * to full preparation) on missing/stale outputs, unknown graph edges, changed toolchains, or
 * ambiguous build logic.
 *
 * <p>Raw launch metadata ({@code .env} sidecars, JVM arguments, local absolute paths) is never
 * serialized into the machine-readable JSON plan; it stays strictly local to the seeded manifest.
 */
public final class ManifestReusePlanner {

    private static final int PLAN_SCHEMA_VERSION = 1;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ManifestReusePlanner() {}

    public record RawManifestRow(
            String modulePath,
            String taskName,
            Path moduleDir,
            String rowKey,
            String rawLine,
            String cpRaw,
            AxiomRunner.Launch launch) {}

    public record PreparationPlan(
            Stage1Selector.Stage1Plan stage1Plan,
            boolean fallbackToFull,
            List<String> fallbackReasons,
            String exportTask,
            List<String> gradleTasks,
            Set<String> modulesToPrepare,
            Map<String, Set<String>> moduleInclusionReasons,
            Map<String, Set<String>> expandedModuleReasons,
            Set<String> modulesReused,
            List<RawManifestRow> reusedRows,
            List<String> reusedEnvSidecarLines,
            int totalBaselineRows,
            long validationMs) {

        /** Writes the machine-readable JSON plan (zero raw launch metadata or local absolute paths). */
        public void writePlanJson(Path planOut) throws IOException {
            if (planOut.getParent() != null) Files.createDirectories(planOut.getParent());
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("schemaVersion", PLAN_SCHEMA_VERSION);
            doc.put("mode", fallbackToFull ? "full" : "scoped");
            doc.put("fallbackToFull", fallbackToFull);
            doc.put("fallbackReasons", fallbackReasons);
            doc.put("exportTask", exportTask);
            doc.put("gradleTasks", gradleTasks);
            doc.put("totalModules", modulesToPrepare.size() + modulesReused.size());
            doc.put("preparedModulesCount", modulesToPrepare.size());
            doc.put("reusedModulesCount", modulesReused.size());
            doc.put("verifiedReusedRows", reusedRows.size());
            doc.put("totalBaselineRows", totalBaselineRows);
            doc.put("validationMs", validationMs);

            List<Map<String, Object>> prepList = new ArrayList<>(modulesToPrepare.size());
            for (String mod : modulesToPrepare) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", mod);
                m.put("reasons", new ArrayList<>(moduleInclusionReasons.getOrDefault(mod, Set.of())));
                prepList.add(m);
            }
            doc.put("modulesToPrepare", prepList);
            doc.put("modulesReused", new ArrayList<>(modulesReused));

            List<Map<String, Object>> expList = new ArrayList<>(expandedModuleReasons.size());
            for (Map.Entry<String, Set<String>> e : expandedModuleReasons.entrySet()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.getKey());
                m.put("reasons", new ArrayList<>(e.getValue()));
                expList.add(m);
            }
            doc.put("expandedModules", expList);

            List<Map<String, Object>> classList = new ArrayList<>(stage1Plan.classifications().size());
            for (Stage1Selector.FileClassification fc : stage1Plan.classifications()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("relPath", fc.relPath());
                c.put("moduleId", fc.moduleId());
                c.put("kind", fc.kind().name());
                c.put("detail", fc.detail());
                classList.add(c);
            }
            doc.put("classifications", classList);
            doc.put("candidateTestsCount", stage1Plan.candidateTests().size());

            Files.writeString(planOut, GSON.toJson(doc) + "\n", StandardCharsets.UTF_8);
        }

        /** Writes qualified Gradle tasks (one per line) for a single Gradle invocation. */
        public void writeGradleTasks(Path tasksOut) throws IOException {
            if (tasksOut.getParent() != null) Files.createDirectories(tasksOut.getParent());
            String content = gradleTasks.isEmpty() ? "" : String.join("\n", gradleTasks) + "\n";
            Files.writeString(tasksOut, content, StandardCharsets.UTF_8);
        }

        /**
         * Seeds {@code outManifest} (and sibling {@code .env} sidecar with owner-only {@code 0600}
         * permissions) with verified unaffected rows so a single scoped Gradle invocation appends
         * fresh rows for {@link #modulesToPrepare()} to yield a complete manifest.
         *
         * <p>When {@link #fallbackToFull()} is true, removes any stale file at {@code outManifest}
         * and {@code outManifest + ".env"} so Gradle's full export starts clean.
         */
        public void writeSeededManifest(Path outManifest) throws IOException {
            if (outManifest.getParent() != null) Files.createDirectories(outManifest.getParent());
            Path envSidecar = Path.of(outManifest.toString() + ".env");
            if (fallbackToFull) {
                Files.deleteIfExists(outManifest);
                Files.deleteIfExists(envSidecar);
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (RawManifestRow r : reusedRows) {
                sb.append(r.rawLine()).append('\n');
            }
            Files.writeString(outManifest, sb.toString(), StandardCharsets.UTF_8);

            if (reusedEnvSidecarLines.isEmpty()) {
                Files.deleteIfExists(envSidecar);
            } else {
                writePrivateFile(envSidecar, String.join("\n", reusedEnvSidecarLines) + "\n");
            }
        }
    }

    /**
     * Plans scoped preparation without a baseline manifest (pure Stage-1 plan + qualified tasks).
     */
    public static PreparationPlan planWithoutBaseline(
            Stage1Selector.WorkspaceGraph graph,
            Stage1Selector.Stage1Plan stage1Plan,
            String exportTask) {
        String taskName = normalizeExportTask(exportTask);
        boolean fallback = stage1Plan.fallbackToFull();
        List<String> fallbackReasons = new ArrayList<>(stage1Plan.fallbackReasons());
        if (!fallback && !graph.graphVerified()) {
            fallback = true;
            fallbackReasons.add("no verified Gradle-exported module graph (--graph) supplied");
        }
        List<String> tasks = computeGradleTasks(stage1Plan.modulesToCompile(), graph, taskName, fallback, fallbackReasons);
        if (!fallback && tasks.size() == 1 && tasks.get(0).equals(taskName) && !stage1Plan.modulesToCompile().isEmpty()) {
            fallback = true;
        }
        Set<String> prepared = fallback ? new TreeSet<>(graph.modules().keySet()) : new TreeSet<>(stage1Plan.modulesToCompile());
        Set<String> reused = new TreeSet<>(graph.modules().keySet());
        reused.removeAll(prepared);
        return new PreparationPlan(
                stage1Plan,
                fallback,
                Collections.unmodifiableList(fallbackReasons),
                taskName,
                tasks,
                Collections.unmodifiableSet(prepared),
                copyReasonMap(stage1Plan.moduleInclusionReasons()),
                Map.of(),
                Collections.unmodifiableSet(reused),
                List.of(),
                List.of(),
                0,
                0L);
    }

    /**
     * Verifies unaffected rows from {@code baselineManifest} against the workspace, module graph,
     * toolchain, and disk outputs, expanding the preparation plan or falling back to full
     * preparation whenever any invariant cannot be proven.
     */
    public static PreparationPlan planWithBaseline(
            Path repoRoot,
            Stage1Selector.WorkspaceGraph graph,
            Stage1Selector.Stage1Plan stage1Plan,
            Path baselineManifest,
            String exportTask,
            Path expectedJavaHome,
            Set<String> dirtyWorkspaceFiles) throws IOException {
        long t0 = System.nanoTime();
        String taskName = normalizeExportTask(exportTask);
        Path normRepo = canonicalPath(repoRoot);

        Set<String> prepared = new TreeSet<>(stage1Plan.modulesToCompile());
        Map<String, Set<String>> reasons = new TreeMap<>();
        stage1Plan.moduleInclusionReasons().forEach((k, v) -> reasons.put(k, new TreeSet<>(v)));
        Map<String, Set<String>> expanded = new TreeMap<>();
        List<String> fallbackReasons = new ArrayList<>(stage1Plan.fallbackReasons());

        boolean fallback = stage1Plan.fallbackToFull();
        if (!graph.graphVerified()) {
            fallback = true;
            fallbackReasons.add("missing verified Gradle-exported module graph (--graph)");
        }
        if (baselineManifest == null || !Files.isRegularFile(baselineManifest)) {
            fallback = true;
            fallbackReasons.add("missing local baseline manifest");
        }

        if (fallback) {
            return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, 0, elapsedMs(t0));
        }

        // Read raw baseline rows (last-row-wins) + .env sidecar digests without constructing URLs
        List<RawManifestRow> rawRows = readRawManifestRows(baselineManifest);
        if (rawRows.isEmpty()) {
            fallbackReasons.add("baseline manifest contains no rows");
            return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, 0, elapsedMs(t0));
        }
        Path envSidecarPath = Path.of(baselineManifest.toString() + ".env");
        Map<String, String> envSidecarDigests = AxiomRunner.readEnvSidecarDigests(envSidecarPath);
        Map<String, String> rawEnvLineByRowId = readRawEnvSidecarLines(envSidecarPath);
        FileTime baselineMtime = Files.getLastModifiedTime(baselineManifest);

        // Pre-compute canonical module directories once (sorted longest-first for O(M) zero-syscall lookup)
        record CanonicalModule(String id, Path dir) {}
        Map<Path, String> dirToModId = new HashMap<>(graph.modules().size() * 2);
        List<CanonicalModule> canonicalModules = new ArrayList<>(graph.modules().size());
        for (Stage1Selector.ModuleNode node : graph.modules().values()) {
            Path realDir = canonicalPath(node.dir());
            dirToModId.put(realDir, node.id());
            canonicalModules.add(new CanonicalModule(node.id(), realDir));
        }
        canonicalModules.sort((a, b) -> Integer.compare(b.dir().toString().length(), a.dir().toString().length()));
        Map<String, Path> modIdToCanonicalDir = new HashMap<>(graph.modules().size() * 2);
        for (CanonicalModule cm : canonicalModules) {
            modIdToCanonicalDir.put(cm.id(), cm.dir());
        }

        // Build set of files already proven no-op by Stage-1 so mtime check ignores pure comment/docs edits
        Set<String> provenNoOpFiles = new HashSet<>();
        for (Stage1Selector.FileClassification fc : stage1Plan.classifications()) {
            if (fc.kind() == Stage1Selector.ChangeKind.NO_OP_NON_CODE
                    || fc.kind() == Stage1Selector.ChangeKind.NO_OP_COMMENT_ONLY) {
                provenNoOpFiles.add(fc.relPath().replace('\\', '/'));
            }
        }

        // Map every baseline row to its graph module and check workspace/graph/toolchain alignment
        Map<String, List<RawManifestRow>> rowsByMod = new LinkedHashMap<>();
        Map<String, String> releaseHashCache = new ConcurrentHashMap<>();
        String expectedJavaExecNorm = null;
        String expectedReleaseHash = null;
        if (expectedJavaHome != null) {
            Path normHome = expectedJavaHome.toAbsolutePath().normalize();
            Path bin = normHome.resolve("bin").resolve("java");
            if (!Files.isRegularFile(bin)) bin = normHome.resolve("bin").resolve("java.exe");
            expectedJavaExecNorm = bin.toAbsolutePath().normalize().toString();
            expectedReleaseHash = computeJavaReleaseHash(normHome);
        }

        for (RawManifestRow raw : rawRows) {
            Path normRowDir = raw.moduleDir() != null ? canonicalPath(raw.moduleDir()) : null;
            String modId = normRowDir != null ? dirToModId.get(normRowDir) : null;
            if (modId == null && graph.modules().containsKey(raw.modulePath())) {
                // Verify directory matches graph node
                Path graphDir = modIdToCanonicalDir.get(raw.modulePath());
                if (graphDir != null && graphDir.equals(normRowDir)) {
                    modId = raw.modulePath();
                }
            }
            if (modId == null) {
                fallbackReasons.add("baseline manifest row belongs to unknown or relocated module: " + raw.modulePath());
                return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
            }
            if (!normRowDir.startsWith(normRepo)) {
                fallbackReasons.add("baseline manifest row directory outside current workspace: " + raw.modulePath());
                return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
            }
            rowsByMod.computeIfAbsent(modId, k -> new ArrayList<>()).add(raw);
        }

        // Check toolchain compatibility across baseline rows (changed JDK -> full fallback)
        for (RawManifestRow raw : rawRows) {
            String tcErr = verifyToolchain(raw.launch(), expectedJavaExecNorm, expectedReleaseHash, releaseHashCache);
            if (tcErr != null) {
                fallbackReasons.add(tcErr);
                return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
            }
        }

        // Check if any dirty/untracked workspace file touches a module not yet in prepared
        if (dirtyWorkspaceFiles != null && !dirtyWorkspaceFiles.isEmpty()) {
            for (String dirty : dirtyWorkspaceFiles) {
                String normDirty = dirty.replace('\\', '/');
                if (provenNoOpFiles.contains(normDirty)) continue;
                Path absDirty = canonicalPath(normRepo.resolve(normDirty));
                String ownerMod = null;
                for (CanonicalModule cm : canonicalModules) {
                    if (absDirty.startsWith(cm.dir())) {
                        ownerMod = cm.id();
                        break;
                    }
                }
                if (ownerMod == null) {
                    if (isWorkspaceBuildRelevant(normDirty)) {
                        fallbackReasons.add("untracked/dirty root build file: " + normDirty);
                        return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
                    }
                } else if (!prepared.contains(ownerMod)) {
                    addExpanded(prepared, reasons, expanded, ownerMod, "dirty-workspace-file:" + normDirty);
                }
            }
        }

        // Validate every currently-unaffected module in parallel (outputs exist, sidecars valid,
        // no hidden repo classpath edges, no source files newer than baseline manifest)
        List<String> unaffectedCandidates = new ArrayList<>();
        for (String modId : graph.modules().keySet()) {
            if (!prepared.contains(modId)) unaffectedCandidates.add(modId);
        }

        // Cache canonicalPath, Files.exists, and isDirectory per raw path across rows
        Map<String, Path> canonicalEntryCache = new ConcurrentHashMap<>();
        Map<Path, Boolean> existsCache = new ConcurrentHashMap<>();
        Map<Path, Boolean> dirReadableCache = new ConcurrentHashMap<>();
        Map<Path, String> entryOwnerCache = new ConcurrentHashMap<>();
        String noOwner = "";
        List<String> unmappedEntries = Collections.synchronizedList(new ArrayList<>());

        // Per-module validation results: modId -> list of expansion reasons (empty = verified reusable)
        ConcurrentHashMap<String, List<String>> modFailures = new ConcurrentHashMap<>();
        // Also record repo-internal classpath module dependencies observed in each unaffected module
        ConcurrentHashMap<String, Set<String>> observedInternalDeps = new ConcurrentHashMap<>();

        unaffectedCandidates.parallelStream().forEach(modId -> {
            Path realModDir = modIdToCanonicalDir.get(modId);
            List<RawManifestRow> modRows = rowsByMod.get(modId);
            List<String> errs = new ArrayList<>();

            if (modRows == null || modRows.isEmpty()) {
                // If module has test sources, it must not be silently omitted
                if (moduleHasTestSources(realModDir)) {
                    errs.add("missing-baseline-manifest-row");
                }
                if (!errs.isEmpty()) modFailures.put(modId, errs);
                return;
            }

            Set<String> internalDeps = new HashSet<>();
            Pattern sepPat = Pattern.compile(Pattern.quote(File.pathSeparator));
            for (RawManifestRow raw : modRows) {
                AxiomRunner.Launch launch = raw.launch();
                // Only Gradle can re-evaluate custom input providers and file trees.
                if (launch.declaredInputs() != null) errs.add("refresh-declared-inputs:" + raw.taskName());
                if (!launch.incompleteFields().isEmpty()) {
                    errs.add("incomplete-launch-fields:" + String.join(",", launch.incompleteFields()));
                }
                if (launch.envOverridesHash() != null && !launch.envOverridesHash().isBlank()) {
                    String computed = envSidecarDigests.get(raw.rowKey());
                    if (computed == null || !launch.envOverridesHash().equals(computed)
                            || !rawEnvLineByRowId.containsKey(raw.rowKey())) {
                        errs.add("invalid-or-missing-env-sidecar:" + raw.taskName());
                    }
                }
                if (launch.testClassesDirs().isEmpty()) {
                    errs.add("missing-test-classes-dir-metadata:" + raw.taskName());
                } else {
                    for (Path tcd : launch.testClassesDirs()) {
                        boolean ok = dirReadableCache.computeIfAbsent(tcd, p -> Files.isDirectory(p) && Files.isReadable(p));
                        if (!ok) {
                            errs.add("missing-test-classes-dir:" + raw.taskName());
                            break;
                        }
                    }
                }
                int existingEntries = 0;
                for (String entry : sepPat.split(raw.cpRaw())) {
                    if (entry.isBlank()) continue;
                    Path ep = canonicalEntryCache.computeIfAbsent(entry, e -> canonicalPath(Path.of(e)));
                    boolean ex = existsCache.computeIfAbsent(ep, Files::exists);
                    if (!ex) {
                        // Match AxiomRunner.readManifest: optional dirs (e.g. build/resources/test or
                        // build/classes/java/main on test-only modules when compileJava is NO-SOURCE)
                        // may not exist; testClassesDirs are checked above, and missing archives fail closed.
                        String lowerE = entry.toLowerCase();
                        if (lowerE.endsWith(".jar") || lowerE.endsWith(".zip") || lowerE.endsWith(".aar")) {
                            errs.add("missing-runtime-classpath-entry:" + raw.taskName());
                            break;
                        }
                        continue;
                    }
                    existingEntries++;
                    if (ep.startsWith(normRepo)) {
                        String owner = entryOwnerCache.computeIfAbsent(ep, p -> {
                            for (CanonicalModule cm : canonicalModules) {
                                if (p.startsWith(cm.dir())) return cm.id();
                            }
                            return noOwner;
                        });
                        if (owner.isEmpty()) {
                            unmappedEntries.add(modId + " -> " + normRepo.relativize(ep));
                        } else if (!owner.equals(modId)) {
                            internalDeps.add(owner);
                        }
                    }
                }
                if (existingEntries == 0) {
                    errs.add("empty-classpath:" + raw.taskName());
                }
            }

            if (!internalDeps.isEmpty()) {
                observedInternalDeps.put(modId, internalDeps);
            }

            // Stale-output freshness check: any source/build file in this module newer than baselineManifest?
            if (errs.isEmpty()) {
                String staleFile = findStaleSourceInModule(normRepo, realModDir, baselineMtime, provenNoOpFiles);
                if (staleFile != null) {
                    errs.add("stale-outputs-source-newer-than-baseline:" + staleFile);
                }
            }

            if (!errs.isEmpty()) {
                modFailures.put(modId, errs);
            }
        });

        if (!unmappedEntries.isEmpty()) {
            fallbackReasons.add("unmapped repo classpath entry: " + unmappedEntries.get(0));
            return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
        }

        for (Map.Entry<String, List<String>> e : modFailures.entrySet()) {
            for (String r : e.getValue()) {
                addExpanded(prepared, reasons, expanded, e.getKey(), r);
            }
        }

        // Fixed-point check for hidden classpath edges not present in graph.directDeps:
        // If an unaffected module's classpath reads a module in `prepared` that is NOT in its
        // declared graph.directDeps, expand it conservatively!
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> e : observedInternalDeps.entrySet()) {
                String modId = e.getKey();
                if (prepared.contains(modId)) continue;
                Stage1Selector.ModuleNode node = graph.modules().get(modId);
                for (String depMod : e.getValue()) {
                    if (prepared.contains(depMod) && !node.directDeps().contains(depMod)) {
                        addExpanded(prepared, reasons, expanded, modId, "hidden-classpath-dep-on:" + depMod);
                        changed = true;
                    }
                }
            }
        }

        // If every module ended up needing preparation (e.g. clean checkout where build/ is empty),
        // fall back cleanly to full preparation so Gradle runs one clean full export.
        Set<String> reused = new TreeSet<>(graph.modules().keySet());
        reused.removeAll(prepared);
        if (reused.isEmpty() && !graph.modules().isEmpty()) {
            fallbackReasons.add("all modules require preparation (no reusable baseline modules on disk)");
            return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
        }

        // Build qualified Gradle tasks; if any prepared module cannot be qualified from root, fall back
        List<String> gradleTasks = computeGradleTasks(prepared, graph, taskName, false, fallbackReasons);
        if (!prepared.isEmpty() && gradleTasks.size() == 1 && gradleTasks.get(0).equals(taskName)) {
            return buildFullFallback(stage1Plan, graph, taskName, fallbackReasons, rawRows.size(), elapsedMs(t0));
        }

        // Collect verified reused raw manifest rows and their matching .env sidecar lines
        List<RawManifestRow> reusedRows = new ArrayList<>();
        List<String> reusedEnvLines = new ArrayList<>();
        for (String modId : reused) {
            List<RawManifestRow> modRows = rowsByMod.get(modId);
            if (modRows == null) continue;
            for (RawManifestRow raw : modRows) {
                reusedRows.add(raw);
                String envLine = rawEnvLineByRowId.get(raw.rowKey());
                if (envLine != null && !envLine.isBlank()) {
                    reusedEnvLines.add(envLine);
                }
            }
        }

        return new PreparationPlan(
                stage1Plan,
                false,
                Collections.unmodifiableList(fallbackReasons),
                taskName,
                gradleTasks,
                Collections.unmodifiableSet(prepared),
                copyReasonMap(reasons),
                copyReasonMap(expanded),
                Collections.unmodifiableSet(reused),
                Collections.unmodifiableList(reusedRows),
                Collections.unmodifiableList(reusedEnvLines),
                rawRows.size(),
                elapsedMs(t0));
    }

    private static PreparationPlan buildFullFallback(
            Stage1Selector.Stage1Plan stage1Plan,
            Stage1Selector.WorkspaceGraph graph,
            String taskName,
            List<String> fallbackReasons,
            int totalBaselineRows,
            long validationMs) {
        Set<String> allMods = new TreeSet<>(graph.modules().keySet());
        Map<String, Set<String>> reasons = new TreeMap<>();
        stage1Plan.moduleInclusionReasons().forEach((k, v) -> reasons.put(k, new TreeSet<>(v)));
        String fbReason = fallbackReasons.isEmpty() ? "full-fallback" : "full-fallback:" + fallbackReasons.get(0);
        for (String mod : allMods) {
            reasons.computeIfAbsent(mod, k -> new TreeSet<>()).add(fbReason);
        }
        return new PreparationPlan(
                stage1Plan,
                true,
                Collections.unmodifiableList(fallbackReasons),
                taskName,
                List.of(taskName),
                Collections.unmodifiableSet(allMods),
                copyReasonMap(reasons),
                Map.of(),
                Set.of(),
                List.of(),
                List.of(),
                totalBaselineRows,
                validationMs);
    }

    private static List<String> computeGradleTasks(
            Set<String> preparedModules,
            Stage1Selector.WorkspaceGraph graph,
            String taskName,
            boolean fallback,
            List<String> fallbackReasons) {
        if (fallback) return List.of(taskName);
        if (preparedModules.isEmpty()) return List.of();
        List<String> tasks = new ArrayList<>(preparedModules.size());
        for (String modId : preparedModules) {
            Stage1Selector.ModuleNode node = graph.modules().get(modId);
            if (node == null || !".".equals(node.compositeRoot()) || !modId.startsWith(":")) {
                fallbackReasons.add("module in non-root composite cannot be qualified from root: " + modId);
                return List.of(taskName);
            }
            tasks.add(":".equals(modId) ? ":" + taskName : modId + ":" + taskName);
        }
        Collections.sort(tasks);
        return Collections.unmodifiableList(tasks);
    }

    private static void addExpanded(
            Set<String> prepared,
            Map<String, Set<String>> allReasons,
            Map<String, Set<String>> expanded,
            String modId,
            String reason) {
        prepared.add(modId);
        allReasons.computeIfAbsent(modId, k -> new TreeSet<>()).add(reason);
        expanded.computeIfAbsent(modId, k -> new TreeSet<>()).add(reason);
    }

    private static String normalizeExportTask(String exportTask) {
        return (exportTask == null || exportTask.isBlank()) ? "axiomExportClasspath" : exportTask.trim();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static Map<String, Set<String>> copyReasonMap(Map<String, Set<String>> src) {
        Map<String, Set<String>> out = new TreeMap<>();
        src.forEach((k, v) -> out.put(k, Collections.unmodifiableSet(new TreeSet<>(v))));
        return Collections.unmodifiableMap(out);
    }

    private static List<RawManifestRow> readRawManifestRows(Path manifestFile) throws IOException {
        Map<String, RawManifestRow> byTask = new LinkedHashMap<>();
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", -1);
            if (parts.length < 3) continue;
            String mod = parts[0];
            String task = parts[1];
            Path modDir = parts.length >= 4 && !parts[2].isBlank() ? Path.of(parts[2]) : null;
            String cpRaw = parts.length >= 4 ? parts[3] : parts[2];
            String rowId = mod + "\t" + task + "\t" + modDir;
            if (cpRaw.isBlank()) {
                byTask.remove(rowId);
                continue;
            }
            AxiomRunner.Launch launch = parts.length >= 7 ? AxiomRunner.Launch.decode(parts[6]) : AxiomRunner.Launch.NONE;
            byTask.put(rowId, new RawManifestRow(mod, task, modDir, rowId, line, cpRaw, launch));
        }
        return new ArrayList<>(byTask.values());
    }

    private static Map<String, String> readRawEnvSidecarLines(Path envFile) throws IOException {
        Map<String, String> out = new HashMap<>();
        if (!Files.isRegularFile(envFile)) return out;
        // Format written by axiom-export.init.gradle.kts:
        // "$modPath\t${t.name}\t$modDir\t$digest\t$payloadB64" (last-row-wins per rowId)
        for (String line : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", -1);
            if (parts.length < 5) continue;
            String mod = parts[0];
            String task = parts[1];
            Path modDir = parts[2].isBlank() ? null : Path.of(parts[2]);
            String rowId = mod + "\t" + task + "\t" + modDir;
            out.put(rowId, line);
        }
        return out;
    }

    private static String verifyToolchain(
            AxiomRunner.Launch launch,
            String expectedJavaExecNorm,
            String expectedReleaseHash,
            Map<String, String> releaseHashCache) {
        String javaExec = launch.javaExecutable();
        if (javaExec != null && !javaExec.isBlank()) {
            Path execPath = Path.of(javaExec).toAbsolutePath().normalize();
            if (!Files.isRegularFile(execPath) || !Files.isExecutable(execPath)) {
                return "toolchain javaExecutable missing or not executable";
            }
            if (expectedJavaExecNorm != null && !execPath.toString().equals(expectedJavaExecNorm)) {
                return "toolchain javaExecutable changed vs --expected-java-home";
            }
            if (launch.javaRelease() != null) {
                Path javaHome = execPath.getParent() != null ? execPath.getParent().getParent() : null;
                if (javaHome != null) {
                    String currentHash = releaseHashCache.computeIfAbsent(
                            javaHome.toString(), k -> computeJavaReleaseHash(javaHome));
                    if (currentHash == null || !launch.javaRelease().equals(currentHash)) {
                        return "toolchain JDK release fingerprint changed";
                    }
                }
            }
        } else if (expectedReleaseHash != null && launch.javaRelease() != null
                && !expectedReleaseHash.equals(launch.javaRelease())) {
            return "toolchain JDK release fingerprint changed vs --expected-java-home";
        } else if (launch.javaRelease() != null) {
            String hostHome = System.getProperty("java.home");
            if (hostHome != null) {
                String currentHash = releaseHashCache.computeIfAbsent(
                        hostHome, k -> computeJavaReleaseHash(Path.of(hostHome)));
                if (currentHash != null && !launch.javaRelease().equals(currentHash)) {
                    return "toolchain JDK release fingerprint changed";
                }
            }
        }
        return null;
    }

    public static String computeJavaReleaseHash(Path javaHome) {
        if (javaHome == null) return null;
        Path release = javaHome.resolve("release");
        if (!Files.isRegularFile(release)) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(Files.readAllBytes(release));
            StringBuilder hex = new StringBuilder(32);
            for (int b = 0; b < 16; b++) {
                hex.append(Character.forDigit((dig[b] >> 4) & 0xF, 16))
                        .append(Character.forDigit(dig[b] & 0xF, 16));
            }
            return hex.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static Path canonicalPath(Path p) {
        if (p == null) return null;
        Path norm = p.toAbsolutePath().normalize();
        try {
            return norm.toRealPath();
        } catch (IOException e) {
            Path cur = norm.getParent();
            List<Path> tail = new ArrayList<>();
            if (norm.getFileName() != null) tail.add(norm.getFileName());
            while (cur != null && !Files.exists(cur)) {
                if (cur.getFileName() != null) tail.add(cur.getFileName());
                cur = cur.getParent();
            }
            if (cur != null) {
                try {
                    Path base = cur.toRealPath();
                    for (int i = tail.size() - 1; i >= 0; i--) {
                        base = base.resolve(tail.get(i));
                    }
                    return base;
                } catch (IOException ignored) {
                    // Fall through
                }
            }
            return norm;
        }
    }

    private static boolean moduleHasTestSources(Path modDir) {
        Path src = modDir.resolve("src");
        if (!Files.isDirectory(src)) return false;
        for (String name : List.of("test", "jvmTest", "androidTest", "commonTest", "testDebug")) {
            if (Files.isDirectory(src.resolve(name))) return true;
        }
        return false;
    }

    private static boolean isWorkspaceBuildRelevant(String normRel) {
        String lower = normRel.toLowerCase();
        return lower.endsWith(".gradle")
                || lower.endsWith(".gradle.kts")
                || lower.endsWith(".toml")
                || lower.endsWith("gradle.properties")
                || lower.startsWith("gradle/")
                || lower.startsWith("buildsrc/")
                || lower.startsWith("build-logic/");
    }

    private static String findStaleSourceInModule(
            Path normRepo,
            Path realModDir,
            FileTime baselineMtime,
            Set<String> provenNoOpFiles) {
        // Check module build.gradle(.kts) first (realModDir is already canonicalized)
        for (String bf : List.of("build.gradle.kts", "build.gradle")) {
            Path p = realModDir.resolve(bf);
            if (Files.isRegularFile(p)) {
                try {
                    if (Files.getLastModifiedTime(p).compareTo(baselineMtime) > 0) {
                        String rel = normRepo.relativize(p).toString().replace('\\', '/');
                        if (!provenNoOpFiles.contains(rel)) return rel;
                    }
                } catch (IOException e) {
                    return bf;
                }
            }
        }
        Path srcDir = realModDir.resolve("src");
        if (!Files.isDirectory(srcDir)) return null;
        String[] found = new String[1];
        try {
            Files.walkFileTree(srcDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && attrs.lastModifiedTime().compareTo(baselineMtime) > 0) {
                        String rel = normRepo.relativize(file).toString().replace('\\', '/');
                        if (!provenNoOpFiles.contains(rel)) {
                            found[0] = rel;
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    found[0] = "unreadable-src-file";
                    return FileVisitResult.TERMINATE;
                }
            });
        } catch (IOException | RuntimeException e) {
            return "unreadable-src-dir";
        }
        return found[0];
    }

    private static void writePrivateFile(Path path, String content) throws IOException {
        try {
            var perms = PosixFilePermissions.fromString("rw-------");
            if (!Files.exists(path)) {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(perms));
            } else {
                Files.setPosixFilePermissions(path, perms);
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            if (!Files.exists(path)) Files.createFile(path);
            path.toFile().setReadable(false, false);
            path.toFile().setWritable(false, false);
            path.toFile().setReadable(true, true);
            path.toFile().setWritable(true, true);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
