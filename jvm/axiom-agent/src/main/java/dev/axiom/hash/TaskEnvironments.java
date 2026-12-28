package dev.axiom.hash;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.SelectionProfile;
import dev.axiom.runner.AxiomRunner;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Per-test-task runtime environment atoms ({@code TASK:<taskKey>}), packaged Android resource
 * environment atoms ({@code TASK_RES:<taskKey>}), and task runnable-test membership atoms
 * ({@code TMEM:<taskKey>#<className>}).
 *
 * <p>Fingerprints are both <strong>sound</strong> and <strong>portable</strong> across machines,
 * worktrees, and Gradle transform cache directories:
 * <ul>
 *   <li>Every field and archive entry is length-prefixed to prevent framing ambiguity.</li>
 *   <li>Repository paths are normalized relative to {@code repoRoot} without altering non-path
 *       values (such as regex backslashes in system properties).</li>
 *   <li>The options in a task's {@code @argfile} count like its other JVM arguments. A file that only the
 *       JVM reads ({@code -XX:VMOptionsFile=}, {@code -XX:Flags=}) counts with its whole content.</li>
 *   <li>External and transformed JARs (including workspace-local {@code .gradle/} caches) are
 *       hashed by canonical ZIP content, accelerated by a content-addressed
 *       {@code (version, rawSHA256) -> canonicalZipDigest} disk cache.</li>
 *   <li>Repo-internal module JARs always hash their packaged class inventory and runtime
 *       {@code META-INF/MANIFEST.MF} attributes; a packaged {@code .class} entry's bytes are
 *       omitted only when proven byte-for-byte identical to a tracked loose {@code .class} file
 *       in {@link AxiomCanonicalHasher.HashStats#looseClassByteHashes()}.</li>
 *   <li>Android {@code R.jar} archives hash class and field structural schemas ({@code name},
 *       {@code descriptor}, {@code access}) via ASM so removing or renaming any resource field
 *       is detected while editing an existing string value remains surgical.</li>
 *   <li>{@code unit_test_config_directory} parses {@code com/android/tools/test_config.properties}
 *       with {@link Properties#load}, hashes the merged {@code AndroidManifest.xml} into
 *       {@code TASK:}, and hashes {@code android_resource_apk} and {@code android_merged_assets}
 *       into {@code TASK_RES:} for Robolectric witnesses.</li>
 * </ul>
 */
public final class TaskEnvironments {

    public static final String TASK_PREFIX = "TASK:";
    public static final String TASK_RES_PREFIX = "TASK_RES:";
    public static final String TMEM_PREFIX = "TMEM:";
    /** {@code HEIR:<task>|<test class>|<test>}: the test class inherits the {@code @Nested} class of the test. */
    public static final String HEIR_PREFIX = "HEIR:";
    /**
     * Starts the value of a {@code HEIR:} atom instead of {@code COND:}: a condition decides whether the class runs
     * the test, but no other class of the task has it. So a recorded run of the test there is a run of this class.
     */
    public static final String SOLE_HEIR = "SOLE:";
    public static final String TENV_TASK_PREFIX = "TENV_TASK|";
    public static final String TENV_ENTRY_PREFIX = "TENV_ENTRY|";
    /** Digest of an empty {@code cbytesMd} stream (every packaged/directory class matched a unique loose copy). */
    static final String EMPTY_CBYTES_DIGEST = hex16(sha256().digest(new byte[0]));

    private static final String REPO_PLACEHOLDER = "<REPO>";
    private static final int FINGERPRINT_VERSION = 4;
    private static final int MOD_JAR_CACHE_MAGIC = 0x41584D4A; // "AXMJ"
    private static final int MOD_JAR_CACHE_VERSION = 1;
    private static final int MAX_MOD_JAR_CACHE_ENTRIES = 4_000;
    private static final int MAX_MOD_JAR_CACHE_CLASSES = 300_000;

    /** In-process mirror of the content-addressed canonical ZIP digest cache: rawSHA256 -> canonicalDigest. */
    private static final ConcurrentHashMap<String, String> ZIP_DIGEST_CACHE = new ConcurrentHashMap<>();
    private static volatile Path loadedZipCachePath = null;

    /** Content-addressed structural cache for repo module JARs keyed by full raw SHA-256. */
    private record CachedModJar(
            String allVerifiedFullDigest,
            String manifestDigest,
            String resourcesDigest,
            String inventoryDigest,
            String[] classNames,
            String[] classRawHashes) {}

    private static ModuleJarCache moduleJars;

    private static synchronized ModuleJarCache moduleJarCache() {
        Path dir = cacheDir();
        Path path = dir == null ? null : dir.resolve("modjar-digests-v" + FINGERPRINT_VERSION);
        if (moduleJars == null || !java.util.Objects.equals(moduleJars.directory, path)) {
            moduleJars = new ModuleJarCache(path);
        }
        return moduleJars;
    }

    /** Per-thread reusable SHA-256 and I/O buffers to avoid per-entry allocations and provider lookups. */
    private static final class DigestScratch {
        private static final char[] HEX = "0123456789abcdef".toCharArray();
        final MessageDigest sha256;
        final byte[] ioBuf = new byte[32768];
        final byte[] intBuf = new byte[4];
        final byte[] digestBuf = new byte[32];
        final char[] hex32 = new char[32];
        final char[] hex64 = new char[64];

        DigestScratch() {
            this.sha256 = sha256();
        }

        String hashHex16(byte[] data) {
            sha256.reset();
            sha256.update(data);
            return finishHex16(sha256);
        }

        String finishHex16(MessageDigest md) {
            try {
                md.digest(digestBuf, 0, digestBuf.length);
            } catch (DigestException e) {
                throw new IllegalStateException(e);
            }
            for (int i = 0; i < 16; i++) {
                int v = digestBuf[i] & 0xFF;
                hex32[i * 2] = HEX[v >>> 4];
                hex32[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(hex32);
        }

        String finishHexFull(MessageDigest md) {
            try {
                md.digest(digestBuf, 0, digestBuf.length);
            } catch (DigestException e) {
                throw new IllegalStateException(e);
            }
            for (int i = 0; i < 32; i++) {
                int v = digestBuf[i] & 0xFF;
                hex64[i * 2] = HEX[v >>> 4];
                hex64[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(hex64);
        }
    }

    private static final ThreadLocal<DigestScratch> SCRATCH = ThreadLocal.withInitial(DigestScratch::new);

    /**
     * Validated, deduplicated classpath entry metadata shared across {@link #manifestCoveredClassDirs},
     * {@link #computeDetailed}, {@link TaskEnvironmentAnalysis}, and membership discovery so every
     * unique classpath path is resolved and classified once per selection.
     */
    public static final class ManifestContext {
        public record EntryInfo(
                String rawEntry,
                Path path,
                Path realPath,
                boolean exists,
                boolean isDirectory,
                boolean isRegularFile,
                String relPath,
                EntryKind kind) {}

        private final Path rawRepo;
        private final Path realRepo;
        private final List<String> repoPrefixes;
        private final Map<String, EntryInfo> entriesByRaw;
        private final Map<Path, Path> realPathCache;
        private final Set<String> coveredClassDirs;
        private final int totalEntries;

        ManifestContext(
                Path rawRepo,
                Path realRepo,
                List<String> repoPrefixes,
                Map<String, EntryInfo> entriesByRaw,
                Map<Path, Path> realPathCache,
                Set<String> coveredClassDirs,
                int totalEntries) {
            this.rawRepo = rawRepo;
            this.realRepo = realRepo;
            this.repoPrefixes = repoPrefixes;
            this.entriesByRaw = entriesByRaw;
            this.realPathCache = realPathCache;
            this.coveredClassDirs = coveredClassDirs;
            this.totalEntries = totalEntries;
        }

        public Set<String> coveredClassDirs() {
            return coveredClassDirs;
        }

        public int totalEntries() {
            return totalEntries;
        }

        public int uniqueEntries() {
            return entriesByRaw.size();
        }

        public EntryInfo entryInfo(String rawEntry) {
            return entriesByRaw.get(rawEntry);
        }

        public Path resolveRealPath(String rawEntry) {
            EntryInfo info = entriesByRaw.get(rawEntry);
            return info != null ? info.realPath() : TaskEnvironments.realPath(Path.of(rawEntry));
        }

        Path rawRepo() {
            return rawRepo;
        }

        Path realRepo() {
            return realRepo;
        }

        List<String> repoPrefixes() {
            return repoPrefixes;
        }

        Map<Path, Path> realPathCache() {
            return realPathCache;
        }
    }

    /**
     * Resolves and classifies every unique classpath entry in {@code manifestRows} once, in parallel.
     */
    public static ManifestContext prepareManifestContext(
            Path repoRoot, Map<String, AxiomRunner.ModuleClasspath> manifestRows) {
        Path rawRepo = repoRoot.toAbsolutePath().normalize();
        Path realRepo = realPath(repoRoot);
        List<String> repoPrefixes = buildRepoPrefixes(rawRepo, realRepo);
        if (manifestRows == null || manifestRows.isEmpty()) {
            return new ManifestContext(rawRepo, realRepo, repoPrefixes, Map.of(), new HashMap<>(), Set.of(), 0);
        }
        Set<String> uniqueRaw = new LinkedHashSet<>(2048);
        int total = 0;
        for (AxiomRunner.ModuleClasspath row : manifestRows.values()) {
            List<String> rawEntries = row.rawEntries();
            total += rawEntries.size();
            uniqueRaw.addAll(rawEntries);
        }
        List<String> uniqueList = new ArrayList<>(uniqueRaw);
        List<ManifestContext.EntryInfo> resolved = uniqueList.parallelStream()
                .map(rawEntry -> classifyRawEntry(rawEntry, realRepo))
                .toList();
        Map<String, ManifestContext.EntryInfo> byRaw = new HashMap<>(resolved.size() * 2);
        Map<Path, Path> realPaths = new HashMap<>(resolved.size() * 2);
        Set<String> coveredDirs = new java.util.HashSet<>();
        for (ManifestContext.EntryInfo info : resolved) {
            byRaw.put(info.rawEntry(), info);
            realPaths.put(info.path(), info.realPath());
            if (info.kind() == EntryKind.REPO_CLASSES_DIR && info.relPath() != null) {
                coveredDirs.add(info.relPath());
            }
        }
        return new ManifestContext(rawRepo, realRepo, repoPrefixes, byRaw, realPaths, coveredDirs, total);
    }

    private static ManifestContext.EntryInfo classifyRawEntry(String rawEntry, Path realRepo) {
        Path p = Path.of(rawEntry);
        Path realP = realPath(p);
        boolean isDir = Files.isDirectory(realP);
        boolean isFile = !isDir && Files.isRegularFile(realP);
        boolean exists = isDir || isFile || Files.exists(realP);
        String rel = repoRelative(realRepo, realP);
        if (rel == null || isWorkspaceGradleCache(rel)) {
            return new ManifestContext.EntryInfo(
                    rawEntry, p, realP, exists, isDir, isFile, null, EntryKind.EXTERNAL_CONTENT);
        }
        EntryKind kind = classifyRepoEntry(realRepo, realP, rel, isDir);
        return new ManifestContext.EntryInfo(rawEntry, p, realP, exists, isDir, isFile, rel, kind);
    }

    private TaskEnvironments() {}

    public static boolean isTaskAtom(String atomKey) {
        return atomKey != null && atomKey.startsWith(TASK_PREFIX);
    }

    public static boolean isTaskMetadataAtom(String atomKey) {
        return atomKey != null
                && (atomKey.startsWith(TENV_TASK_PREFIX) || atomKey.startsWith(TENV_ENTRY_PREFIX));
    }

    public static boolean isTaskEnvironmentAtom(String atomKey) {
        return atomKey != null
                && (atomKey.startsWith(TASK_PREFIX)
                        || atomKey.startsWith(TASK_RES_PREFIX)
                        || atomKey.startsWith(TMEM_PREFIX)
                        || atomKey.startsWith(HEIR_PREFIX)
                        || atomKey.startsWith(TENV_TASK_PREFIX)
                        || atomKey.startsWith(TENV_ENTRY_PREFIX));
    }

    public static boolean hasTaskAtoms(Map<String, String> atoms) {
        if (atoms == null || atoms.isEmpty()) return false;
        if (atoms instanceof java.util.SortedMap && ((java.util.SortedMap<String, String>) atoms).comparator() == null) {
            return !AscendingMaps.keysWithPrefix(atoms, TASK_PREFIX).isEmpty();
        }
        for (String key : atoms.keySet()) {
            if (key.startsWith(TASK_PREFIX)) return true;
        }
        return false;
    }

    /** Lightweight task attribution indices without hashing classpaths or JARs. */
    public record Attribution(
            Map<String, String> rowKeyToAtom,
            Map<String, String> dirAndTaskToAtom) {}

    /** Computes only {@code rowKeyToAtom} and {@code dirAndTaskToAtom} without touching classpath archives. */
    public static Attribution computeAttribution(
            Path repoRoot, Map<String, AxiomRunner.ModuleClasspath> manifestRows) {
        if (manifestRows == null || manifestRows.isEmpty()) {
            return new Attribution(Map.of(), Map.of());
        }
        Path realRepo = realPath(repoRoot);
        Map<String, String> rowKeyToAtom = new HashMap<>(manifestRows.size() * 2);
        Map<String, String> dirAndTaskToAtom = new HashMap<>(manifestRows.size() * 2);
        for (AxiomRunner.ModuleClasspath row : manifestRows.values()) {
            String atomKey = TASK_PREFIX + encodedTaskId(realRepo, row);
            rowKeyToAtom.put(row.key(), atomKey);
            if (row.moduleDir() != null) {
                dirAndTaskToAtom.put(dirAndTaskKey(row.moduleDir(), row.taskName()), atomKey);
            }
        }
        return new Attribution(rowKeyToAtom, dirAndTaskToAtom);
    }

    /**
     * Computed task environment atoms and lookup indices for linking witnesses to tasks.
     *
     * @param atoms {@code TASK:<taskKey>} and {@code TASK_RES:<taskKey>} atoms sorted by key
     * @param rowKeyToAtom manifest row key ({@link AxiomRunner.ModuleClasspath#key()}) to {@code TASK:} atom key
     * @param dirAndTaskToAtom canonical {@code realModDir + "\0" + taskName} to {@code TASK:} atom key
     * @param taskToResAtom {@code TASK:<taskKey>} to {@code TASK_RES:<taskKey>} for tasks with packaged Android resources
     */
    public record Computed(
            Map<String, String> atoms,
            Map<String, String> rowKeyToAtom,
            Map<String, String> dirAndTaskToAtom,
            Map<String, String> taskToResAtom,
            Map<String, TaskEnvironmentAnalysis.TaskSnapshot> taskSnapshots,
            Map<String, TaskEnvironmentAnalysis.EntrySnapshot> entrySnapshots,
            Map<String, Path> relPathToRealPath,
            Map<Path, String> realPathToRelPath) {

        public Computed(
                Map<String, String> atoms,
                Map<String, String> rowKeyToAtom,
                Map<String, String> dirAndTaskToAtom,
                Map<String, String> taskToResAtom) {
            this(atoms, rowKeyToAtom, dirAndTaskToAtom, taskToResAtom,
                    Map.of(), Map.of(), Map.of(), Map.of());
        }

        /**
         * Encodes per-task and deduplicated per-entry metadata atoms for persistence in the golden store.
         *
         * @param taskWitnessCapable per {@code TASK:} atom key, whether every sealed witnessed execution
         *     attributed to that task was recorded by a v2+ recorder with full class-availability probes
         */
        public Map<String, String> encodeMetadataAtoms(Map<String, Boolean> taskWitnessCapable) {
            return encodeMetadataAtoms(taskWitnessCapable, Set.of(), Map.of());
        }

        /** @param loadedUnread see {@link TaskEnvironmentAnalysis.TaskSnapshot}; no entry when the capture cannot tell */
        public Map<String, String> encodeMetadataAtoms(Map<String, Boolean> taskWitnessCapable,
                Set<String> withoutArchUnit, Map<String, Set<String>> loadedUnread) {
            if (taskSnapshots.isEmpty() && entrySnapshots.isEmpty()) return Map.of();
            Map<String, TaskEnvironmentAnalysis.TaskSnapshot> enriched = new TreeMap<>();
            for (Map.Entry<String, TaskEnvironmentAnalysis.TaskSnapshot> e : taskSnapshots.entrySet()) {
                boolean capable = taskWitnessCapable != null
                        && Boolean.TRUE.equals(taskWitnessCapable.get(e.getKey()));
                enriched.put(e.getKey(), e.getValue().withWitnessCapable(
                        capable, withoutArchUnit.contains(e.getKey()), loadedUnread.get(e.getKey())));
            }
            return TaskEnvironmentAnalysis.encodeAllMetadata(enriched, entrySnapshots);
        }

        public Map<String, String> encodeMetadataAtoms() {
            return encodeMetadataAtoms(Map.of());
        }
    }

    /** Canonical, checkout-portable {@code TASK:} atom key for one manifest row. */
    public static String taskAtomKey(Path repoRoot, AxiomRunner.ModuleClasspath row) {
        return TASK_PREFIX + encodedTaskId(realPath(repoRoot), row);
    }

    /** Corresponding {@code TASK_RES:} atom key for a {@code TASK:} atom key. */
    public static String taskResAtomKey(String taskAtomKey) {
        return TASK_RES_PREFIX + taskAtomKey.substring(TASK_PREFIX.length());
    }

    /**
     * Task membership atom key for {@code (taskAtomKey, testId)}.
     *
     * <p>Uses {@code |} as separator because {@link #encodedTaskId} percent-encodes {@code |} via
     * {@link AxiomProbes#encodeField}, so splitting on the first {@code |} unambiguously recovers
     * both {@code taskAtomKey} and {@code testId} (even when test method names contain {@code #}).
     */
    public static String membershipAtomKey(String taskAtomKey, String testId) {
        return TMEM_PREFIX + taskAtomKey.substring(TASK_PREFIX.length()) + "|" + testId;
    }

    /** Like {@link #membershipAtomKey}, for a test that {@code testClass} runs under the name of another class. */
    public static String heirAtomKey(String taskAtomKey, String testClass, String testId) {
        return HEIR_PREFIX + taskAtomKey.substring(TASK_PREFIX.length()) + "|" + testClass + "|" + testId;
    }

    /** The {@code {test class, test id}} of a {@link #heirAtomKey}. */
    public static String[] heirOf(String heirAtomKey) {
        String[] parts = heirAtomKey.split("\\|", 3);
        return new String[] {parts[1], parts[2]};
    }

    private static String encodedTaskId(Path realRepo, AxiomRunner.ModuleClasspath row) {
        String modulePart = null;
        if (row.moduleDir() != null) {
            String rel = repoRelative(realRepo, realPath(row.moduleDir()));
            if (rel != null) {
                modulePart = rel.isEmpty() ? "." : rel;
            }
        }
        if (modulePart == null) {
            modulePart = row.moduleId();
        }
        return AxiomProbes.encodeField(modulePart) + ":" + AxiomProbes.encodeField(row.taskName());
    }

    /** Canonical lookup key for exact witness task attribution ({@code task_dir} + {@code task_name}). */
    public static String dirAndTaskKey(Path moduleDir, String taskName) {
        return realPath(moduleDir).toString().replace('\\', '/') + "\0" + taskName;
    }

    /** Computes {@code TASK:} and {@code TASK_RES:} atoms for every row in {@code manifestRows}. */
    public static Map<String, String> compute(
            Path repoRoot,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            Map<String, Set<String>> looseClassByteHashes) {
        return computeDetailed(repoRoot, manifestRows, looseClassByteHashes).atoms();
    }

    /** Computes {@code TASK:} and {@code TASK_RES:} atoms together with row-key and {@code (modDir, taskName)} indices. */
    public static Computed computeDetailed(
            Path repoRoot,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            Map<String, Set<String>> looseClassByteHashes) {
        return computeDetailed(repoRoot, manifestRows, looseClassByteHashes, Map.of(), true);
    }

    /**
     * Computes {@code TASK:} and {@code TASK_RES:} atoms, optionally reusing path-specific loose
     * {@code .class} file SHA-256 digests from {@link AxiomCanonicalHasher.HashStats#looseFileByteHashes()}
     * and skipping retained per-entry class-name inventories during {@code select} until a task changes.
     */
    public static Computed computeDetailed(
            Path repoRoot,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, String> looseFileByteHashes,
            boolean retainInventories) {
        return computeDetailed(
                repoRoot, manifestRows, looseClassByteHashes, looseFileByteHashes, retainInventories, null, null);
    }

    /**
     * Computes {@code TASK:} and {@code TASK_RES:} atoms reusing an existing {@link ManifestContext}
     * and optionally recording per-category timings/counts into {@code profile}.
     */
    public static Computed computeDetailed(
            Path repoRoot,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, String> looseFileByteHashes,
            boolean retainInventories,
            ManifestContext sharedContext,
            SelectionProfile profile) {
        if (manifestRows == null || manifestRows.isEmpty()) {
            return new Computed(Map.of(), Map.of(), Map.of(), Map.of());
        }
        boolean cacheEnabled = !isCacheDisabled();
        if (cacheEnabled) ensureZipCacheLoaded();
        ModuleJarCache jarCache = cacheEnabled && !retainInventories ? moduleJarCache() : null;

        ManifestContext ctx = sharedContext != null
                ? sharedContext : prepareManifestContext(repoRoot, manifestRows);
        Path realRepo = ctx.realRepo();
        List<String> repoPrefixes = ctx.repoPrefixes();
        Map<String, Set<String>> trackedLoose = looseClassByteHashes == null ? Map.of() : looseClassByteHashes;
        Map<String, String> trackedFiles = looseFileByteHashes == null ? Map.of() : looseFileByteHashes;

        Map<Path, Path> realPathCache = new HashMap<>(ctx.realPathCache());
        Map<String, ClassifiedEntry> classCache = new HashMap<>(ctx.uniqueEntries() * 2 + 16);

        record HashJob(EntryKind kind, Path realEntryPath, Path moduleDir, String relPath) {}

        Set<HashJob> uniqueJobs = new LinkedHashSet<>();
        Map<HashJob, String> jobDigests = new ConcurrentHashMap<>();
        Map<HashJob, TaskEnvironmentAnalysis.EntryBreakdown> jobBreakdowns = new ConcurrentHashMap<>();
        Map<HashJob, UnitTestConfigPair> utCfgDigests = new ConcurrentHashMap<>();
        Map<String, String> jdkFingerprints = new ConcurrentHashMap<>();

        List<AxiomRunner.ModuleClasspath> rows = new ArrayList<>(manifestRows.values());
        // Read once: both passes must see the same argument files
        Map<AxiomRunner.ModuleClasspath, List<String>> jvmArgsByRow = new IdentityHashMap<>(rows.size() * 2);
        for (AxiomRunner.ModuleClasspath row : rows) {
            AxiomRunner.Launch launch = row.launch();
            if (launch.javaExecutable() != null) {
                jdkFingerprints.computeIfAbsent(launch.javaExecutable(),
                        exe -> fingerprintJdk(exe, repoPrefixes));
            }
            Path baseDir = row.workingDir();
            List<String> jvmArgs = row.expandedJvmArgs();
            jvmArgsByRow.put(row, jvmArgs);
            for (String arg : jvmArgs) {
                Path file = resolveExistingFileOfArgument(arg, baseDir);
                if (file != null) {
                    Path realFile = realPathCache.computeIfAbsent(file, TaskEnvironments::realPath);
                    uniqueJobs.add(new HashJob(EntryKind.EXTERNAL_CONTENT, realFile, null, null));
                }
            }
            for (String rawEntry : row.rawEntries()) {
                ClassifiedEntry classified = classCache.computeIfAbsent(rawEntry, r -> {
                    ManifestContext.EntryInfo info = ctx.entryInfo(r);
                    if (info != null) {
                        return new ClassifiedEntry(info.kind(), info.realPath(), info.relPath());
                    }
                    ManifestContext.EntryInfo fresh = classifyRawEntry(r, realRepo);
                    realPathCache.putIfAbsent(fresh.path(), fresh.realPath());
                    return new ClassifiedEntry(fresh.kind(), fresh.realPath(), fresh.relPath());
                });
                Path modDir = classified.kind() == EntryKind.REPO_UNIT_TEST_CONFIG ? row.moduleDir() : null;
                uniqueJobs.add(new HashJob(classified.kind(), classified.realPath(), modDir, classified.relPath()));
            }
        }
        if (profile != null) {
            profile.taskRows = rows.size();
            profile.taskUniqueJobs = uniqueJobs.size();
        }

        // Hash all unique jobs in parallel.
        AtomicBoolean zipCacheDirty = new AtomicBoolean(false);
        uniqueJobs.parallelStream().forEach(job -> {
            if (job.kind() == EntryKind.REPO_UNIT_TEST_CONFIG) {
                UnitTestConfigPair d = hashUnitTestConfigPair(
                        job.realEntryPath(), job.moduleDir(), repoPrefixes, zipCacheDirty, cacheEnabled, profile);
                utCfgDigests.put(job, d);
                jobDigests.put(job, d.taskConfigDigest());
            } else if (job.kind() == EntryKind.REPO_MOD_JAR) {
                TaskEnvironmentAnalysis.EntryBreakdown b = hashModuleJarSupplementsDetailed(
                        job.realEntryPath(), trackedLoose, retainInventories, jarCache, cacheEnabled, profile);
                jobBreakdowns.put(job, b);
                jobDigests.put(job, b.fullDigest());
            } else if (job.kind() == EntryKind.REPO_CLASSES_DIR) {
                TaskEnvironmentAnalysis.EntryBreakdown b = hashClassesDirSupplementsDetailed(
                        job.realEntryPath(), job.relPath(), trackedLoose, trackedFiles, retainInventories, profile);
                jobBreakdowns.put(job, b);
                jobDigests.put(job, b.fullDigest());
            } else {
                String digest = switch (job.kind()) {
                    case EXTERNAL_CONTENT, REPO_FULL_CONTENT ->
                            hashPathContent(job.realEntryPath(), zipCacheDirty, cacheEnabled, profile);
                    case REPO_R_JAR -> hashRJarSchema(job.realEntryPath());
                    case REPO_RESOURCE_DIR -> hashResourceDir(job.realEntryPath());
                    case REPO_MOD_JAR, REPO_CLASSES_DIR, REPO_UNIT_TEST_CONFIG -> "";
                };
                jobDigests.put(job, digest);
            }
        });
        if (cacheEnabled && zipCacheDirty.get()) {
            persistZipCache();
        }
        if (jarCache != null) jarCache.persist();

        // Pass 2: assemble each task's canonical length-prefixed fingerprint deterministically.
        Map<String, String> taskAtoms = new TreeMap<>();
        Map<String, String> rowKeyToAtom = new HashMap<>(rows.size() * 2);
        Map<String, String> dirAndTaskToAtom = new HashMap<>(rows.size() * 2);
        Map<String, String> taskToResAtom = new HashMap<>();
        Map<String, TaskEnvironmentAnalysis.TaskSnapshot> taskSnapshots = new TreeMap<>();
        Map<String, TaskEnvironmentAnalysis.EntrySnapshot> entrySnapshots = new TreeMap<>();
        Map<String, Path> relPathToRealPath = new HashMap<>();
        Map<Path, String> realPathToRelPath = new HashMap<>();

        for (AxiomRunner.ModuleClasspath row : rows) {
            String atomKey = TASK_PREFIX + encodedTaskId(realRepo, row);
            MessageDigest md = sha256();
            MessageDigest launchMd = sha256();
            updateField(md, "v", Integer.toString(FINGERPRINT_VERSION));
            updateField(launchMd, "v", Integer.toString(FINGERPRINT_VERSION));

            // 1. Launch & JVM configuration
            AxiomRunner.Launch launch = row.launch();
            updateBoth(md, launchMd, "maxHeap", row.maxHeap() == null ? "" : row.maxHeap());
            updateBoth(md, launchMd, "forkEvery", Long.toString(launch.forkEvery()));
            updateBoth(md, launchMd, "testFramework", launch.testFramework() == null ? "" : launch.testFramework());

            Path workDir = row.workingDir();
            updateBoth(md, launchMd, "workingDir", workDir == null ? "" : normalizeRepoPath(workDir, realRepo, repoPrefixes, realPathCache));
            String jdk = launch.javaExecutable() == null ? "" : jdkFingerprints.getOrDefault(launch.javaExecutable(), "");
            updateBoth(md, launchMd, "jdk", jdk);

            // System properties (sorted by key; preserve non-path values such as regex backslashes!)
            TreeMap<String, String> sortedProps = new TreeMap<>(row.systemProperties());
            for (Map.Entry<String, String> prop : sortedProps.entrySet()) {
                updateBoth(md, launchMd, "sysPropKey", prop.getKey());
                updateBoth(md, launchMd, "sysPropVal", normalizeRepoText(prop.getValue(), repoPrefixes));
            }

            // JVM arguments (ordered)
            for (String arg : jvmArgsByRow.get(row)) {
                Path file = resolveExistingFileOfArgument(arg, workDir);
                String fileHash = file == null ? null : jobDigests.getOrDefault(new HashJob(EntryKind.EXTERNAL_CONTENT,
                        realPathCache.computeIfAbsent(file, TaskEnvironments::realPath), null, null), "");
                if (file != null && arg.startsWith(JAVA_AGENT)) {
                    String opts = extractJavaAgentOptions(arg);
                    updateBoth(md, launchMd, "jvmArgAgent", fileHash);
                    updateBoth(md, launchMd, "jvmArgAgentOpts", normalizeRepoText(opts, repoPrefixes));
                } else {
                    updateBoth(md, launchMd, "jvmArg", normalizeRepoText(arg, repoPrefixes));
                    if (file != null) updateBoth(md, launchMd, "jvmArgFile", fileHash);
                }
            }

            // Include/exclude patterns, TestFilter, JUnit/TestNG discovery options, incomplete markers
            for (String inc : sortedCopy(launch.includes())) updateBoth(md, launchMd, "include", inc);
            for (String ex : sortedCopy(launch.excludes())) updateBoth(md, launchMd, "exclude", ex);
            for (String tag : sortedCopy(launch.includeTags())) updateBoth(md, launchMd, "includeTag", tag);
            for (String tag : sortedCopy(launch.excludeTags())) updateBoth(md, launchMd, "excludeTag", tag);
            for (String eng : sortedCopy(launch.includeEngines())) updateBoth(md, launchMd, "includeEngine", eng);
            for (String eng : sortedCopy(launch.excludeEngines())) updateBoth(md, launchMd, "excludeEngine", eng);
            for (String inc : sortedCopy(launch.filterIncludes())) updateBoth(md, launchMd, "filterInclude", inc);
            for (String ex : sortedCopy(launch.filterExcludes())) updateBoth(md, launchMd, "filterExclude", ex);
            if (launch.filterFailOnNoMatching() != null) {
                updateBoth(md, launchMd, "filterFailOnNoMatching", launch.filterFailOnNoMatching());
            }
            for (String cat : sortedCopy(launch.includeCategories())) updateBoth(md, launchMd, "includeCategory", cat);
            for (String cat : sortedCopy(launch.excludeCategories())) updateBoth(md, launchMd, "excludeCategory", cat);
            for (String grp : sortedCopy(launch.includeGroups())) updateBoth(md, launchMd, "includeGroup", grp);
            for (String grp : sortedCopy(launch.excludeGroups())) updateBoth(md, launchMd, "excludeGroup", grp);
            if (launch.declaredInputs() != null) {
                updateBoth(md, launchMd, "declaredInputs", launch.declaredInputs());
            }
            if (launch.envOverridesHash() != null) {
                updateBoth(md, launchMd, "envOverridesHash", launch.envOverridesHash());
            }
            for (String line : sortedCopy(launch.byClass())) updateBoth(md, launchMd, "byClass", line);
            for (String inc : sortedCopy(launch.incompleteFields())) updateBoth(md, launchMd, "incomplete", inc);

            // Test classes directories (ordered)
            for (Path dir : launch.testClassesDirs()) {
                updateBoth(md, launchMd, "testClassesDir", normalizeRepoPath(dir, realRepo, repoPrefixes, realPathCache));
            }
            String launchDigest = hex16(launchMd.digest());

            // 2. Runtime classpath entries (ordered)
            MessageDigest resMd = null;
            List<TaskEnvironmentAnalysis.TaskEntryRef> entryRefs = new ArrayList<>(row.rawEntries().size());
            for (String rawEntry : row.rawEntries()) {
                ClassifiedEntry classified = classCache.get(rawEntry);
                if (classified == null) continue;
                Path modDir = classified.kind() == EntryKind.REPO_UNIT_TEST_CONFIG ? row.moduleDir() : null;
                HashJob job = new HashJob(classified.kind(), classified.realPath(), modDir, classified.relPath());
                String digest = jobDigests.getOrDefault(job, "");
                if (classified.relPath() != null) {
                    relPathToRealPath.putIfAbsent(classified.relPath(), classified.realPath());
                    realPathToRelPath.putIfAbsent(classified.realPath(), classified.relPath());
                }
                switch (classified.kind()) {
                    case EXTERNAL_CONTENT -> {
                        updateField(md, "cpExt", digest);
                        entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                EntryKind.EXTERNAL_CONTENT,
                                TaskEnvironmentAnalysis.portableExternalLabel(classified.realPath()),
                                digest, "", "", ""));
                    }
                    case REPO_CLASSES_DIR -> {
                        updateField(md, "cpRepoClasses", classified.relPath());
                        updateField(md, "cpRepoClassesSup", digest);
                        TaskEnvironmentAnalysis.EntryBreakdown b = jobBreakdowns.get(job);
                        if (b != null) {
                            if (retainInventories && b.classInventory() != null) {
                                entrySnapshots.putIfAbsent(classified.relPath(),
                                        new TaskEnvironmentAnalysis.EntrySnapshot(b.inventoryDigest(), b.classInventory(), b.removalEvidence()));
                            }
                            entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                    EntryKind.REPO_CLASSES_DIR, classified.relPath(),
                                    b.primaryDigest(), "", b.cbytesDigest(), b.inventoryDigest()));
                        } else {
                            entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                    EntryKind.REPO_CLASSES_DIR, classified.relPath(), digest, "", "", ""));
                        }
                    }
                    case REPO_RESOURCE_DIR -> {
                        updateField(md, "cpRepoRes", classified.relPath());
                        updateField(md, "cpRepoResHash", digest);
                        entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                EntryKind.REPO_RESOURCE_DIR, classified.relPath(), digest, "", "", ""));
                    }
                    case REPO_R_JAR -> {
                        updateField(md, "cpRepoR", classified.relPath());
                        updateField(md, "cpRepoRSchema", digest);
                        entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                EntryKind.REPO_R_JAR, classified.relPath(), digest, "", "", ""));
                    }
                    case REPO_MOD_JAR -> {
                        updateField(md, "cpRepoModJar", classified.relPath());
                        updateField(md, "cpRepoModJarSup", digest);
                        TaskEnvironmentAnalysis.EntryBreakdown b = jobBreakdowns.get(job);
                        if (b != null) {
                            if (retainInventories && b.classInventory() != null) {
                                entrySnapshots.putIfAbsent(classified.relPath(),
                                        new TaskEnvironmentAnalysis.EntrySnapshot(b.inventoryDigest(), b.classInventory(), b.removalEvidence()));
                            }
                            entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                    EntryKind.REPO_MOD_JAR, classified.relPath(),
                                    b.primaryDigest(), b.secondaryDigest(), b.cbytesDigest(), b.inventoryDigest()));
                        } else {
                            entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                    EntryKind.REPO_MOD_JAR, classified.relPath(), digest, "", "", ""));
                        }
                    }
                    case REPO_UNIT_TEST_CONFIG -> {
                        updateField(md, "cpRepoUtCfg", classified.relPath());
                        updateField(md, "cpRepoUtCfgHash", digest);
                        entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                EntryKind.REPO_UNIT_TEST_CONFIG, classified.relPath(), digest, "", "", ""));
                        UnitTestConfigPair utd = utCfgDigests.get(job);
                        if (utd != null && !utd.resourceApkDigest().isEmpty()) {
                            if (resMd == null) resMd = sha256();
                            updateField(resMd, "utCfgRes", classified.relPath());
                            updateField(resMd, "utCfgResHash", utd.resourceApkDigest());
                        }
                    }
                    case REPO_FULL_CONTENT -> {
                        updateField(md, "cpRepoContent", classified.relPath());
                        updateField(md, "cpRepoContentHash", digest);
                        entryRefs.add(new TaskEnvironmentAnalysis.TaskEntryRef(
                                EntryKind.REPO_FULL_CONTENT, classified.relPath(), digest, "", "", ""));
                    }
                }
            }

            // Missing declared entries from manifest (e.g. a required jar deleted between builds)
            MessageDigest missingMd = sha256();
            for (String missing : row.missingEntries()) {
                String normMissing = normalizeRepoText(missing, repoPrefixes);
                updateBoth(md, missingMd, "cpMissing", normMissing);
            }
            String missingDigest = row.missingEntries().isEmpty() ? "" : hex16(missingMd.digest());

            String taskHash = hex16(md.digest());
            taskAtoms.put(atomKey, taskHash);
            taskSnapshots.put(atomKey, new TaskEnvironmentAnalysis.TaskSnapshot(
                    taskHash, launchDigest, missingDigest, entryRefs, false, false));
            rowKeyToAtom.put(row.key(), atomKey);
            if (row.moduleDir() != null) {
                dirAndTaskToAtom.put(dirAndTaskKey(row.moduleDir(), row.taskName()), atomKey);
            }
            if (resMd != null) {
                String resAtomKey = taskResAtomKey(atomKey);
                taskAtoms.put(resAtomKey, hex16(resMd.digest()));
                taskToResAtom.put(atomKey, resAtomKey);
            }
        }

        return new Computed(
                taskAtoms, rowKeyToAtom, dirAndTaskToAtom, taskToResAtom,
                taskSnapshots, entrySnapshots, relPathToRealPath, realPathToRelPath);
    }

    private static void updateBoth(MessageDigest md1, MessageDigest md2, String tag, String value) {
        updateField(md1, tag, value);
        updateField(md2, tag, value);
    }

    private record ClassifiedEntry(EntryKind kind, Path realPath, String relPath) {}

    enum EntryKind {
        EXTERNAL_CONTENT,
        REPO_CLASSES_DIR,
        REPO_RESOURCE_DIR,
        REPO_R_JAR,
        REPO_MOD_JAR,
        REPO_UNIT_TEST_CONFIG,
        REPO_FULL_CONTENT
    }

    static boolean isWorkspaceGradleCache(String rel) {
        String norm = rel.replace('\\', '/');
        return norm.startsWith(".gradle/")
                || norm.contains("/.gradle/caches/")
                || norm.contains("/.gradle/wrapper/");
    }

    private static EntryKind classifyRepoEntry(Path realRepo, Path entryPath, String rel, boolean isDirectory) {
        String norm = rel.replace('\\', '/');
        boolean underBuild = norm.startsWith("build/") || norm.contains("/build/");
        if (isDirectory) {
            if (Files.isRegularFile(entryPath.resolve("com/android/tools/test_config.properties"))) {
                return EntryKind.REPO_UNIT_TEST_CONFIG;
            }
            if (underBuild && isCoveredCompiledClassesDir(norm)) {
                return EntryKind.REPO_CLASSES_DIR;
            }
            if (underBuild && isStandardResourceDir(norm)) {
                return EntryKind.REPO_RESOURCE_DIR;
            }
            if (AxiomCanonicalHasher.isMavenClassesDir(realRepo, entryPath)) {
                return EntryKind.REPO_CLASSES_DIR;
            }
            // Any other directory (custom build outputs, runtime_library_classes_dir, asm_instrumented,
            // non-build dirs): hash full content conservatively.
            return EntryKind.REPO_FULL_CONTENT;
        }
        if (underBuild) {
            String fileName = entryPath.getFileName() != null ? entryPath.getFileName().toString() : "";
            if ("R.jar".equals(fileName)
                    || norm.contains("/compile_and_runtime_r_class_jar/")
                    || norm.contains("/r_class_jar/")) {
                return EntryKind.REPO_R_JAR;
            }
            if (norm.endsWith(".jar")
                    && (norm.contains("/intermediates/runtime_library_classes_jar/")
                            || norm.contains("/intermediates/runtime_app_classes_jar/")
                            || norm.contains("/build/libs/")
                            || norm.startsWith("build/libs/"))) {
                return EntryKind.REPO_MOD_JAR;
            }
        }
        // Checked-in vendor jars (e.g. libs/vendor.jar), ASM transform jars (transform*ClassesWithAsm/jars/*.jar),
        // or other archives not proven covered by loose .class hashing: hash full canonical content.
        return EntryKind.REPO_FULL_CONTENT;
    }

    /**
     * Returns repo-relative {@code /}-normalized paths of every covered compiled-classes directory
     * ({@link #isCoveredCompiledClassesDir}) present on any task's runtime classpath in
     * {@code manifestRows}. Non-covered classpath directories (such as
     * {@code jacoco_instrumented_classes}, {@code .transforms/}, or custom coverage outputs) are
     * hashed by full raw content ({@link EntryKind#REPO_FULL_CONTENT}) whenever they appear on a
     * task's manifest classpath.
     */
    public static Set<String> manifestCoveredClassDirs(
            Path repoRoot, Map<String, AxiomRunner.ModuleClasspath> manifestRows) {
        if (manifestRows == null || manifestRows.isEmpty()) {
            return Set.of();
        }
        return prepareManifestContext(repoRoot, manifestRows).coveredClassDirs();
    }

    /** Directories under {@code build/} whose loose {@code .class} files are scanned by {@link AxiomCanonicalHasher}. */
    private static boolean isCoveredCompiledClassesDir(String normRel) {
        if (AxiomCanonicalHasher.isExcludedBuildClassPath("/" + normRel)) {
            return false;
        }
        return normRel.contains("/build/classes/")
                || normRel.startsWith("build/classes/")
                || normRel.contains("/build/tmp/kotlin-classes/")
                || normRel.startsWith("build/tmp/kotlin-classes/")
                || normRel.contains("/build/tmp/kapt3/classes/")
                || normRel.startsWith("build/tmp/kapt3/classes/")
                || normRel.contains("/intermediates/built_in_kotlinc/")
                || normRel.contains("/intermediates/javac/")
                || normRel.contains("/generated/ksp/") && normRel.endsWith("/classes")
                || normRel.contains("/intermediates/classes/") && normRel.endsWith("/dirs");
    }

    private static boolean isStandardResourceDir(String normRel) {
        return normRel.contains("/build/resources/")
                || normRel.startsWith("build/resources/")
                || normRel.contains("/intermediates/java_res/")
                || (normRel.contains("/generated/ksp/") && normRel.endsWith("/resources"));
    }

    /**
     * Hashes the structural schema of every {@code .class} in an Android {@code R.jar} using ASM
     * (class name, access, superName, interfaces, and sorted {@code (fieldName, descriptor, access)})
     * without numeric constant values, plus any non-class entries (other than {@code MANIFEST.MF}).
     * Editing an existing string's text leaves the schema unchanged (keeping {@code R:android:*}
     * surgical), while removing/renaming/retyping any {@code R$*} class or field invalidates {@code TASK:}.
     */
    private static String hashRJarSchema(Path jarFile) {
        try (ZipFile zip = new ZipFile(jarFile.toFile())) {
            List<ZipEntry> entries = sortedZipEntries(zip);
            MessageDigest md = sha256();
            byte[] buf = new byte[8192];
            int occurrence = 0;
            String prevName = null;
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if ("META-INF/MANIFEST.MF".equals(name)) continue;
                occurrence = name.equals(prevName) ? occurrence + 1 : 0;
                prevName = name;
                updateLenPrefixed(md, name);
                updateInt(md, occurrence);
                if (name.endsWith(".class")) {
                    byte[] bytes = readZipEntryBytes(zip, entry, buf);
                    hashRClassSchema(bytes, md);
                } else {
                    byte[] bytes = readZipEntryBytes(zip, entry, buf);
                    updateField(md, "R", bytes);
                }
            }
            return hex16(md.digest());
        } catch (IOException e) {
            return hashPathContent(jarFile);
        }
    }

    private static void hashRClassSchema(byte[] bytecode, MessageDigest md) {
        try {
            ClassReader cr = new ClassReader(bytecode);
            List<String> fields = new ArrayList<>();
            String[] header = new String[1];
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String sig, String superName, String[] interfaces) {
                    String[] ifaces = interfaces == null ? new String[0] : interfaces.clone();
                    Arrays.sort(ifaces);
                    header[0] = access + "|" + name + "|" + superName + "|" + String.join(",", ifaces);
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor, String sig, Object value) {
                    fields.add(name + ":" + descriptor + ":" + access);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            Collections.sort(fields);
            updateField(md, "RC", header[0] == null ? "" : header[0]);
            updateInt(md, fields.size());
            for (String f : fields) {
                updateLenPrefixed(md, f);
            }
        } catch (RuntimeException badClass) {
            updateField(md, "RC_RAW", bytecode);
        }
    }

    /**
     * Hashes a repository module JAR ({@code runtime_library_classes_jar}, {@code build/libs/*.jar}):
     * <ul>
     *   <li>Always hashes the sorted packaged {@code .class} entry inventory (catches packaging rules
     *       that drop or rename a class even when the loose {@code .class} remains).</li>
     *   <li>For each {@code .class} entry, hashes its raw bytes UNLESS proven byte-for-byte identical
     *       to a tracked loose {@code .class} file in {@code looseClassByteHashes} (catches bytecode
     *       transforms, shading, or stale jars while keeping normal method edits surgical).</li>
     *   <li>Hashes runtime-relevant {@code META-INF/MANIFEST.MF} attributes ({@code Class-Path},
     *       {@code Multi-Release}, {@code Sealed}, etc.) and all non-class resources except
     *       {@code META-INF/*.kotlin_module}.</li>
     * </ul>
     */
    private static TaskEnvironmentAnalysis.EntryBreakdown hashModuleJarSupplementsDetailed(
            Path jarFile,
            Map<String, Set<String>> looseClassByteHashes,
            boolean retainInventory,
            ModuleJarCache jarCache,
            boolean cacheEnabled,
            SelectionProfile profile) {
        RawFileDigest rawFile = null;
        if (!retainInventory) {
            try {
                rawFile = readRawFileDigest(jarFile);
                if (profile != null) {
                    profile.taskModuleJars.incrementAndGet();
                    profile.taskModuleJarBytes.addAndGet(rawFile.bytes());
                }
                if (jarCache != null && rawFile.isZip()) {
                    CachedModJar hit = jarCache.bucket(rawFile.sha256()).get(rawFile.sha256());
                    if (hit != null && allClassesMatchUniqueLoose(hit, looseClassByteHashes)) {
                        if (profile != null) profile.taskModJarCacheHits.incrementAndGet();
                        return new TaskEnvironmentAnalysis.EntryBreakdown(
                                hit.allVerifiedFullDigest(),
                                hit.manifestDigest(),
                                hit.resourcesDigest(),
                                EMPTY_CBYTES_DIGEST,
                                hit.inventoryDigest(),
                                null,
                                Map.of());
                    }
                }
            } catch (IOException ignored) {
                // Fall through to ZipFile / fallback handler below
            }
            if (profile != null) profile.taskModJarCacheMisses.incrementAndGet();
        }
        try (ZipFile zip = new ZipFile(jarFile.toFile())) {
            List<ZipEntry> entries = sortedZipEntries(zip);
            MessageDigest md = sha256();
            MessageDigest manifestMd = sha256();
            MessageDigest resourcesMd = sha256();
            MessageDigest cbytesMd = sha256();
            DigestScratch scratch = SCRATCH.get();
            byte[] buf = scratch.ioBuf;
            TreeMap<String, Integer> inventory = retainInventory ? new TreeMap<>() : null;
            Map<String, String> removalEvidence = new HashMap<>();
            List<String> flatNames = retainInventory ? null : new ArrayList<>(Math.min(entries.size(), 1024));
            List<String> cachedClassHashes = (jarCache != null && rawFile != null && rawFile.isZip())
                    ? new ArrayList<>(Math.min(entries.size(), 1024)) : null;
            boolean allVerified = true;
            boolean hasDuplicateClasses = false;
            int occurrence = 0;
            String prevName = null;
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.startsWith("META-INF/") && name.endsWith(".kotlin_module")) continue;
                occurrence = name.equals(prevName) ? occurrence + 1 : 0;
                prevName = name;
                if ("META-INF/MANIFEST.MF".equals(name)) {
                    byte[] bytes = readZipEntryBytes(zip, entry, buf);
                    hashRuntimeManifest(bytes, md);
                    hashRuntimeManifest(bytes, manifestMd);
                    continue;
                }
                if (name.endsWith(".class")) {
                    updateField(md, "CNAME", name);
                    updateInt(md, occurrence);
                    if (occurrence > 0) hasDuplicateClasses = true;
                    String internalName = name.substring(0, name.length() - 6);
                    String rawHash;
                    byte[] bytes = null;
                    if (retainInventory) {
                        bytes = readZipEntryBytes(zip, entry, buf);
                        rawHash = scratch.hashHex16(bytes);
                    } else {
                        rawHash = hashZipEntryHex16(zip, entry, scratch);
                    }
                    if (inventory != null) {
                        inventory.merge(internalName, 1, Integer::sum);
                    } else {
                        flatNames.add(internalName);
                        if (cachedClassHashes != null) cachedClassHashes.add(rawHash);
                    }
                    Set<String> trackedHashes = looseClassByteHashes.get(internalName);
                    // Only omit raw bytes when there is a UNIQUE loose definition in the repo matching
                    // byte-for-byte. If multiple distinct variants exist (size > 1), hash the packaged
                    // bytes so switching the JAR between tracked variants always invalidates TASK:.
                    boolean unverified = trackedHashes == null || trackedHashes.size() != 1 || !trackedHashes.contains(rawHash);
                    if (unverified) {
                        allVerified = false;
                        updateField(md, "CBYTES", rawHash);
                    }
                    if (retainInventory && !unverified && occurrence == 0) {
                        String evidence = TaskEnvironmentAnalysis.generatedClassEvidence(internalName, bytes);
                        if (evidence != null) removalEvidence.put(internalName, evidence);
                    }
                    if (unverified || occurrence > 0) {
                        updateField(cbytesMd, "CNAME", name);
                        updateInt(cbytesMd, occurrence);
                        updateField(cbytesMd, "CBYTES", rawHash);
                    }
                    continue;
                }
                byte[] bytes = readZipEntryBytes(zip, entry, buf);
                updateField(md, "RES", name);
                updateInt(md, occurrence);
                updateLenPrefixed(md, bytes);
                updateField(resourcesMd, "RES", name);
                updateInt(resourcesMd, occurrence);
                updateLenPrefixed(resourcesMd, bytes);
            }
            String fullDigest = scratch.finishHex16(md);
            String manifestDigest = scratch.finishHex16(manifestMd);
            String resourcesDigest = scratch.finishHex16(resourcesMd);
            String cbytesDigest = scratch.finishHex16(cbytesMd);
            String invDigest = inventory != null ? hashInventory(inventory) : hashInventoryFromFlatNames(flatNames);
            if (jarCache != null && rawFile != null && rawFile.isZip()
                    && allVerified && !hasDuplicateClasses && cachedClassHashes != null
                    && cachedClassHashes.size() == flatNames.size()) {
                jarCache.bucket(rawFile.sha256()).put(rawFile.sha256(), new CachedModJar(
                        fullDigest, manifestDigest, resourcesDigest, invDigest,
                        flatNames.toArray(new String[0]),
                        cachedClassHashes.toArray(new String[0])));
            }
            return new TaskEnvironmentAnalysis.EntryBreakdown(
                    fullDigest,
                    manifestDigest,
                    resourcesDigest,
                    cbytesDigest,
                    invDigest,
                    inventory,
                    removalEvidence);
        } catch (IOException e) {
            String fallback = hashPathContent(jarFile, new AtomicBoolean(false), cacheEnabled, null);
            return new TaskEnvironmentAnalysis.EntryBreakdown(
                    fallback, fallback, fallback, fallback, "", null);
        }
    }

    private static boolean allClassesMatchUniqueLoose(
            CachedModJar cached, Map<String, Set<String>> looseClassByteHashes) {
        String[] names = cached.classNames();
        String[] hashes = cached.classRawHashes();
        for (int i = 0; i < names.length; i++) {
            Set<String> tracked = looseClassByteHashes.get(names[i]);
            if (tracked == null || tracked.size() != 1 || !tracked.contains(hashes[i])) {
                return false;
            }
        }
        return true;
    }

    private static String hashZipEntryHex16(ZipFile zip, ZipEntry entry, DigestScratch scratch) throws IOException {
        MessageDigest entryMd = scratch.sha256;
        entryMd.reset();
        byte[] buf = scratch.ioBuf;
        try (InputStream in = zip.getInputStream(entry)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                entryMd.update(buf, 0, n);
            }
        }
        return scratch.finishHex16(entryMd);
    }

    /**
     * Canonically hashes ALL attributes of {@code META-INF/MANIFEST.MF} (main attributes sorted by
     * case-insensitive name + all per-entry attribute sections sorted by entry name and
     * case-insensitive attribute name). Every manifest attribute can be observed at runtime via
     * {@link Package#getImplementationVersion()}, {@link ClassLoader#getResources(String)}, or the
     * JVM loader ({@code Class-Path}, {@code Multi-Release}, {@code Sealed}, etc.).
     */
    private static void hashRuntimeManifest(byte[] manifestBytes, MessageDigest md) {
        try {
            Manifest manifest = new Manifest(new java.io.ByteArrayInputStream(manifestBytes));
            Attributes main = manifest.getMainAttributes();
            TreeMap<String, String> sortedMain = new TreeMap<>();
            for (Map.Entry<Object, Object> e : main.entrySet()) {
                sortedMain.put(String.valueOf(e.getKey()).toLowerCase(java.util.Locale.ROOT), String.valueOf(e.getValue()));
            }
            updateField(md, "MF_MAIN", Integer.toString(sortedMain.size()));
            for (Map.Entry<String, String> e : sortedMain.entrySet()) {
                updateLenPrefixed(md, e.getKey());
                updateLenPrefixed(md, e.getValue());
            }
            TreeMap<String, TreeMap<String, String>> sortedEntries = new TreeMap<>();
            for (Map.Entry<String, Attributes> e : manifest.getEntries().entrySet()) {
                TreeMap<String, String> attrs = new TreeMap<>();
                for (Map.Entry<Object, Object> ae : e.getValue().entrySet()) {
                    attrs.put(String.valueOf(ae.getKey()).toLowerCase(java.util.Locale.ROOT), String.valueOf(ae.getValue()));
                }
                if (!attrs.isEmpty()) {
                    sortedEntries.put(e.getKey(), attrs);
                }
            }
            updateField(md, "MF_ENTRIES", Integer.toString(sortedEntries.size()));
            for (Map.Entry<String, TreeMap<String, String>> e : sortedEntries.entrySet()) {
                updateLenPrefixed(md, e.getKey());
                updateInt(md, e.getValue().size());
                for (Map.Entry<String, String> ae : e.getValue().entrySet()) {
                    updateLenPrefixed(md, ae.getKey());
                    updateLenPrefixed(md, ae.getValue());
                }
            }
        } catch (IOException e) {
            updateField(md, "MF_RAW", manifestBytes);
        }
    }

    /**
     * For a compiled class directory covered by {@link AxiomCanonicalHasher}:
     * <ul>
     *   <li>Always hashes the sorted {@code .class} file inventory ({@code CNAME}) so removing a
     *       class from this classpath directory is detected even if another variant keeps a copy.</li>
     *   <li>Hashes raw {@code .class} bytes unless proven equal to the unique loose definition in
     *       {@code looseClassByteHashes}.</li>
     *   <li>Hashes any supplementary non-{@code .class} files (other than {@code META-INF/*.kotlin_module}).</li>
     * </ul>
     */
    private static TaskEnvironmentAnalysis.EntryBreakdown hashClassesDirSupplementsDetailed(
            Path dir,
            String dirRelPath,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, String> looseFileByteHashes,
            boolean retainInventory,
            SelectionProfile profile) {
        if (profile != null) profile.taskClassesDirs.incrementAndGet();
        try {
            List<Path> files = filesBelow(dir);
            MessageDigest md = sha256();
            MessageDigest supMd = sha256();
            MessageDigest cbytesMd = sha256();
            TreeMap<String, Integer> inventory = retainInventory ? new TreeMap<>() : null;
            List<String> flatNames = retainInventory ? null : new ArrayList<>(Math.min(files.size(), 1024));
            String relPrefix = (dirRelPath == null || dirRelPath.isEmpty()) ? "" : (dirRelPath + "/");
            int looseReuses = 0;
            int looseFallbacks = 0;
            for (Path f : files) {
                String rel = dir.relativize(f).toString().replace('\\', '/');
                if (rel.startsWith("META-INF/") && rel.endsWith(".kotlin_module")) continue;
                if (rel.endsWith(".class")) {
                    updateField(md, "CNAME", rel);
                    String internalName = rel.substring(0, rel.length() - 6);
                    if (inventory != null) {
                        inventory.merge(internalName, 1, Integer::sum);
                    } else {
                        flatNames.add(internalName);
                    }
                    // Reuse exact path-specific raw byte hash from AxiomCanonicalHasher when available.
                    String precomputed = (looseFileByteHashes != null && !looseFileByteHashes.isEmpty() && !relPrefix.isEmpty())
                            ? looseFileByteHashes.get(relPrefix + rel) : null;
                    String h;
                    if (precomputed != null) {
                        h = precomputed;
                        looseReuses++;
                    } else {
                        h = sha256Hex16(contentOf(f));
                        looseFallbacks++;
                    }
                    Set<String> tracked = looseClassByteHashes.get(internalName);
                    if (tracked != null && tracked.size() == 1 && tracked.contains(h)) {
                        continue;
                    }
                    updateField(md, "CBYTES", h);
                    updateField(cbytesMd, "CNAME", rel);
                    updateField(cbytesMd, "CBYTES", h);
                    continue;
                }
                byte[] bytes = contentOf(f);
                updateField(md, "SUP", rel);
                updateLenPrefixed(md, bytes);
                updateField(supMd, "SUP", rel);
                updateLenPrefixed(supMd, bytes);
            }
            if (profile != null) {
                if (looseReuses > 0) profile.taskLooseHashReuses.addAndGet(looseReuses);
                if (looseFallbacks > 0) profile.taskLooseHashFallbacks.addAndGet(looseFallbacks);
            }
            String invDigest = inventory != null ? hashInventory(inventory) : hashInventoryFromFlatNames(flatNames);
            return new TaskEnvironmentAnalysis.EntryBreakdown(
                    hex16(md.digest()),
                    hex16(supMd.digest()),
                    "",
                    hex16(cbytesMd.digest()),
                    invDigest,
                    inventory);
        } catch (IOException e) {
            String err = "unreadable:" + e.getClass().getSimpleName();
            return new TaskEnvironmentAnalysis.EntryBreakdown(err, err, "", err, "", null);
        }
    }

    /** On-demand class inventory reader used during {@code select} only for entries whose inventory digest changed. */
    static TaskEnvironmentAnalysis.EntrySnapshot readEntryInventory(EntryKind kind, Path entryPath) {
        if (entryPath == null || !Files.exists(entryPath)) return null;
        try {
            TreeMap<String, Integer> inv = new TreeMap<>();
            if (kind == EntryKind.REPO_MOD_JAR) {
                try (ZipFile zip = new ZipFile(entryPath.toFile())) {
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory()) continue;
                        String name = e.getName();
                        if (name.endsWith(".class")) {
                            inv.merge(name.substring(0, name.length() - 6), 1, Integer::sum);
                        }
                    }
                }
            } else if (kind == EntryKind.REPO_CLASSES_DIR) {
                try (Stream<Path> walk = Files.walk(entryPath)) {
                    walk.filter(Files::isRegularFile).forEach(f -> {
                        String rel = entryPath.relativize(f).toString().replace('\\', '/');
                        if (rel.endsWith(".class")) {
                            inv.merge(rel.substring(0, rel.length() - 6), 1, Integer::sum);
                        }
                    });
                }
            } else {
                return null;
            }
            return new TaskEnvironmentAnalysis.EntrySnapshot(hashInventory(inv), inv);
        } catch (IOException e) {
            return null;
        }
    }

    static String hashInventory(TreeMap<String, Integer> inventory) {
        MessageDigest invMd = sha256();
        updateInt(invMd, inventory.size());
        for (Map.Entry<String, Integer> e : inventory.entrySet()) {
            updateLenPrefixed(invMd, e.getKey());
            updateInt(invMd, e.getValue());
        }
        return hex16(invMd.digest());
    }

    private static String hashInventoryFromFlatNames(List<String> names) {
        if (names.isEmpty()) {
            MessageDigest invMd = sha256();
            updateInt(invMd, 0);
            return hex16(invMd.digest());
        }
        Collections.sort(names);
        int unique = 1;
        for (int i = 1; i < names.size(); i++) {
            if (!names.get(i).equals(names.get(i - 1))) unique++;
        }
        MessageDigest invMd = sha256();
        updateInt(invMd, unique);
        int i = 0;
        while (i < names.size()) {
            String key = names.get(i);
            int j = i + 1;
            while (j < names.size() && names.get(j).equals(key)) j++;
            updateLenPrefixed(invMd, key);
            updateInt(invMd, j - i);
            i = j;
        }
        return hex16(invMd.digest());
    }

    /**
     * Hashes all files in a standard Gradle/Android resource output directory ({@code build/resources/*},
     * {@code java_res/*}), skipping only Kotlin compiler metadata ({@code META-INF/*.kotlin_module}).
     * Catches {@code junit-platform.properties}, {@code robolectric.properties}, Mockito extensions,
     * {@code META-INF/services/*}, and filtered/generated test resources.
     */
    private static String hashResourceDir(Path dir) {
        try {
            List<Path> files = filesBelow(dir);
            MessageDigest md = sha256();
            for (Path f : files) {
                String rel = dir.relativize(f).toString().replace('\\', '/');
                if (rel.startsWith("META-INF/") && rel.endsWith(".kotlin_module")) continue;
                updateField(md, "RES", rel);
                updateLenPrefixed(md, contentOf(f));
            }
            return hex16(md.digest());
        } catch (IOException e) {
            return "unreadable:" + e.getClass().getSimpleName();
        }
    }

    /**
     * Parses AGP's {@code com/android/tools/test_config.properties} via {@link Properties#load}:
     * <ul>
     *   <li>Normalized properties + {@code android_merged_manifest} content go into {@code TASK:}.</li>
     *   <li>{@code android_resource_apk} canonical ZIP content + {@code android_merged_assets}
     *       directory content go into {@code TASK_RES:} (attached to {@code ENV:robolectric} witnesses).</li>
     * </ul>
     */
    private record UnitTestConfigPair(String taskConfigDigest, String resourceApkDigest) {}

    private static UnitTestConfigPair hashUnitTestConfigPair(
            Path configDir,
            Path moduleDir,
            List<String> repoPrefixes,
            AtomicBoolean cacheDirty,
            boolean cacheEnabled,
            SelectionProfile profile) {
        Path propsFile = configDir.resolve("com/android/tools/test_config.properties");
        MessageDigest cfgMd = sha256();
        MessageDigest resMd = sha256();
        boolean hasRes = false;
        try {
            Properties props = new Properties();
            String rawText = Files.readString(propsFile, StandardCharsets.UTF_8);
            props.load(new StringReader(rawText));
            TreeSet<String> keys = new TreeSet<>();
            for (String name : props.stringPropertyNames()) keys.add(name);
            for (String k : keys) {
                String v = props.getProperty(k, "");
                updateField(cfgMd, "propKey", k);
                updateField(cfgMd, "propVal", normalizeRepoText(v, repoPrefixes));
            }
            String mergedManifestProp = props.getProperty("android_merged_manifest");
            if (mergedManifestProp != null && !mergedManifestProp.isBlank()) {
                Path manifestPath = resolveAgainstModule(mergedManifestProp, moduleDir);
                if (Files.isRegularFile(manifestPath)) {
                    String content = Files.readString(manifestPath, StandardCharsets.UTF_8);
                    updateField(cfgMd, "mergedManifest", normalizeRepoText(content, repoPrefixes));
                } else {
                    updateField(cfgMd, "mergedManifest", "MISSING");
                }
            }
            String resourceApkProp = props.getProperty("android_resource_apk");
            if (resourceApkProp != null && !resourceApkProp.isBlank()) {
                Path apkPath = resolveAgainstModule(resourceApkProp, moduleDir);
                hasRes = true;
                updateField(resMd, "resourceApk",
                        Files.exists(apkPath) ? hashPathContent(apkPath, cacheDirty, cacheEnabled, profile) : "MISSING");
            }
            String mergedAssetsProp = props.getProperty("android_merged_assets");
            if (mergedAssetsProp != null && !mergedAssetsProp.isBlank()) {
                Path assetsPath = resolveAgainstModule(mergedAssetsProp, moduleDir);
                hasRes = true;
                updateField(resMd, "mergedAssets",
                        Files.exists(assetsPath) ? hashPathContent(assetsPath, cacheDirty, cacheEnabled, profile) : "MISSING");
            }
            // Also hash any sibling files in configDir (e.g. junit-platform.properties placed
            // alongside com/android/tools/test_config.properties in a shared resource directory).
            List<Path> siblings = filesBelow(configDir);
            for (Path f : siblings) {
                String rel = configDir.relativize(f).toString().replace('\\', '/');
                if ("com/android/tools/test_config.properties".equals(rel)) continue;
                if (rel.startsWith("META-INF/") && rel.endsWith(".kotlin_module")) continue;
                updateField(cfgMd, "siblingRes", rel);
                updateLenPrefixed(cfgMd, contentOf(f));
            }
        } catch (IOException e) {
            updateField(cfgMd, "err", e.getClass().getName());
        }
        return new UnitTestConfigPair(hex16(cfgMd.digest()), hasRes ? hex16(resMd.digest()) : "");
    }

    private static Path resolveAgainstModule(String propValue, Path moduleDir) {
        Path p = Path.of(propValue.trim());
        if (!p.isAbsolute() && moduleDir != null) {
            p = moduleDir.resolve(p);
        }
        return realPath(p);
    }

    /**
     * Canonical content hash of a file or directory:
     * <ul>
     *   <li>ZIP/JAR/APK archives: content-addressed lookup by full raw SHA-256 in the canonical ZIP
     *       digest cache; on miss, SHA-256 over length-prefixed sorted {@code (entryName, occurrence,
     *       uncompressedBytes)}.</li>
     *   <li>Other regular files: SHA-256 of raw file bytes.</li>
     *   <li>Directories: SHA-256 over length-prefixed sorted {@code (relativePath, fileBytes)}.</li>
     * </ul>
     */
    static String hashPathContent(Path path) {
        return hashPathContent(path, new AtomicBoolean(false), !isCacheDisabled(), null);
    }

    private record RawFileDigest(String sha256, long bytes, boolean isZip) {}

    private static RawFileDigest readRawFileDigest(Path file) throws IOException {
        DigestScratch scratch = SCRATCH.get();
        MessageDigest md = scratch.sha256;
        md.reset();
        byte[] buf = scratch.ioBuf;
        byte[] magic = new byte[4];
        int magicLen = 0;
        long total = 0L;
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (magicLen < 4) {
                    int take = Math.min(4 - magicLen, n);
                    System.arraycopy(buf, 0, magic, magicLen, take);
                    magicLen += take;
                }
                md.update(buf, 0, n);
                total += n;
            }
        }
        boolean isZip = magicLen == 4
                && magic[0] == 'P' && magic[1] == 'K'
                && ((magic[2] == 3 && magic[3] == 4) || (magic[2] == 5 && magic[3] == 6));
        return new RawFileDigest(scratch.finishHexFull(md), total, isZip);
    }

    private static String hashPathContent(
            Path path, AtomicBoolean cacheDirty, boolean cacheEnabled, SelectionProfile profile) {
        try {
            if (Files.isDirectory(path)) {
                return hashDirectory(path);
            }
            if (!Files.isRegularFile(path)) {
                return "missing";
            }
            RawFileDigest raw = readRawFileDigest(path);
            if (raw.isZip()) {
                if (profile != null) {
                    profile.taskExternalJars.incrementAndGet();
                    profile.taskExternalJarBytes.addAndGet(raw.bytes());
                }
                if (cacheEnabled) {
                    String cached = ZIP_DIGEST_CACHE.get(raw.sha256());
                    if (cached != null) {
                        if (profile != null) profile.taskZipCacheHits.incrementAndGet();
                        return cached;
                    }
                }
                if (profile != null) profile.taskZipCacheMisses.incrementAndGet();
                try (ZipFile zip = new ZipFile(path.toFile())) {
                    List<ZipEntry> entries = sortedZipEntries(zip);
                    MessageDigest md = sha256();
                    byte[] buf = SCRATCH.get().ioBuf;
                    int occurrence = 0;
                    String prevName = null;
                    for (ZipEntry entry : entries) {
                        if (entry.isDirectory()) continue;
                        String name = entry.getName();
                        occurrence = name.equals(prevName) ? occurrence + 1 : 0;
                        prevName = name;
                        updateLenPrefixed(md, name);
                        updateInt(md, occurrence);
                        byte[] bytes = readZipEntryBytes(zip, entry, buf);
                        updateLenPrefixed(md, bytes);
                    }
                    String canonical = SCRATCH.get().finishHex16(md);
                    if (cacheEnabled) {
                        ZIP_DIGEST_CACHE.put(raw.sha256(), canonical);
                        cacheDirty.set(true);
                    }
                    return canonical;
                } catch (IOException ignored) {
                    return raw.sha256().substring(0, 32);
                }
            }
            return raw.sha256().substring(0, 32);
        } catch (IOException e) {
            return "unreadable:" + e.getClass().getSimpleName();
        }
    }

    static boolean looksLikeZip(Path file) throws IOException {
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(file)) {
            int n = in.read(magic);
            if (n < 4) return false;
            return magic[0] == 'P' && magic[1] == 'K'
                    && ((magic[2] == 3 && magic[3] == 4) || (magic[2] == 5 && magic[3] == 6));
        }
    }

    private static List<ZipEntry> sortedZipEntries(ZipFile zip) {
        List<ZipEntry> entries = new ArrayList<>();
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            entries.add(en.nextElement());
        }
        entries.sort(Comparator.comparing(ZipEntry::getName));
        return entries;
    }

    private static byte[] readZipEntryBytes(ZipFile zip, ZipEntry entry, byte[] buf) throws IOException {
        long size = entry.getSize();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(size > 0 && size < 1_048_576 ? (int) size : 4096);
        try (InputStream in = zip.getInputStream(entry)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    private static String sha256HexFull(Path file) throws IOException {
        MessageDigest md = sha256();
        byte[] buf = new byte[32768];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return hexFull(md.digest());
    }

    /**
     * The files below {@code dir}, and the links that lead to no file. The walk does not enter a linked
     * directory, but a class loader finds the files in it, so at least the link has to count.
     */
    private static List<Path> filesBelow(Path dir) throws IOException {
        // Files.find already reads attributes without following links. Reuse
        // them rather than issuing another stat per entry in every classes directory.
        try (Stream<Path> walk = Files.find(dir, Integer.MAX_VALUE,
                (path, attrs) -> attrs.isRegularFile() || attrs.isSymbolicLink())) {
            return walk.sorted().toList();
        }
    }

    private static byte[] contentOf(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            if (Files.isSymbolicLink(file) && !Files.isRegularFile(file)) return LINK_TO_NO_FILE;
            throw e;
        }
    }

    private static final byte[] LINK_TO_NO_FILE = "\0link".getBytes(StandardCharsets.UTF_8);

    private static String hashDirectory(Path dir) throws IOException {
        List<Path> files = filesBelow(dir);
        MessageDigest md = sha256();
        for (Path f : files) {
            String rel = dir.relativize(f).toString().replace('\\', '/');
            updateLenPrefixed(md, rel);
            updateLenPrefixed(md, contentOf(f));
        }
        return hex16(md.digest());
    }

    // ---- Content-addressed canonical ZIP & module-JAR digest caches -------------------------

    private static boolean isCacheDisabled() {
        return "1".equals(System.getenv("AXIOM_NO_CACHE"))
                || "true".equalsIgnoreCase(System.getProperty("axiom.noCache"));
    }

    private static Path cacheDir() {
        if (isCacheDisabled()) return null;
        String custom = System.getProperty("axiom.cacheDir");
        if (custom == null || custom.isBlank()) custom = System.getenv("AXIOM_CACHE_DIR");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom);
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) return null;
        return Path.of(home, ".cache", "axiom");
    }

    private static Path zipCacheFile() {
        Path dir = cacheDir();
        return dir == null ? null : dir.resolve("zip-digests-v" + FINGERPRINT_VERSION + ".tsv");
    }

    private static void ensureZipCacheLoaded() {
        Path file = zipCacheFile();
        if (file == null || file.equals(loadedZipCachePath)) return;
        synchronized (ZIP_DIGEST_CACHE) {
            if (file.equals(loadedZipCachePath)) return;
            loadedZipCachePath = file;
            if (!Files.isRegularFile(file)) return;
            try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab == 64 && line.length() == 64 + 1 + 32) {
                        ZIP_DIGEST_CACHE.putIfAbsent(line.substring(0, 64), line.substring(65));
                    }
                }
            } catch (IOException ignored) {
                // Corrupt or unreadable cache: recompute cleanly
            }
        }
    }

    private static void persistZipCache() {
        Path file = zipCacheFile();
        if (file == null || ZIP_DIGEST_CACHE.isEmpty()) return;
        synchronized (ZIP_DIGEST_CACHE) {
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp." + ProcessHandle.current().pid());
                StringBuilder sb = new StringBuilder(ZIP_DIGEST_CACHE.size() * 100);
                // Cap on-disk cache size to avoid unbounded growth over months
                int count = 0;
                for (Map.Entry<String, String> e : ZIP_DIGEST_CACHE.entrySet()) {
                    if (++count > 50_000) break;
                    sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
                }
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException ignored) {
                // Read-only home/cache dir: stay in-memory only
            }
        }
    }

    // Select often needs only a few of the JARs seen in previous builds. Load and
    // rewrite just their buckets, retaining the same aggregate entry and class limits.
    private static final class ModuleJarCache {
        private final Path directory;
        private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

        ModuleJarCache(Path directory) {
            this.directory = directory;
        }

        Bucket bucket(String rawSha) {
            return buckets.computeIfAbsent(rawSha.substring(0, 1),
                    prefix -> new Bucket(directory == null ? null : directory.resolve(prefix + ".bin")));
        }

        void persist() {
            buckets.values().forEach(Bucket::persist);
        }
    }

    private static final class Bucket {
        private static final int ENTRY_LIMIT = MAX_MOD_JAR_CACHE_ENTRIES / 16;
        private static final int CLASS_LIMIT = MAX_MOD_JAR_CACHE_CLASSES / 16;
        private final Path file;
        private final java.util.LinkedHashMap<String, CachedModJar> entries = new java.util.LinkedHashMap<>();
        private int classes;
        private boolean dirty;

        Bucket(Path file) {
            this.file = file;
            if (file == null || !Files.isRegularFile(file)) return;
            // Read through EOF before publishing any entries. The GZIP trailer checks
            // the whole file, including the very last entry.
            try (InputStream raw = Files.newInputStream(file);
                    DataInputStream dis = new DataInputStream(
                            new BufferedInputStream(new GZIPInputStream(raw, 65536)))) {
                if (dis.readInt() != MOD_JAR_CACHE_MAGIC || dis.readInt() != MOD_JAR_CACHE_VERSION) return;
                int count = dis.readInt();
                if (count < 0 || count > ENTRY_LIMIT) return;
                for (int i = 0; i < count; i++) {
                    String rawSha = dis.readUTF();
                    String full = dis.readUTF();
                    String mf = dis.readUTF();
                    String res = dis.readUTF();
                    String inv = dis.readUTF();
                    int n = dis.readInt();
                    if (n < 0 || n > CLASS_LIMIT - classes || rawSha.length() != 64) {
                        throw new IOException("Invalid JAR cache entry");
                    }
                    String[] names = new String[n];
                    String[] hashes = new String[n];
                    for (int c = 0; c < n; c++) {
                        names[c] = dis.readUTF();
                        hashes[c] = dis.readUTF();
                    }
                    classes += n;
                    entries.put(rawSha, new CachedModJar(full, mf, res, inv, names, hashes));
                }
                if (dis.read() != -1 || entries.size() != count) throw new IOException("Invalid JAR cache");
            } catch (IOException | RuntimeException ignored) {
                entries.clear();
                classes = 0;
            }
        }

        synchronized CachedModJar get(String rawSha) {
            return entries.get(rawSha);
        }

        synchronized void put(String rawSha, CachedModJar jar) {
            int n = jar.classNames().length;
            if (n > CLASS_LIMIT || entries.containsKey(rawSha)) return;
            var oldest = entries.values().iterator();
            while (entries.size() >= ENTRY_LIMIT || classes + n > CLASS_LIMIT) {
                classes -= oldest.next().classNames().length;
                oldest.remove();
            }
            entries.put(rawSha, jar);
            classes += n;
            dirty = true;
        }

        synchronized void persist() {
            if (file == null || !dirty) return;
            Path tmp = null;
            try {
                Files.createDirectories(file.getParent());
                tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
                try (DataOutputStream dos = new DataOutputStream(
                        new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp), 65536)))) {
                    dos.writeInt(MOD_JAR_CACHE_MAGIC);
                    dos.writeInt(MOD_JAR_CACHE_VERSION);
                    dos.writeInt(entries.size());
                    for (Map.Entry<String, CachedModJar> e : entries.entrySet()) {
                        CachedModJar v = e.getValue();
                        dos.writeUTF(e.getKey());
                        dos.writeUTF(v.allVerifiedFullDigest());
                        dos.writeUTF(v.manifestDigest());
                        dos.writeUTF(v.resourcesDigest());
                        dos.writeUTF(v.inventoryDigest());
                        String[] names = v.classNames();
                        String[] hashes = v.classRawHashes();
                        dos.writeInt(names.length);
                        for (int c = 0; c < names.length; c++) {
                            dos.writeUTF(names[c]);
                            dos.writeUTF(hashes[c]);
                        }
                    }
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                dirty = false;
            } catch (IOException ignored) {
                // Read-only home/cache dir: stay in-memory only
                if (tmp != null) {
                    try { Files.deleteIfExists(tmp); } catch (IOException ignoredCleanup) {}
                }
            }
        }
    }

    // ---- JDK & launch helpers ---------------------------------------------------------------

    private static String fingerprintJdk(String javaExecutable, List<String> repoPrefixes) {
        if (javaExecutable == null || javaExecutable.isBlank()) return "";
        try {
            Path exe = realPath(Path.of(javaExecutable));
            Path bin = exe.getParent();
            Path home = bin != null ? bin.getParent() : null;
            if (home != null) {
                Path release = home.resolve("release");
                if (Files.isRegularFile(release)) {
                    TreeMap<String, String> kept = new TreeMap<>();
                    for (String line : Files.readAllLines(release, StandardCharsets.UTF_8)) {
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String k = line.substring(0, eq).trim();
                        if ("JAVA_VERSION".equals(k)
                                || "JAVA_RUNTIME_VERSION".equals(k)
                                || "IMPLEMENTOR".equals(k)
                                || "IMPLEMENTOR_VERSION".equals(k)
                                || "JVM_VARIANT".equals(k)) {
                            kept.put(k, line.substring(eq + 1).trim());
                        }
                    }
                    if (!kept.isEmpty()) {
                        StringBuilder sb = new StringBuilder("release:");
                        kept.forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
                        return sb.toString();
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall through to normalized path
        }
        return "path:" + normalizeRepoText(javaExecutable, repoPrefixes);
    }

    private static final String JAVA_AGENT = AxiomProbes.JAVA_AGENT;
    /** Arguments that name a file of more options. An {@code @file} is only here if it could not be expanded. */
    private static final List<String> OPTION_FILES = List.of("@", "-XX:VMOptionsFile=", "-XX:Flags=");

    /** The jar of a Java agent or a file of more options that a JVM argument names, if it exists. */
    private static Path resolveExistingFileOfArgument(String jvmArg, Path workingDir) {
        String name = null;
        if (jvmArg.startsWith(JAVA_AGENT)) {
            String rest = jvmArg.substring(JAVA_AGENT.length());
            int eq = rest.indexOf('=');
            name = eq < 0 ? rest : rest.substring(0, eq);
        }
        for (String option : OPTION_FILES) {
            if (jvmArg.startsWith(option)) name = jvmArg.substring(option.length());
        }
        if (name == null || name.isBlank()) return null;
        try {
            Path p = Path.of(name);
            if (!p.isAbsolute() && workingDir != null) {
                p = workingDir.resolve(p);
            }
            return Files.isRegularFile(p) ? p : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String extractJavaAgentOptions(String jvmArg) {
        String rest = jvmArg.substring(JAVA_AGENT.length());
        int eq = rest.indexOf('=');
        return eq < 0 ? "" : rest.substring(eq + 1);
    }

    private static List<String> buildRepoPrefixes(Path rawRepo, Path realRepo) {
        Set<String> set = new LinkedHashSet<>();
        addRepoPrefixVariants(set, realRepo.toString());
        addRepoPrefixVariants(set, rawRepo.toString());
        List<String> list = new ArrayList<>(set);
        // Longest prefix first so /private/tmp/repo beats /tmp/repo
        list.sort((a, b) -> Integer.compare(b.length(), a.length()));
        return list;
    }

    private static void addRepoPrefixVariants(Set<String> out, String raw) {
        String fwd = stripTrailingSlash(raw.replace('\\', '/'));
        if (!fwd.isEmpty()) out.add(fwd);
        String nativeStr = stripTrailingSlash(raw);
        if (!nativeStr.isEmpty()) out.add(nativeStr);
    }

    private static String normalizeRepoPath(
            Path p, Path realRepo, List<String> repoPrefixes, Map<Path, Path> realPathCache) {
        Path realP = realPathCache.computeIfAbsent(p, TaskEnvironments::realPath);
        String rel = repoRelative(realRepo, realP);
        if (rel != null) {
            return rel.isEmpty() ? REPO_PLACEHOLDER : (REPO_PLACEHOLDER + "/" + rel);
        }
        return normalizeRepoText(p.toString(), repoPrefixes);
    }

    /**
     * Replaces occurrences of the repository root prefix with {@code <REPO>} without converting
     * unrelated backslashes (preserving regexes, JSON escapes, and ordinary strings verbatim).
     */
    static String normalizeRepoText(String text, List<String> repoPrefixes) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        for (String root : repoPrefixes) {
            out = replacePrefixBounded(out, root, REPO_PLACEHOLDER);
        }
        return out;
    }

    private static String replacePrefixBounded(String text, String root, String replacement) {
        if (root.isEmpty() || !text.contains(root)) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int from = 0;
        int idx;
        while ((idx = text.indexOf(root, from)) >= 0) {
            int end = idx + root.length();
            boolean rightBound = end == text.length() || isPathBoundary(text.charAt(end));
            boolean leftBound = idx == 0 || isLeftBoundary(text.charAt(idx - 1));
            if (leftBound && rightBound) {
                sb.append(text, from, idx).append(replacement);
                from = end;
            } else {
                sb.append(text, from, idx + 1);
                from = idx + 1;
            }
        }
        sb.append(text, from, text.length());
        return sb.toString();
    }

    private static boolean isPathBoundary(char c) {
        return c == '/' || c == '\\' || c == ':' || c == ';' || c == ',' || c == '"' || c == '\''
                || Character.isWhitespace(c);
    }

    private static boolean isLeftBoundary(char c) {
        return c == '=' || c == ':' || c == ';' || c == ',' || c == '"' || c == '\''
                || c == '/' || c == '\\' || Character.isWhitespace(c);
    }

    private static String stripTrailingSlash(String s) {
        while (s.length() > 1 && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static List<String> sortedCopy(List<String> list) {
        if (list == null || list.isEmpty()) return List.of();
        List<String> copy = new ArrayList<>(list);
        Collections.sort(copy);
        return copy;
    }

    /** {@code /}-separated path of {@code realFile} relative to {@code realRepo}, or null if outside. */
    private static String repoRelative(Path realRepo, Path realFile) {
        if (!realFile.startsWith(realRepo)) return null;
        return realRepo.relativize(realFile).toString().replace('\\', '/');
    }

    /** Resolves symlinks for the existing prefix of {@code p} ({@code /tmp} vs {@code /private/tmp}). */
    static Path realPath(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        for (Path existing = abs; existing != null; existing = existing.getParent()) {
            if (Files.exists(existing)) {
                try {
                    Path real = existing.toRealPath();
                    return existing.equals(abs) ? real : real.resolve(existing.relativize(abs));
                } catch (IOException e) {
                    return abs;
                }
            }
        }
        return abs;
    }

    // ---- Length-prefixed SHA-256 primitives -------------------------------------------------

    private static void updateField(MessageDigest md, String tag, String value) {
        updateLenPrefixed(md, tag);
        updateLenPrefixed(md, value == null ? "" : value);
    }

    private static void updateField(MessageDigest md, String tag, byte[] value) {
        updateLenPrefixed(md, tag);
        updateLenPrefixed(md, value == null ? new byte[0] : value);
    }

    private static void updateLenPrefixed(MessageDigest md, String s) {
        updateLenPrefixed(md, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void updateLenPrefixed(MessageDigest md, byte[] bytes) {
        updateInt(md, bytes.length);
        md.update(bytes);
    }

    private static void updateInt(MessageDigest md, int v) {
        byte[] b = SCRATCH.get().intBuf;
        b[0] = (byte) (v >>> 24);
        b[1] = (byte) (v >>> 16);
        b[2] = (byte) (v >>> 8);
        b[3] = (byte) v;
        md.update(b, 0, 4);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex16(byte[] data) {
        return SCRATCH.get().hashHex16(data);
    }

    private static String hex16(byte[] digest) {
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16))
                    .append(Character.forDigit(digest[i] & 0xF, 16));
        }
        return sb.toString();
    }

    private static String hexFull(byte[] digest) {
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
