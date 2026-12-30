package dev.axiom.hash;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.TypePath;

/**
 * Structured task-environment metadata codec, change diagnostics, and strict Tier-1 narrowing for
 * {@link TaskEnvironments}.
 *
 * <p>The stored {@code TASK:<taskKey>} atom always remains the full, inventory-sensitive digest.
 * Deduplicated per-task ({@code TENV_TASK|}) and per-repo-entry ({@code TENV_ENTRY|}) metadata
 * stored alongside the golden store lets {@code select}:
 * <ol>
 *   <li>Pinpoint the exact launch/classpath entry and change category behind any {@code TASK:} or
 *       {@code TASK_RES:} invalidation (including added/removed class counts and example names).</li>
 *   <li>Narrow witnessed-test selection strictly when a {@code TASK:} change consists solely of
 *       non-shadowing, unique-loose-matched Kotlin compiler-generated classes in a repo module
 *       JAR (private-only file facades or enclosed coroutine/lambda classes),
 *       provided all sealed baseline witnesses in that task were captured by a v2+ recorder with
 *       full class-availability probes.</li>
 * </ol>
 */
public final class TaskEnvironmentAnalysis {

    private static final String META_SCHEMA = "v1";
    /** Max ASCII Base64URL slice per chunk — well below DataOutputStream.writeUTF's 65,535-byte cap. */
    private static final int MAX_CHUNK_CHARS = 24_000;
    private static final int MAX_CHUNKS = 1024;
    private static final int MAX_DECODED_META_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DECODED_INVENTORY_ENTRIES = 500_000;
    private static final long MAX_EXPANDED_INVENTORY_CHARS = 32L * 1024 * 1024;
    private static final int MAX_ENCLOSING_DEPTH = 16;

    private static final Set<String> ALLOWED_FACADE_FIELD_INVISIBLE_ANNS = Set.of(
            "Lorg/jetbrains/annotations/NotNull;",
            "Lorg/jetbrains/annotations/Nullable;");

    private static final String[] JDK_BOOT_PREFIXES = {
        "java/", "javax/", "jdk/", "sun/", "com/sun/", "org/w3c/", "org/xml/", "org/ietf/", "org/omg/"
    };

    private static final String[] SCANNER_DIR_MARKERS = {
        "com/tngtech/archunit",
        "io/github/classgraph",
        "org/reflections"
    };

    private static final String[] SCANNER_CLASS_MARKERS = {
        "com/tngtech/archunit/core/importer/ClassFileImporter.class",
        "io/github/classgraph/ClassGraph.class",
        "org/reflections/Reflections.class"
    };

    private static final byte[] ARCHUNIT_MARKER = "com/tngtech/archunit/".getBytes(StandardCharsets.UTF_8);

    private TaskEnvironmentAnalysis() {}

    // ---- Data model -------------------------------------------------------------------------

    /** Category of change that caused a {@code TASK:} or {@code TASK_RES:} fingerprint to differ. */
    public enum ChangeCategory {
        NO_BASELINE_METADATA,
        INVALID_BASELINE_METADATA,
        LAUNCH_CONFIG,
        MISSING_CLASSPATH_ENTRIES,
        CLASSPATH_STRUCTURE,
        EXTERNAL_JAR,
        R_JAR_SCHEMA,
        RESOURCE_DIR,
        UNIT_TEST_CONFIG,
        ANDROID_RESOURCE_APK,
        FULL_CONTENT_ENTRY,
        JAR_MANIFEST,
        JAR_RESOURCES,
        JAR_UNVERIFIED_BYTES,
        JAR_INVENTORY,
        CLASSES_DIR_RESOURCES,
        CLASSES_DIR_UNVERIFIED_BYTES,
        CLASSES_DIR_INVENTORY
    }

    /** One specific changed component or classpath entry within a changed task. */
    public record EntryChange(
            ChangeCategory category,
            String entryLabel,
            List<String> addedClasses,
            List<String> removedClasses,
            List<String> multiplicityChangedClasses,
            String detail) {

        public static EntryChange simple(ChangeCategory category, String entryLabel, String detail) {
            return new EntryChange(category, entryLabel, List.of(), List.of(), List.of(), detail);
        }
    }

    /** Full diagnostic and narrowing outcome for one changed task. */
    public record TaskChangeDetail(
            String taskAtomKey,
            boolean narrowed,
            String narrowingStatus,
            List<EntryChange> changes) {}

    /** Result of analyzing all changed {@code TASK:} and {@code TASK_RES:} atoms during {@code select}. */
    public record AnalysisResult(
            Set<String> narrowedTasks,
            Map<String, TaskChangeDetail> taskChanges,
            Map<String, Set<String>> retainedLookups) {
        public AnalysisResult(Set<String> narrowedTasks, Map<String, TaskChangeDetail> taskChanges) {
            this(narrowedTasks, taskChanges, Map.of());
        }

        public boolean retainsTask(String task, List<String> witness) {
            Set<String> keys = retainedLookups.get(task);
            return keys != null && !Collections.disjoint(keys, witness);
        }

        public static final AnalysisResult EMPTY = new AnalysisResult(Set.of(), Map.of());
    }

    /** Per-entry component digests + optional class inventory computed while hashing a repo JAR or classes dir. */
    record EntryBreakdown(
            String fullDigest,
            String primaryDigest,
            String secondaryDigest,
            String cbytesDigest,
            String inventoryDigest,
            TreeMap<String, Integer> classInventory,
            Map<String, String> removalEvidence) {
        EntryBreakdown(String full, String primary, String secondary, String bytes,
                String inventoryDigest, TreeMap<String, Integer> inventory) {
            this(full, primary, secondary, bytes, inventoryDigest, inventory, Map.of());
        }
    }

    /** Portable per-entry reference stored inside {@link TaskSnapshot}. */
    record TaskEntryRef(
            TaskEnvironments.EntryKind kind,
            String identity,
            String primaryDigest,
            String secondaryDigest,
            String cbytesDigest,
            String inventoryDigest) {}

    /**
     * Complete per-task metadata snapshot persisted under {@code TENV_TASK|}.
     *
     * @param loadedUnread classes of the repository that a JVM of the task loaded although no witness of the task names
     *     them; null when the capture cannot tell, because a JVM left no complete list
     */
    record TaskSnapshot(
            String taskHash,
            String launchDigest,
            String missingEntriesDigest,
            List<TaskEntryRef> entries,
            boolean allWitnessesCapable,
            boolean archUnitAbsent,
            Set<String> loadedUnread) {

        TaskSnapshot(String taskHash, String launchDigest, String missingEntriesDigest, List<TaskEntryRef> entries,
                boolean allWitnessesCapable, boolean archUnitAbsent) {
            this(taskHash, launchDigest, missingEntriesDigest, entries, allWitnessesCapable, archUnitAbsent, null);
        }

        TaskSnapshot withWitnessCapable(boolean capable, boolean absent, Set<String> loaded) {
            return new TaskSnapshot(taskHash, launchDigest, missingEntriesDigest, entries, capable, absent, loaded);
        }
    }

    /** Deduplicated per-repo-entry class inventory persisted under {@code TENV_ENTRY|}. */
    record EntrySnapshot(
            String inventoryDigest,
            TreeMap<String, Integer> classInventory,
            Map<String, String> removalEvidence) {
        EntrySnapshot(String inventoryDigest, TreeMap<String, Integer> inventory) {
            this(inventoryDigest, inventory, Map.of());
        }
    }

    private static final String PRIVATE_FACADE = "private-const-facade";

    // Only the recording still has the old bytecode. Record a positive proof, never infer
    // Kotlin provenance from a dollar sign or an anonymous class name at selection time.
    static String generatedClassEvidence(String name, byte[] bytes) {
        if (name.indexOf('$') < 0 && !name.endsWith("Kt")) return null;
        try {
            ParsedClassShape shape = JarBytecodeInspector.parseClassShape(bytes);
            if (!name.equals(shape.internalName())) return null;
            if (JarBytecodeInspector.isPrivateOnlyKotlinFileFacade(shape)) return PRIVATE_FACADE;
            if (!JarBytecodeInspector.isKotlinEnclosedLambdaShape(shape)
                    || (shape.access() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0
                    || !name.startsWith(shape.outerOwner() + "$")) return null;
            return "M:" + shape.outerOwner() + "#" + shape.outerMethodName() + shape.outerMethodDesc();
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    // ---- Encoding & decoding ----------------------------------------------------------------

    static Map<String, String> encodeAllMetadata(
            Map<String, TaskSnapshot> taskSnapshots,
            Map<String, EntrySnapshot> entrySnapshots) {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, TaskSnapshot> e : taskSnapshots.entrySet()) {
            String taskId = e.getKey().substring(TaskEnvironments.TASK_PREFIX.length());
            putChunks(out, TaskEnvironments.TENV_TASK_PREFIX + taskId + "|", serializeTaskSnapshot(e.getValue()));
        }
        for (Map.Entry<String, EntrySnapshot> e : entrySnapshots.entrySet()) {
            String encRel = AxiomProbes.encodeField(e.getKey());
            putChunks(out, TaskEnvironments.TENV_ENTRY_PREFIX + encRel + "|", serializeEntrySnapshot(e.getValue()));
        }
        return out;
    }

    private static void putChunks(Map<String, String> out, String keyPrefix, byte[] rawBytes) {
        String rawHash = sha256Hex16(rawBytes);
        byte[] compressed = deflate(rawBytes);
        String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(compressed);
        int totalChunks = Math.max(1, (b64.length() + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS);
        for (int i = 0; i < totalChunks; i++) {
            int from = i * MAX_CHUNK_CHARS;
            int to = Math.min(b64.length(), from + MAX_CHUNK_CHARS);
            String slice = b64.substring(from, to);
            String key = keyPrefix + String.format(Locale.ROOT, "%04d", i);
            String val = i == 0
                    ? META_SCHEMA + ":" + totalChunks + ":" + rawBytes.length + ":" + rawHash + ":" + slice
                    : META_SCHEMA + ":" + totalChunks + ":" + i + ":" + slice;
            out.put(key, val);
        }
    }

    private enum DecodeState { OK, MISSING, INVALID }

    private record DecodeResult<T>(DecodeState state, T value, String error) {
        static <T> DecodeResult<T> ok(T v) { return new DecodeResult<>(DecodeState.OK, v, null); }
        static <T> DecodeResult<T> missing() { return new DecodeResult<>(DecodeState.MISSING, null, null); }
        static <T> DecodeResult<T> invalid(String err) { return new DecodeResult<>(DecodeState.INVALID, null, err); }
    }

    /** Lazy chunk lookup across either a SortedMap (.axb) or HashMap (.axg) golden store. */
    private static final class MetadataIndex {
        private final Map<String, String> atoms;
        private final boolean sorted;
        private Map<String, TreeMap<String, String>> groupedByPrefix;

        MetadataIndex(Map<String, String> atoms) {
            this.atoms = atoms;
            this.sorted = atoms instanceof SortedMap && ((SortedMap<String, String>) atoms).comparator() == null;
        }

        void prepareForParallelReads() {
            if (!sorted && groupedByPrefix == null) {
                groupedByPrefix = new HashMap<>();
                for (Map.Entry<String, String> e : atoms.entrySet()) {
                    String k = e.getKey();
                    if (!TaskEnvironments.isTaskMetadataAtom(k)) continue;
                    int lastBar = k.lastIndexOf('|');
                    if (lastBar <= 0) continue;
                    String pfx = k.substring(0, lastBar + 1);
                    groupedByPrefix.computeIfAbsent(pfx, x -> new TreeMap<>()).put(k, e.getValue());
                }
            }
        }

        Map<String, String> chunksForPrefix(String prefix) {
            if (sorted) {
                return AscendingMaps.keysWithPrefixMap(atoms, prefix);
            }
            prepareForParallelReads();
            Map<String, String> found = groupedByPrefix.get(prefix);
            return found != null ? found : Map.of();
        }

        private DecodeResult<byte[]> readRawChunks(String keyPrefix) {
            Map<String, String> chunks = chunksForPrefix(keyPrefix);
            if (chunks.isEmpty()) return DecodeResult.missing();

            TreeMap<Integer, String> ordered = new TreeMap<>();
            for (Map.Entry<String, String> e : chunks.entrySet()) {
                String suffix = e.getKey().substring(keyPrefix.length());
                if (suffix.length() != 4) {
                    return DecodeResult.invalid("malformed chunk suffix: " + suffix);
                }
                int idx;
                try {
                    idx = Integer.parseInt(suffix);
                } catch (NumberFormatException nfe) {
                    return DecodeResult.invalid("non-numeric chunk suffix: " + suffix);
                }
                if (idx < 0 || idx >= MAX_CHUNKS || ordered.put(idx, e.getValue()) != null) {
                    return DecodeResult.invalid("duplicate or out-of-range chunk index: " + idx);
                }
            }

            String first = ordered.get(0);
            if (first == null) return DecodeResult.invalid("missing chunk 0");
            String[] p0 = first.split(":", 5);
            if (p0.length != 5 || !META_SCHEMA.equals(p0[0])) {
                return DecodeResult.invalid("unsupported metadata schema or header");
            }
            int totalChunks;
            int expectedRawLen;
            try {
                totalChunks = Integer.parseInt(p0[1]);
                expectedRawLen = Integer.parseInt(p0[2]);
            } catch (NumberFormatException nfe) {
                return DecodeResult.invalid("corrupt chunk 0 numeric header");
            }
            String expectedHash = p0[3];
            if (totalChunks < 1 || totalChunks > MAX_CHUNKS || ordered.size() != totalChunks) {
                return DecodeResult.invalid("chunk count mismatch (expected " + totalChunks + ", found " + ordered.size() + ")");
            }
            if (expectedRawLen < 0 || expectedRawLen > MAX_DECODED_META_BYTES) {
                return DecodeResult.invalid("declared metadata length out of bounds: " + expectedRawLen);
            }

            StringBuilder b64 = new StringBuilder();
            b64.append(p0[4]);
            for (int i = 1; i < totalChunks; i++) {
                String val = ordered.get(i);
                if (val == null) return DecodeResult.invalid("missing chunk " + i);
                String[] pi = val.split(":", 4);
                if (pi.length != 4 || !META_SCHEMA.equals(pi[0])) {
                    return DecodeResult.invalid("corrupt header on chunk " + i);
                }
                try {
                    if (Integer.parseInt(pi[1]) != totalChunks || Integer.parseInt(pi[2]) != i) {
                        return DecodeResult.invalid("mismatched chunk metadata at index " + i);
                    }
                } catch (NumberFormatException nfe) {
                    return DecodeResult.invalid("non-numeric chunk header at index " + i);
                }
                b64.append(pi[3]);
            }

            byte[] compressed;
            try {
                compressed = Base64.getUrlDecoder().decode(b64.toString());
            } catch (IllegalArgumentException iae) {
                return DecodeResult.invalid("corrupt base64 payload");
            }
            byte[] raw;
            try {
                raw = inflate(compressed, expectedRawLen);
            } catch (IOException | DataFormatException e) {
                return DecodeResult.invalid("corrupt compressed payload: " + e.getMessage());
            }
            if (raw.length != expectedRawLen) {
                return DecodeResult.invalid("payload length mismatch");
            }
            if (!expectedHash.equals(sha256Hex16(raw))) {
                return DecodeResult.invalid("payload digest mismatch");
            }
            return DecodeResult.ok(raw);
        }

        DecodeResult<TaskSnapshot> decodeTask(String taskAtomKey, String expectedTaskHash) {
            String taskId = taskAtomKey.substring(TaskEnvironments.TASK_PREFIX.length());
            DecodeResult<byte[]> raw = readRawChunks(TaskEnvironments.TENV_TASK_PREFIX + taskId + "|");
            if (raw.state() != DecodeState.OK) return new DecodeResult<>(raw.state(), null, raw.error());
            try {
                TaskSnapshot snap = deserializeTaskSnapshot(raw.value());
                if (expectedTaskHash != null && !expectedTaskHash.equals(snap.taskHash())) {
                    return DecodeResult.invalid("task metadata hash does not match stored TASK: atom");
                }
                return DecodeResult.ok(snap);
            } catch (IOException | RuntimeException e) {
                return DecodeResult.invalid("corrupt task metadata record: " + e.getMessage());
            }
        }

        DecodeResult<EntrySnapshot> decodeEntry(String relPath, String expectedInventoryDigest) {
            String encRel = AxiomProbes.encodeField(relPath);
            DecodeResult<byte[]> raw = readRawChunks(TaskEnvironments.TENV_ENTRY_PREFIX + encRel + "|");
            if (raw.state() != DecodeState.OK) return new DecodeResult<>(raw.state(), null, raw.error());
            try {
                EntrySnapshot snap = deserializeEntrySnapshot(raw.value());
                String recomputed = TaskEnvironments.hashInventory(snap.classInventory());
                if (!recomputed.equals(snap.inventoryDigest())) {
                    return DecodeResult.invalid("entry metadata inventory digest does not match decoded entries");
                }
                if (expectedInventoryDigest != null && !expectedInventoryDigest.equals(recomputed)) {
                    return DecodeResult.invalid("entry metadata digest does not match task metadata");
                }
                return DecodeResult.ok(snap);
            } catch (IOException | RuntimeException e) {
                return DecodeResult.invalid("corrupt entry metadata record: " + e.getMessage());
            }
        }
    }

    private static byte[] serializeTaskSnapshot(TaskSnapshot snap) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
            DataOutputStream dos = new DataOutputStream(baos);
            boolean loads = snap.loadedUnread() != null;
            dos.writeByte(loads ? 4 : snap.archUnitAbsent() ? 3 : 2);
            writeString(dos, snap.taskHash());
            writeString(dos, snap.launchDigest());
            writeString(dos, snap.missingEntriesDigest());
            dos.writeBoolean(snap.allWitnessesCapable());
            if (loads || snap.archUnitAbsent()) dos.writeBoolean(snap.archUnitAbsent());
            if (loads) {
                writeVarInt(dos, snap.loadedUnread().size());
                for (String cls : new java.util.TreeSet<>(snap.loadedUnread())) writeString(dos, cls);
            }
            writeVarInt(dos, snap.entries().size());
            for (TaskEntryRef ref : snap.entries()) {
                dos.writeByte(ref.kind().ordinal());
                writeString(dos, ref.identity());
                writeString(dos, ref.primaryDigest());
                writeString(dos, ref.secondaryDigest());
                writeString(dos, ref.cbytesDigest());
                writeString(dos, ref.inventoryDigest());
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static TaskSnapshot deserializeTaskSnapshot(byte[] bytes) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes));
        int ver = dis.readUnsignedByte();
        if (ver < 1 || ver > 4) throw new IOException("unsupported task record version " + ver);
        String taskHash = readString(dis);
        String launchDigest = readString(dis);
        String missingDigest = readString(dis);
        boolean allWitnessesCapable = ver >= 2 && dis.readBoolean();
        boolean archUnitAbsent = ver >= 3 && dis.readUnsignedByte() == 1;
        Set<String> loadedUnread = null;
        if (ver >= 4) {
            int classes = readVarInt(dis);
            if (classes < 0) throw new IOException("invalid class count " + classes);
            loadedUnread = new HashSet<>();
            for (int i = 0; i < classes; i++) loadedUnread.add(readString(dis));
        }
        int count = readVarInt(dis);
        if (count < 0 || count > 100_000) throw new IOException("invalid entry count " + count);
        TaskEnvironments.EntryKind[] kinds = TaskEnvironments.EntryKind.values();
        List<TaskEntryRef> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int ord = dis.readUnsignedByte();
            if (ord >= kinds.length) throw new IOException("invalid EntryKind ordinal " + ord);
            entries.add(new TaskEntryRef(
                    kinds[ord],
                    readString(dis),
                    readString(dis),
                    readString(dis),
                    readString(dis),
                    readString(dis)));
        }
        if (dis.read() != -1) throw new IOException("trailing bytes in task metadata");
        return new TaskSnapshot(taskHash, launchDigest, missingDigest, entries, allWitnessesCapable, archUnitAbsent, loadedUnread);
    }

    private static byte[] serializeEntrySnapshot(EntrySnapshot snap) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, snap.classInventory().size() * 24));
            DataOutputStream dos = new DataOutputStream(baos);
            boolean withEvidence = !snap.removalEvidence().isEmpty();
            dos.writeByte(withEvidence ? 2 : 1);
            writeString(dos, snap.inventoryDigest());
            writeVarInt(dos, snap.classInventory().size());
            String prev = "";
            for (Map.Entry<String, Integer> e : snap.classInventory().entrySet()) {
                String name = e.getKey();
                int prefix = commonPrefixLen(prev, name);
                writeVarInt(dos, prefix);
                writeString(dos, name.substring(prefix));
                writeVarInt(dos, e.getValue());
                if (withEvidence) writeString(dos, snap.removalEvidence().getOrDefault(name, ""));
                prev = name;
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static EntrySnapshot deserializeEntrySnapshot(byte[] bytes) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes));
        int ver = dis.readUnsignedByte();
        if (ver != 1 && ver != 2) throw new IOException("unsupported entry record version " + ver);
        Map<String, String> evidence = new HashMap<>();
        String invDigest = readString(dis);
        int count = readVarInt(dis);
        if (count < 0 || count > MAX_DECODED_INVENTORY_ENTRIES) {
            throw new IOException("invalid class count " + count);
        }
        TreeMap<String, Integer> inv = new TreeMap<>();
        String prev = "";
        long expandedChars = 0;
        for (int i = 0; i < count; i++) {
            int prefix = readVarInt(dis);
            if (prefix < 0 || prefix > prev.length()) throw new IOException("corrupt prefix length");
            String suffix = readString(dis);
            int mult = readVarInt(dis);
            if (mult <= 0) throw new IOException("invalid multiplicity " + mult);
            long nextLen = (long) prefix + suffix.length();
            if (nextLen > 65_535) throw new IOException("class name length exceeds JVM limit");
            expandedChars += nextLen;
            if (expandedChars > MAX_EXPANDED_INVENTORY_CHARS) {
                throw new IOException("expanded inventory character budget exceeded");
            }
            String full = prev.substring(0, prefix) + suffix;
            if (!prev.isEmpty() && full.compareTo(prev) <= 0) {
                throw new IOException("non-ascending inventory entry");
            }
            inv.put(full, mult);
            if (ver == 2) {
                String method = readString(dis);
                if (!method.isEmpty() && !PRIVATE_FACADE.equals(method)) {
                    int sep = method.indexOf('#');
                    if (!method.startsWith("M:") || sep <= 2 || !full.startsWith(method.substring(2, sep) + "$")
                            || method.indexOf('(', sep) <= sep + 1) {
                        throw new IOException("invalid enclosing method in inventory");
                    }
                }
                if (!method.isEmpty()) evidence.put(full, method);
            }
            prev = full;
        }
        if (dis.read() != -1) throw new IOException("trailing bytes in entry metadata");
        return new EntrySnapshot(invDigest, inv, evidence);
    }

    /**
     * Find tasks whose classpath can supply a changed class. An unchanged class inventory
     * is available in the baseline even for a cached JAR. An unreadable inventory cannot
     * rule out a class, so include that task as well.
     */
    public static Map<String, Set<String>> tasksContaining(
            Map<String, String> baseline, TaskEnvironments.Computed current, Set<String> classes,
            Map<String, List<String>> loosePaths, Path repo, Set<String> changes) {
        Map<String, Set<String>> byTask = new TreeMap<>();
        if (classes.isEmpty()) return byTask;
        MetadataIndex index = new MetadataIndex(baseline);
        Map<String, Set<String>> cache = new HashMap<>();
        current.taskSnapshots().forEach((task, snapshot) -> {
            if (changes.contains(task)) return;
            for (TaskEntryRef entry : snapshot.entries()) {
                if (entry.kind() != TaskEnvironments.EntryKind.REPO_CLASSES_DIR
                        && entry.kind() != TaskEnvironments.EntryKind.REPO_MOD_JAR) continue;
                Set<String> hits = cache.computeIfAbsent(entry.identity(), path -> {
                    // The current inventory may include verified compiler-generated additions.
                    // We want the original membership of the surviving class.
                    DecodeResult<EntrySnapshot> decoded = index.decodeEntry(path, null);
                    if (decoded.state() != DecodeState.OK) return classes;
                    Set<String> found = new TreeSet<>();
                    for (String cls : classes) {
                        if (!decoded.value().classInventory().containsKey(cls)) continue;
                        // A private constant-only Kotlin facade has no executable code. Demand
                        // the existing bytecode check on both sides, with one unique output.
                        List<String> paths = loosePaths.getOrDefault(cls, List.of());
                        if (PRIVATE_FACADE.equals(decoded.value().removalEvidence().get(cls)) && paths.size() == 1) {
                            try {
                                byte[] bytes = Files.readAllBytes(repo.resolve(paths.get(0)));
                                if (PRIVATE_FACADE.equals(generatedClassEvidence(cls, bytes))) continue;
                            } catch (IOException ignored) {
                                // Without the bytes, keep the conservative task fallback.
                            }
                        }
                        found.add(cls);
                    }
                    return found;
                });
                if (!hits.isEmpty()) byTask.computeIfAbsent(task, k -> new TreeSet<>()).addAll(hits);
            }
        });
        return byTask;
    }

    /** {@link TaskSnapshot#loadedUnread} of every task of a baseline that has it. */
    public static Map<String, Set<String>> loadedUnread(Map<String, String> baseline, Set<String> tasks) {
        MetadataIndex index = new MetadataIndex(baseline);
        Map<String, Set<String>> out = new HashMap<>();
        for (String task : tasks) {
            DecodeResult<TaskSnapshot> decoded = index.decodeTask(task, baseline.get(task));
            if (decoded.state() == DecodeState.OK && decoded.value().loadedUnread() != null) {
                out.put(task, decoded.value().loadedUnread());
            }
        }
        return out;
    }

    /**
     * Takes the classes out of {@code untraced} that no JVM of their task loaded in the capture. A test can still depend
     * on such a class by reading its file, which is what class path scanners do: a task that has one keeps its classes.
     *
     * @param untraced per task, edited classes on its class path that no witness of the task names
     */
    public static void removeNeverLoaded(Map<String, Set<String>> untraced, Map<String, String> baseline,
            TaskEnvironments.Computed current, Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.ManifestContext manifestContext) {
        MetadataIndex index = new MetadataIndex(baseline);
        ShadowAndScannerCache scanners = new ShadowAndScannerCache(current, new HashMap<>(), manifestContext);
        for (AxiomRunner.ModuleClasspath row : manifestRows.values()) {
            String task = current.rowKeyToAtom().get(row.key());
            Set<String> classes = task == null ? null : untraced.get(task);
            if (classes == null) continue;
            DecodeResult<TaskSnapshot> decoded = index.decodeTask(task, baseline.get(task));
            if (decoded.state() != DecodeState.OK || decoded.value().loadedUnread() == null) continue;
            Set<String> left = new TreeSet<>(classes);
            left.retainAll(decoded.value().loadedUnread());
            if (left.size() < classes.size()
                    && scanners.checkTaskForClasspathScanners(row, decoded.value().archUnitAbsent()) == null) {
                untraced.put(task, left);
            }
        }
    }

    // ---- Analysis & Strict Tier-1 Narrowing -------------------------------------------------

    /**
     * Analyzes every changed {@code TASK:} and {@code TASK_RES:} atom between {@code goldenAtoms}
     * and {@code currentAtoms} to produce entry-level diagnostics and determine which changed
     * {@code TASK:} atoms can be strictly narrowed for witnessed tests.
     */
    public static AnalysisResult analyzeTaskChanges(
            Path repoRoot,
            Map<String, String> goldenAtoms,
            Map<String, String> currentAtoms,
            Set<String> semanticChangedAtoms,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, Set<String>> looseClassByteHashes) {
        return analyzeTaskChanges(
                repoRoot, goldenAtoms, currentAtoms, semanticChangedAtoms,
                manifestRows, curTaskEnv, looseClassByteHashes, Map.of(), Map.of());
    }

    public static AnalysisResult analyzeTaskChanges(
            Path repoRoot,
            Map<String, String> goldenAtoms,
            Map<String, String> currentAtoms,
            Set<String> semanticChangedAtoms,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, List<String>> looseClassPaths,
            Map<String, String> looseFileByteHashes) {
        return analyzeTaskChanges(repoRoot, goldenAtoms, currentAtoms, semanticChangedAtoms, manifestRows,
                curTaskEnv, looseClassByteHashes, looseClassPaths, looseFileByteHashes, null);
    }

    public static AnalysisResult analyzeTaskChanges(
            Path repoRoot,
            Map<String, String> goldenAtoms,
            Map<String, String> currentAtoms,
            Set<String> semanticChangedAtoms,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, List<String>> looseClassPaths,
            Map<String, String> looseFileByteHashes,
            Iterable<List<String>> witnessAtoms) {
        return analyzeTaskChanges(repoRoot, goldenAtoms, currentAtoms, semanticChangedAtoms, manifestRows,
                curTaskEnv, looseClassByteHashes, looseClassPaths, looseFileByteHashes, witnessAtoms, null, null);
    }

    public static AnalysisResult analyzeTaskChanges(
            Path repoRoot,
            Map<String, String> goldenAtoms,
            Map<String, String> currentAtoms,
            Set<String> semanticChangedAtoms,
            Map<String, AxiomRunner.ModuleClasspath> manifestRows,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, List<String>> looseClassPaths,
            Map<String, String> looseFileByteHashes,
            Iterable<List<String>> witnessAtoms,
            AxiomBinaryStore.IndexedStore indexedGolden,
            TaskEnvironments.ManifestContext manifestContext) {
        Set<String> changedTaskAtoms = new TreeSet<>();
        Set<String> changedTaskResParents = new TreeSet<>();
        for (String key : semanticChangedAtoms) {
            if (TaskEnvironments.isTaskAtom(key)) {
                changedTaskAtoms.add(key);
            } else if (key.startsWith(TaskEnvironments.TASK_RES_PREFIX)) {
                String parentTask = TaskEnvironments.TASK_PREFIX
                        + key.substring(TaskEnvironments.TASK_RES_PREFIX.length());
                changedTaskResParents.add(parentTask);
            }
        }
        Set<String> allAffectedTasks = new TreeSet<>(changedTaskAtoms);
        allAffectedTasks.addAll(changedTaskResParents);
        if (allAffectedTasks.isEmpty()) {
            return AnalysisResult.EMPTY;
        }

        MetadataIndex metaIndex = new MetadataIndex(goldenAtoms);
        Map<String, EntrySnapshot> baselineEntryCache = new HashMap<>();
        Map<String, String> baselineEntryErrorCache = new HashMap<>();
        Map<String, EntrySnapshot> currentEntryCache = new HashMap<>(curTaskEnv.entrySnapshots());
        Map<String, UnverifiedBytesDiagnostic> unverifiedDiagCache = new HashMap<>();
        Map<String, Set<String>> safeLooseHashes = looseClassByteHashes == null ? Map.of() : looseClassByteHashes;
        Map<String, List<String>> safeLoosePaths = looseClassPaths == null ? Map.of() : looseClassPaths;
        Map<String, String> safeLooseFiles = looseFileByteHashes == null ? Map.of() : looseFileByteHashes;
        Map<String, AxiomRunner.ModuleClasspath> taskAtomToRow = new HashMap<>();
        if (manifestRows != null) {
            for (AxiomRunner.ModuleClasspath row : manifestRows.values()) {
                String ta = curTaskEnv.rowKeyToAtom().get(row.key());
                if (ta != null) taskAtomToRow.put(ta, row);
            }
        }

        LookupIndex lookups = null;
        Map<String, Set<String>> retainedLookups = new HashMap<>();
        ShadowAndScannerCache sharedCache = new ShadowAndScannerCache(curTaskEnv, currentEntryCache, manifestContext);

        Set<String> narrowedTasks = new TreeSet<>();
        Map<String, TaskChangeDetail> details = new TreeMap<>();
        List<CandidateTask> candidates = new ArrayList<>();

        // Pre-decode baseline task snapshots in parallel when many tasks changed (e.g. shared core JAR edit)
        Map<String, DecodeResult<TaskSnapshot>> predecodedTasks = Map.of();
        if (allAffectedTasks.size() > 4) {
            metaIndex.prepareForParallelReads();
            ConcurrentHashMap<String, DecodeResult<TaskSnapshot>> decoded = new ConcurrentHashMap<>(allAffectedTasks.size() * 2);
            allAffectedTasks.parallelStream().forEach(taskAtomKey -> {
                if (!changedTaskAtoms.contains(taskAtomKey)) return;
                String gHash = goldenAtoms.get(taskAtomKey);
                String cHash = currentAtoms.get(taskAtomKey);
                if (gHash != null && cHash != null && curTaskEnv.taskSnapshots().get(taskAtomKey) != null) {
                    decoded.put(taskAtomKey, metaIndex.decodeTask(taskAtomKey, gHash));
                }
            });
            predecodedTasks = decoded;
        }

        for (String taskAtomKey : allAffectedTasks) {
            boolean rawTaskChanged = changedTaskAtoms.contains(taskAtomKey);
            boolean taskResChanged = changedTaskResParents.contains(taskAtomKey);

            // Resource-only change (TASK_RES: changed while TASK: itself stayed identical)
            if (!rawTaskChanged && taskResChanged) {
                details.put(taskAtomKey, new TaskChangeDetail(
                        taskAtomKey, false,
                        "conservative: packaged Android resources changed (TASK_RES:)",
                        List.of(EntryChange.simple(
                                ChangeCategory.ANDROID_RESOURCE_APK,
                                TaskEnvironments.taskResAtomKey(taskAtomKey),
                                "android_resource_apk or android_merged_assets changed"))));
                continue;
            }

            String goldenTaskHash = goldenAtoms.get(taskAtomKey);
            String currentTaskHash = currentAtoms.get(taskAtomKey);
            TaskSnapshot curSnap = curTaskEnv.taskSnapshots().get(taskAtomKey);
            if (goldenTaskHash == null || currentTaskHash == null || curSnap == null) {
                String why = goldenTaskHash == null ? "new task at HEAD"
                        : currentTaskHash == null ? "task missing from current manifest"
                        : "no current task snapshot";
                List<EntryChange> cs = new ArrayList<>();
                cs.add(EntryChange.simple(ChangeCategory.CLASSPATH_STRUCTURE, taskAtomKey, why));
                if (taskResChanged) {
                    cs.add(EntryChange.simple(ChangeCategory.ANDROID_RESOURCE_APK,
                            TaskEnvironments.taskResAtomKey(taskAtomKey),
                            "android_resource_apk or android_merged_assets changed"));
                }
                details.put(taskAtomKey, new TaskChangeDetail(taskAtomKey, false, "conservative: " + why, cs));
                continue;
            }

            DecodeResult<TaskSnapshot> baseDec = predecodedTasks.getOrDefault(
                    taskAtomKey, null);
            if (baseDec == null) baseDec = metaIndex.decodeTask(taskAtomKey, goldenTaskHash);
            if (baseDec.state() == DecodeState.MISSING) {
                List<EntryChange> cs = new ArrayList<>();
                cs.add(EntryChange.simple(
                        ChangeCategory.NO_BASELINE_METADATA, taskAtomKey, "captured without TENV metadata"));
                if (taskResChanged) {
                    cs.add(EntryChange.simple(ChangeCategory.ANDROID_RESOURCE_APK,
                            TaskEnvironments.taskResAtomKey(taskAtomKey),
                            "android_resource_apk or android_merged_assets changed"));
                }
                details.put(taskAtomKey, new TaskChangeDetail(
                        taskAtomKey, false,
                        "conservative: golden store has no task-entry metadata (re-snapshot to enable diagnostics and narrowing)",
                        cs));
                continue;
            }
            if (baseDec.state() == DecodeState.INVALID) {
                List<EntryChange> cs = new ArrayList<>();
                cs.add(EntryChange.simple(ChangeCategory.INVALID_BASELINE_METADATA, taskAtomKey, baseDec.error()));
                if (taskResChanged) {
                    cs.add(EntryChange.simple(ChangeCategory.ANDROID_RESOURCE_APK,
                            TaskEnvironments.taskResAtomKey(taskAtomKey),
                            "android_resource_apk or android_merged_assets changed"));
                }
                details.put(taskAtomKey, new TaskChangeDetail(
                        taskAtomKey, false,
                        "conservative: invalid baseline task metadata (" + baseDec.error() + ")",
                        cs));
                continue;
            }

            TaskSnapshot baseSnap = baseDec.value();
            List<EntryChange> changes = new ArrayList<>();
            boolean eligibleForNarrowing = true;
            String blockReason = null;

            if (!baseSnap.allWitnessesCapable()) {
                eligibleForNarrowing = false;
                blockReason = "baseline witnesses captured by older recorder without full class-availability probes";
            }

            if (!baseSnap.launchDigest().equals(curSnap.launchDigest())) {
                changes.add(EntryChange.simple(ChangeCategory.LAUNCH_CONFIG, "launch/JVM config", "launch or filter settings changed"));
                eligibleForNarrowing = false;
                if (blockReason == null) blockReason = "launch/JVM configuration changed";
            }
            if (!baseSnap.missingEntriesDigest().equals(curSnap.missingEntriesDigest())) {
                changes.add(EntryChange.simple(ChangeCategory.MISSING_CLASSPATH_ENTRIES, "missing classpath entries", "declared missing entries changed"));
                eligibleForNarrowing = false;
                if (blockReason == null) blockReason = "missing classpath entries changed";
            }

            List<TaskEntryRef> baseEntries = baseSnap.entries();
            List<TaskEntryRef> curEntries = curSnap.entries();
            boolean structureChanged = baseEntries.size() != curEntries.size();
            if (!structureChanged) {
                for (int i = 0; i < baseEntries.size(); i++) {
                    TaskEntryRef b = baseEntries.get(i);
                    TaskEntryRef c = curEntries.get(i);
                    if (b.kind() != c.kind()) {
                        structureChanged = true;
                        break;
                    }
                    if (b.kind() != TaskEnvironments.EntryKind.EXTERNAL_CONTENT
                            && !b.identity().equals(c.identity())) {
                        structureChanged = true;
                        break;
                    }
                }
            }

            List<JarInventoryDelta> jarCandidates = new ArrayList<>();

            if (structureChanged) {
                String summary = summarizeStructureChange(baseEntries, curEntries);
                changes.add(EntryChange.simple(ChangeCategory.CLASSPATH_STRUCTURE, "runtime classpath", summary));
                eligibleForNarrowing = false;
                if (blockReason == null) blockReason = "classpath structure/order changed";
            } else {
                for (int i = 0; i < curEntries.size(); i++) {
                    TaskEntryRef b = baseEntries.get(i);
                    TaskEntryRef c = curEntries.get(i);
                    switch (c.kind()) {
                        case EXTERNAL_CONTENT -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                String label = c.identity().equals(b.identity())
                                        ? c.identity()
                                        : b.identity() + " -> " + c.identity();
                                changes.add(EntryChange.simple(ChangeCategory.EXTERNAL_JAR, label, "external jar content changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "external jar changed (" + c.identity() + ")";
                            }
                        }
                        case REPO_R_JAR -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.R_JAR_SCHEMA, c.identity(), "R.jar schema changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "R.jar schema changed";
                            }
                        }
                        case REPO_RESOURCE_DIR -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.RESOURCE_DIR, c.identity(), "resource directory changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "resource directory changed";
                            }
                        }
                        case REPO_UNIT_TEST_CONFIG -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.UNIT_TEST_CONFIG, c.identity(), "unit test config/manifest changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "unit test config changed";
                            }
                        }
                        case REPO_FULL_CONTENT -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.FULL_CONTENT_ENTRY, c.identity(), "full-content classpath entry changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "full-content entry changed";
                            }
                        }
                        case REPO_CLASSES_DIR -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.CLASSES_DIR_RESOURCES, c.identity(), "non-class files changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "non-class files changed in " + c.identity();
                            }
                            if (!b.cbytesDigest().equals(c.cbytesDigest())) {
                                UnverifiedBytesDiagnostic diag = unverifiedDiagCache.computeIfAbsent(
                                        c.kind() + "\0" + c.identity() + "\0" + c.cbytesDigest(),
                                        k -> describeUnverifiedByteChange(
                                                TaskEnvironments.EntryKind.REPO_CLASSES_DIR,
                                                c.identity(), c.cbytesDigest(), curTaskEnv,
                                                safeLooseHashes, safeLoosePaths, safeLooseFiles));
                                changes.add(EntryChange.simple(
                                        ChangeCategory.CLASSES_DIR_UNVERIFIED_BYTES, c.identity(), diag.detail()));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = diag.blockReason();
                            }
                            if (!b.inventoryDigest().equals(c.inventoryDigest())) {
                                EntrySnapshot curInv = resolveCurrentEntrySnapshot(
                                        TaskEnvironments.EntryKind.REPO_CLASSES_DIR, c.identity(),
                                        curTaskEnv, currentEntryCache);
                                EntryChange invChange = diffEntryInventory(
                                        ChangeCategory.CLASSES_DIR_INVENTORY, c.identity(), b.inventoryDigest(),
                                        curInv, metaIndex, baselineEntryCache, baselineEntryErrorCache);
                                changes.add(invChange);
                                // Keep REPO_CLASSES_DIR conservative (can include test discovery roots / filesystem scans)
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "classes directory inventory changed (" + c.identity() + ")";
                            }
                        }
                        case REPO_MOD_JAR -> {
                            if (!b.primaryDigest().equals(c.primaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.JAR_MANIFEST, c.identity(), "META-INF/MANIFEST.MF changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "JAR manifest changed (" + c.identity() + ")";
                            }
                            if (!b.secondaryDigest().equals(c.secondaryDigest())) {
                                changes.add(EntryChange.simple(ChangeCategory.JAR_RESOURCES, c.identity(), "non-class JAR resources changed"));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = "JAR resources changed (" + c.identity() + ")";
                            }
                            if (!b.cbytesDigest().equals(c.cbytesDigest())) {
                                UnverifiedBytesDiagnostic diag = unverifiedDiagCache.computeIfAbsent(
                                        c.kind() + "\0" + c.identity() + "\0" + c.cbytesDigest(),
                                        k -> describeUnverifiedByteChange(
                                                TaskEnvironments.EntryKind.REPO_MOD_JAR,
                                                c.identity(), c.cbytesDigest(), curTaskEnv,
                                                safeLooseHashes, safeLoosePaths, safeLooseFiles));
                                changes.add(EntryChange.simple(
                                        ChangeCategory.JAR_UNVERIFIED_BYTES, c.identity(), diag.detail()));
                                eligibleForNarrowing = false;
                                if (blockReason == null) blockReason = diag.blockReason();
                            }
                            if (!b.inventoryDigest().equals(c.inventoryDigest())) {
                                EntrySnapshot curInv = resolveCurrentEntrySnapshot(
                                        TaskEnvironments.EntryKind.REPO_MOD_JAR, c.identity(),
                                        curTaskEnv, currentEntryCache);
                                EntryChange invChange = diffEntryInventory(
                                        ChangeCategory.JAR_INVENTORY, c.identity(), b.inventoryDigest(),
                                        curInv, metaIndex, baselineEntryCache, baselineEntryErrorCache);
                                changes.add(invChange);
                                if (invChange.detail() != null) {
                                    eligibleForNarrowing = false;
                                    if (blockReason == null) blockReason = invChange.detail();
                                } else if (!invChange.multiplicityChangedClasses().isEmpty()) {
                                    eligibleForNarrowing = false;
                                    if (blockReason == null) {
                                        blockReason = "duplicate class multiplicity changed in " + c.identity();
                                    }
                                } else if (!invChange.addedClasses().isEmpty() || !invChange.removedClasses().isEmpty()) {
                                    EntrySnapshot baseInvSnap = baselineEntryCache.get(c.identity() + "\0" + b.inventoryDigest());
                                    if (baseInvSnap == null) {
                                        eligibleForNarrowing = false;
                                        if (blockReason == null) blockReason = "missing baseline inventory for " + c.identity();
                                    } else {
                                        jarCandidates.add(new JarInventoryDelta(
                                                c.identity(), invChange.addedClasses(), invChange.removedClasses(), baseInvSnap));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (taskResChanged) {
                changes.add(EntryChange.simple(
                        ChangeCategory.ANDROID_RESOURCE_APK,
                        TaskEnvironments.taskResAtomKey(taskAtomKey),
                        "android_resource_apk or android_merged_assets changed"));
            }

            if (changes.isEmpty()) {
                changes.add(EntryChange.simple(
                        ChangeCategory.INVALID_BASELINE_METADATA, taskAtomKey,
                        "task hash changed without matching component delta"));
                eligibleForNarrowing = false;
                blockReason = "unexplained task fingerprint delta";
            }

            if (!eligibleForNarrowing || jarCandidates.isEmpty()) {
                details.put(taskAtomKey, new TaskChangeDetail(
                        taskAtomKey, false,
                        "conservative: " + (blockReason != null ? blockReason : "non-inventory task change"),
                        changes));
                continue;
            }

            AxiomRunner.ModuleClasspath row = taskAtomToRow.get(taskAtomKey);
            if (row == null) {
                details.put(taskAtomKey, new TaskChangeDetail(
                        taskAtomKey, false, "conservative: missing manifest row for task", changes));
                continue;
            }
            candidates.add(new CandidateTask(taskAtomKey, taskResChanged, baseSnap, row, changes, jarCandidates));
        }

        if (!candidates.isEmpty()) {
            lookups = (indexedGolden != null && indexedGolden.atomsStrictlyAscending)
                    ? LookupIndex.buildFromIndexed(indexedGolden)
                    : LookupIndex.build(goldenAtoms, witnessAtoms);
            List<String> decodedResLookups = lookups.unattributedResources();

            // Filter out ServiceLoader-vetoed tasks before prewarming so we don't do needless I/O
            List<CandidateTask> scannerCandidates = new ArrayList<>(candidates.size());
            Set<String> allChangedClasses = new HashSet<>();
            List<AxiomRunner.ModuleClasspath> candidateRows = new ArrayList<>(candidates.size());
            for (CandidateTask candTask : candidates) {
                if (lookups.unattributedService() || (!candTask.baseSnap().archUnitAbsent()
                        && lookups.byTask().getOrDefault(candTask.taskAtomKey(), Set.of()).stream()
                                .anyMatch(k -> k.startsWith(DynamicAtoms.SVC_PREFIX)))) {
                    details.put(candTask.taskAtomKey(), new TaskChangeDetail(
                            candTask.taskAtomKey(), false,
                            "conservative: ServiceLoader lookup without complete isolation evidence",
                            candTask.changes()));
                    continue;
                }
                scannerCandidates.add(candTask);
                candidateRows.add(candTask.row());
                for (JarInventoryDelta jd : candTask.jarCandidates()) {
                    allChangedClasses.addAll(jd.addedClasses());
                    allChangedClasses.addAll(jd.removedClasses());
                }
            }

            if (!scannerCandidates.isEmpty()) {
                sharedCache.prewarmForNarrowing(candidateRows, allChangedClasses);
            }

            Map<String, GateEResult> gateECache = new HashMap<>();

            for (CandidateTask candTask : scannerCandidates) {
                String taskAtomKey = candTask.taskAtomKey();
                boolean taskResChanged = candTask.taskResChanged();
                TaskSnapshot baseSnap = candTask.baseSnap();
                AxiomRunner.ModuleClasspath row = candTask.row();
                List<EntryChange> changes = candTask.changes();
                List<JarInventoryDelta> jarCandidates = candTask.jarCandidates();

                // Task-level classpath scanner & heavy-test guard (fail closed on unreadable files/archives)
                String scannerBlock = sharedCache.checkTaskForClasspathScanners(row, baseSnap.archUnitAbsent());
                if (scannerBlock != null) {
                    details.put(taskAtomKey, new TaskChangeDetail(
                            taskAtomKey, false, "conservative: " + scannerBlock, changes));
                    continue;
                }

                // A removed class can expose another definition. Check both directions for shadowing.
                Set<String> narrowedKinds = new LinkedHashSet<>();
                int removedCount = 0;
                Map<String, String> changedClassToSourceRel = new HashMap<>();
                List<String> inventoryChanges = new ArrayList<>();
                String gateFailure = null;
                for (JarInventoryDelta cand : jarCandidates) {
                    Path jarPath = curTaskEnv.relPathToRealPath().get(cand.relPath());
                    if (jarPath == null || !sharedCache.stat(jarPath).isRegularFile()) {
                        gateFailure = "cannot read module JAR " + cand.relPath();
                        break;
                    }
                    Set<String> removedInJar = Set.copyOf(cand.removedClasses());
                    for (String cls : cand.removedClasses()) {
                        String evidence = cand.baseline().removalEvidence().get(cls);
                        if (evidence == null || cand.baseline().classInventory().get(cls) != 1) {
                            gateFailure = "class removed without verified Kotlin bytecode: " + cls;
                            break;
                        }
                        if (PRIVATE_FACADE.equals(evidence)) {
                            narrowedKinds.add("removed private-only Kotlin file facade");
                        } else {
                            // A nested lambda may disappear with its parent. Every removed parent must
                            // pass this same loop, and the decoder requires a strictly shorter owner name.
                            String owner = evidence.substring(2, evidence.indexOf('#'));
                            String header = "H:" + owner;
                            if (cand.baseline().classInventory().getOrDefault(owner, 0) != 1
                                    || !goldenAtoms.containsKey(header) || !goldenAtoms.containsKey(evidence)
                                    || !(currentAtoms.containsKey(header) || removedInJar.contains(owner))
                                    || !(semanticChangedAtoms.contains(header) || semanticChangedAtoms.contains(evidence))) {
                                gateFailure = "missing or unchanged enclosing owner for removed class " + cls;
                                break;
                            }
                            narrowedKinds.add("removed enclosed Kotlin coroutine/lambda");
                        }
                        if (!goldenAtoms.containsKey("H:" + cls) || currentAtoms.containsKey("H:" + cls)
                                || safeLooseHashes.containsKey(cls) || !semanticChangedAtoms.contains("H:" + cls)) {
                            gateFailure = "packaging-only or untracked removal of " + cls;
                            break;
                        }
                        if (changedClassToSourceRel.put(cls, cand.relPath()) != null
                                || findResourceLookupCollision(cls, decodedResLookups) != null) {
                            gateFailure = "ambiguous source or resource lookup for removed class " + cls;
                            break;
                        }
                        inventoryChanges.add(cls);
                        removedCount++;
                    }
                    if (gateFailure != null) break;
                    for (String cls : cand.addedClasses()) {
                        String prevSrc = changedClassToSourceRel.put(cls, cand.relPath());
                        if (prevSrc != null && !prevSrc.equals(cand.relPath())) {
                            gateFailure = "shadowing: " + cls + " added in multiple JARs (" + prevSrc + ", " + cand.relPath() + ")";
                            break;
                        }
                        inventoryChanges.add(cls);
                        // Gate A: genuinely new in repo (blocks packaging-only addition of existing loose class)
                        if (goldenAtoms.containsKey("H:" + cls)) {
                            gateFailure = "packaging-only addition (baseline already tracked H:" + cls + ")";
                            break;
                        }
                        // Gate B: unique loose match
                        Set<String> loose = looseClassByteHashes == null ? null : looseClassByteHashes.get(cls);
                        if (loose == null || loose.size() != 1) {
                            gateFailure = "added class has no unique loose definition: " + cls;
                            break;
                        }
                        // Gate C: RES: lookup exposure
                        String resCollision = findResourceLookupCollision(cls, decodedResLookups);
                        if (resCollision != null) {
                            gateFailure = "resource lookup collision (" + resCollision + ") for " + cls;
                            break;
                        }
                    }
                    if (gateFailure != null) break;
                }

                // Gate D: Batched shadowing check across JDK, source JAR manifests/versioned entries,
                // and ALL other classpath entries of this task.
                if (gateFailure == null) {
                    gateFailure = sharedCache.checkShadowingBatched(row, changedClassToSourceRel, inventoryChanges);
                }

                // Gate E: Strict Tier-1 Kotlin bytecode shape + owner/change verification (memoized per JAR delta)
                if (gateFailure == null) {
                    for (JarInventoryDelta cand : jarCandidates) {
                        String gateKey = cand.relPath() + "\0" + cand.baseline().inventoryDigest();
                        GateEResult ge = gateECache.computeIfAbsent(gateKey, k -> {
                            Path jarPath = curTaskEnv.relPathToRealPath().get(cand.relPath());
                            Set<String> kinds = new LinkedHashSet<>();
                            try (JarBytecodeInspector inspector = new JarBytecodeInspector(jarPath, looseClassByteHashes)) {
                                Set<String> removed = Set.copyOf(cand.removedClasses());
                                for (String cls : removed) {
                                    String method = cand.baseline().removalEvidence().get(cls);
                                    if (PRIVATE_FACADE.equals(method)) continue;
                                    String owner = method.substring(2, method.indexOf('#'));
                                    if (removed.contains(owner)) continue; // Verified independently in the same delta.
                                    ParsedClassShape surviving = inspector.parseFromJar(owner);
                                    if (surviving == null || !owner.equals(surviving.internalName())) {
                                        return new GateEResult("unverified enclosing class after removal: " + owner, Set.of());
                                    }
                                }
                                Set<String> addedSet = new HashSet<>(cand.addedClasses());
                                for (String cls : cand.addedClasses()) {
                                    ClassQualification q = inspector.qualify(
                                            cls, addedSet, cand.baseline().classInventory(), semanticChangedAtoms);
                                    if (!q.qualified()) {
                                        return new GateEResult(q.reason(), Set.of());
                                    }
                                    kinds.add(q.kindLabel());
                                }
                                return new GateEResult(null, kinds);
                            }
                        });
                        if (ge.failure() != null) {
                            gateFailure = ge.failure();
                            break;
                        }
                        narrowedKinds.addAll(ge.kinds());
                    }
                }

                if (gateFailure != null) {
                    details.put(taskAtomKey, new TaskChangeDetail(
                            taskAtomKey, false, "conservative: " + gateFailure, changes));
                } else {
                    narrowedTasks.add(taskAtomKey);
                    Set<String> retained = lookups.affectedKeys(taskAtomKey, inventoryChanges);
                    if (!retained.isEmpty()) retainedLookups.put(taskAtomKey, retained);
                    String status = "narrowed (" + String.join(", ", narrowedKinds) + "; "
                            + (inventoryChanges.size() - removedCount) + " added class(es)"
                            + (removedCount == 0 ? "" : ", " + removedCount + " removed class(es)") + ")"
                            + (retained.isEmpty() ? "" : "; retaining witnesses with ServiceLoader or colliding resource lookups, or a listing of build outputs")
                            + (taskResChanged ? "; TASK_RES: still invalidates Robolectric witnesses" : "");
                    details.put(taskAtomKey, new TaskChangeDetail(taskAtomKey, true, status, changes));
                }
            }
        }

        return new AnalysisResult(narrowedTasks, details, retainedLookups);
    }

    private record JarInventoryDelta(String relPath, List<String> addedClasses, List<String> removedClasses,
            EntrySnapshot baseline) {}

    private record CandidateTask(
            String taskAtomKey,
            boolean taskResChanged,
            TaskSnapshot baseSnap,
            AxiomRunner.ModuleClasspath row,
            List<EntryChange> changes,
            List<JarInventoryDelta> jarCandidates) {}

    private record GateEResult(String failure, Set<String> kinds) {}

    private record PathStat(boolean exists, boolean isDirectory, boolean isRegularFile, boolean isReadable) {
        static PathStat of(Path p) {
            boolean ex = Files.exists(p);
            if (!ex) return new PathStat(false, false, false, false);
            boolean dir = Files.isDirectory(p);
            boolean reg = !dir && Files.isRegularFile(p);
            boolean rd = Files.isReadable(p);
            return new PathStat(true, dir, reg, rd);
        }
    }

    private record UnverifiedBytesDiagnostic(String detail, String blockReason) {}

    /**
     * Explains why a {@code REPO_MOD_JAR} or {@code REPO_CLASSES_DIR} had a {@code cbytesDigest}
     * change, naming the exact classes and conflicting loose output paths whenever possible.
     * Invoked lazily only for entries whose {@code cbytesDigest} actually changed.
     */
    private static UnverifiedBytesDiagnostic describeUnverifiedByteChange(
            TaskEnvironments.EntryKind kind,
            String relPath,
            String curCbytesDigest,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, List<String>> looseClassPaths,
            Map<String, String> looseFileByteHashes) {
        if (TaskEnvironments.EMPTY_CBYTES_DIGEST.equals(curCbytesDigest)) {
            return new UnverifiedBytesDiagnostic(
                    "baseline had unverified/conflicting class bytes that now match unique loose outputs at HEAD",
                    "loose class verification state changed for " + relPath);
        }
        Path realPath = curTaskEnv.relPathToRealPath().get(relPath);
        if (realPath == null || !Files.exists(realPath)) {
            return fallbackUnverifiedDiagnostic(kind, relPath);
        }

        List<String> conflicting = new ArrayList<>();
        List<String> mismatched = new ArrayList<>();
        List<String> untracked = new ArrayList<>();
        List<String> duplicates = new ArrayList<>();

        try {
            if (kind == TaskEnvironments.EntryKind.REPO_MOD_JAR) {
                try (ZipFile zip = new ZipFile(realPath.toFile())) {
                    List<ZipEntry> entries = new ArrayList<>();
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements()) entries.add(en.nextElement());
                    entries.sort(java.util.Comparator.comparing(ZipEntry::getName));
                    String prevName = null;
                    int occurrence = 0;
                    for (ZipEntry entry : entries) {
                        if (entry.isDirectory()) continue;
                        String name = entry.getName();
                        if (!name.endsWith(".class")) continue;
                        occurrence = name.equals(prevName) ? occurrence + 1 : 0;
                        prevName = name;
                        String internalName = name.substring(0, name.length() - 6);
                        byte[] bytes;
                        try (InputStream in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }
                        String rawHash = sha256Hex16(bytes);
                        classifyUnverifiedClass(
                                internalName, rawHash, occurrence,
                                looseClassByteHashes, looseClassPaths, looseFileByteHashes,
                                conflicting, mismatched, untracked, duplicates);
                    }
                }
            } else if (kind == TaskEnvironments.EntryKind.REPO_CLASSES_DIR) {
                String relPrefix = (relPath == null || relPath.isEmpty()) ? "" : (relPath + "/");
                List<Path> files;
                try (var walk = Files.walk(realPath)) {
                    files = walk.filter(Files::isRegularFile).sorted().toList();
                }
                for (Path f : files) {
                    String rel = realPath.relativize(f).toString().replace('\\', '/');
                    if (!rel.endsWith(".class")) continue;
                    String internalName = rel.substring(0, rel.length() - 6);
                    String precomputed = !relPrefix.isEmpty() ? looseFileByteHashes.get(relPrefix + rel) : null;
                    String rawHash = precomputed != null ? precomputed : sha256Hex16(Files.readAllBytes(f));
                    classifyUnverifiedClass(
                            internalName, rawHash, 0,
                            looseClassByteHashes, looseClassPaths, looseFileByteHashes,
                            conflicting, mismatched, untracked, duplicates);
                }
            }
        } catch (IOException | RuntimeException e) {
            return fallbackUnverifiedDiagnostic(kind, relPath);
        }

        List<String> parts = new ArrayList<>();
        if (!conflicting.isEmpty()) {
            parts.add("conflicting loose outputs: " + sampleClasses(conflicting, 3));
        }
        if (!mismatched.isEmpty()) {
            parts.add("transformed/mismatched bytes: " + sampleClasses(mismatched, 3));
        }
        if (!untracked.isEmpty()) {
            parts.add("no matching loose output: " + sampleClasses(untracked, 3));
        }
        if (!duplicates.isEmpty()) {
            parts.add("duplicate JAR entries: " + sampleClasses(duplicates, 3));
        }
        if (parts.isEmpty()) {
            return fallbackUnverifiedDiagnostic(kind, relPath);
        }
        String detail = String.join("; ", parts);
        String blockReason;
        if (!conflicting.isEmpty() && mismatched.isEmpty() && untracked.isEmpty() && duplicates.isEmpty()) {
            blockReason = "conflicting loose class outputs for " + relPath;
        } else if (!mismatched.isEmpty() || !untracked.isEmpty()) {
            blockReason = "transformed or untracked bytecode in " + relPath;
        } else {
            blockReason = "duplicate class entries in " + relPath;
        }
        return new UnverifiedBytesDiagnostic(detail, blockReason);
    }

    private static void classifyUnverifiedClass(
            String internalName,
            String rawHash,
            int occurrence,
            Map<String, Set<String>> looseClassByteHashes,
            Map<String, List<String>> looseClassPaths,
            Map<String, String> looseFileByteHashes,
            List<String> conflicting,
            List<String> mismatched,
            List<String> untracked,
            List<String> duplicates) {
        if (occurrence > 0) {
            duplicates.add(internalName);
            return;
        }
        Set<String> tracked = looseClassByteHashes.get(internalName);
        if (tracked != null && tracked.size() == 1 && tracked.contains(rawHash)) {
            return;
        }
        List<String> paths = looseClassPaths.getOrDefault(internalName, List.of());
        if (tracked == null || tracked.isEmpty()) {
            untracked.add(internalName);
        } else if (tracked.size() > 1) {
            if (!paths.isEmpty()) {
                List<String> matchingPaths = new ArrayList<>();
                List<String> otherPaths = new ArrayList<>();
                for (String p : paths) {
                    String fh = looseFileByteHashes.get(p);
                    if (rawHash.equals(fh)) matchingPaths.add(p);
                    else otherPaths.add(p);
                }
                if (!matchingPaths.isEmpty() && !otherPaths.isEmpty()) {
                    conflicting.add(internalName + " [matches " + sampleClasses(matchingPaths, 2)
                            + "; conflicts with " + sampleClasses(otherPaths, 3) + "]");
                } else {
                    conflicting.add(internalName + " [differs from " + sampleClasses(paths, 4) + "]");
                }
            } else {
                conflicting.add(internalName + " [" + tracked.size() + " distinct loose variants]");
            }
        } else {
            if (!paths.isEmpty()) {
                mismatched.add(internalName + " [differs from " + sampleClasses(paths, 2) + "]");
            } else {
                mismatched.add(internalName);
            }
        }
    }

    private static UnverifiedBytesDiagnostic fallbackUnverifiedDiagnostic(
            TaskEnvironments.EntryKind kind, String relPath) {
        if (kind == TaskEnvironments.EntryKind.REPO_CLASSES_DIR) {
            return new UnverifiedBytesDiagnostic(
                    "unverified/ambiguous class bytes changed",
                    "unverified class bytes changed in " + relPath);
        }
        return new UnverifiedBytesDiagnostic(
                "transformed/untracked/multi-variant class bytes changed",
                "transformed or multi-variant bytecode in " + relPath);
    }

    private static EntrySnapshot resolveCurrentEntrySnapshot(
            TaskEnvironments.EntryKind kind,
            String relPath,
            TaskEnvironments.Computed curTaskEnv,
            Map<String, EntrySnapshot> cache) {
        EntrySnapshot existing = cache.get(relPath);
        if (existing != null) return existing;
        Path realPath = curTaskEnv.relPathToRealPath().get(relPath);
        if (realPath == null) return null;
        EntrySnapshot loaded = TaskEnvironments.readEntryInventory(kind, realPath);
        if (loaded != null) cache.put(relPath, loaded);
        return loaded;
    }

    private static EntryChange diffEntryInventory(
            ChangeCategory category,
            String relPath,
            String baselineInvDigest,
            EntrySnapshot curSnap,
            MetadataIndex metaIndex,
            Map<String, EntrySnapshot> cache,
            Map<String, String> errCache) {
        String cacheKey = relPath + "\0" + baselineInvDigest;
        EntrySnapshot baseSnap = cache.get(cacheKey);
        String err = errCache.get(cacheKey);
        if (baseSnap == null && err == null) {
            DecodeResult<EntrySnapshot> dec = metaIndex.decodeEntry(relPath, baselineInvDigest);
            if (dec.state() == DecodeState.OK) {
                baseSnap = dec.value();
                cache.put(cacheKey, baseSnap);
            } else {
                err = dec.state() == DecodeState.MISSING
                        ? "missing baseline class inventory for " + relPath
                        : "invalid baseline class inventory for " + relPath + " (" + dec.error() + ")";
                errCache.put(cacheKey, err);
            }
        }
        if (baseSnap == null || curSnap == null) {
            return EntryChange.simple(category, relPath,
                    err != null ? err : ("missing current inventory for " + relPath));
        }

        TreeMap<String, Integer> baseInv = baseSnap.classInventory();
        TreeMap<String, Integer> curInv = curSnap.classInventory();
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> multChanged = new ArrayList<>();

        for (Map.Entry<String, Integer> e : curInv.entrySet()) {
            Integer prev = baseInv.get(e.getKey());
            if (prev == null) {
                added.add(e.getKey());
                if (e.getValue() > 1) {
                    multChanged.add(e.getKey());
                }
            } else if (!prev.equals(e.getValue())) {
                multChanged.add(e.getKey());
            }
        }
        for (String k : baseInv.keySet()) {
            if (!curInv.containsKey(k)) {
                removed.add(k);
            }
        }
        return new EntryChange(category, relPath, added, removed, multChanged, null);
    }

    private static String summarizeStructureChange(List<TaskEntryRef> base, List<TaskEntryRef> cur) {
        if (base.size() != cur.size()) {
            return "classpath entry count changed (" + base.size() + " -> " + cur.size() + ")";
        }
        for (int i = 0; i < base.size(); i++) {
            TaskEntryRef b = base.get(i);
            TaskEntryRef c = cur.get(i);
            if (b.kind() != c.kind() || (b.kind() != TaskEnvironments.EntryKind.EXTERNAL_CONTENT
                    && !b.identity().equals(c.identity()))) {
                return "entry #" + i + " changed (" + b.kind() + ":" + b.identity()
                        + " -> " + c.kind() + ":" + c.identity() + ")";
            }
        }
        return "classpath order changed";
    }

    // Witnesses are already unioned across every task that executed the test. A lookup
    // with missing attribution must still veto narrowing everywhere, including legacy callers.
    private record LookupIndex(Map<String, Set<String>> byTask, List<String> unattributedResources,
            boolean unattributedService) {

        static LookupIndex buildFromIndexed(AxiomBinaryStore.IndexedStore store) {
            int[] svcRange = store.prefixRange(DynamicAtoms.SVC_PREFIX);
            int[] resRange = store.prefixRange(DynamicAtoms.RES_PREFIX);
            int[] outputs = store.prefixRange(DynamicAtoms.OUTPUT_LISTING);
            boolean anyHashed = outputs[0] < outputs[1];
            for (int a = svcRange[0]; a < svcRange[1]; a++) {
                if (!store.atomHashes[a].isEmpty()) { anyHashed = true; break; }
            }
            if (!anyHashed) {
                for (int a = resRange[0]; a < resRange[1]; a++) {
                    if (!store.atomHashes[a].isEmpty()) { anyHashed = true; break; }
                }
            }
            if (!anyHashed) return new LookupIndex(Map.of(), List.of(), false);

            int[] taskRange = store.prefixRange(TaskEnvironments.TASK_PREFIX);
            @SuppressWarnings("unchecked")
            List<String>[] tasksByTest = new List[store.testIds.length];
            for (int a = taskRange[0]; a < taskRange[1]; a++) {
                String taskAtom = store.atomKeys[a];
                for (int t : store.invertedIndex[a]) {
                    List<String> list = tasksByTest[t];
                    if (list == null) {
                        list = new ArrayList<>(2);
                        tasksByTest[t] = list;
                    }
                    list.add(taskAtom);
                }
            }

            Map<String, Set<String>> byTask = new HashMap<>();
            Set<String> attributed = new HashSet<>();
            Set<String> unassigned = new HashSet<>();
            int[][] ranges = {svcRange, resRange, outputs};
            for (int[] r : ranges) {
                for (int a = r[0]; a < r[1]; a++) {
                    String atom = store.atomKeys[a];
                    for (int t : store.invertedIndex[a]) {
                        List<String> tasks = tasksByTest[t];
                        if (tasks == null || tasks.isEmpty()) {
                            unassigned.add(atom);
                        } else {
                            for (String task : tasks) {
                                byTask.computeIfAbsent(task, k -> new HashSet<>()).add(atom);
                                attributed.add(atom);
                            }
                        }
                    }
                }
            }

            List<String> resources = new ArrayList<>();
            boolean service = false;
            for (int a = svcRange[0]; a < svcRange[1]; a++) {
                if (store.atomHashes[a].isEmpty()) continue;
                String key = store.atomKeys[a];
                if (attributed.contains(key) && !unassigned.contains(key)) continue;
                service = true;
            }
            for (int a = resRange[0]; a < resRange[1]; a++) {
                if (store.atomHashes[a].isEmpty()) continue;
                String key = store.atomKeys[a];
                if (attributed.contains(key) && !unassigned.contains(key)) continue;
                resources.add(decodeResource(key));
            }
            return new LookupIndex(byTask, resources, service);
        }

        static LookupIndex build(Map<String, String> golden, Iterable<List<String>> witnesses) {
            List<String> dynamicKeys = DynamicAtoms.dynamicKeys(golden);
            if (dynamicKeys.isEmpty()) return new LookupIndex(Map.of(), List.of(), false);
            Map<String, Set<String>> byTask = new HashMap<>();
            Set<String> attributed = new HashSet<>();
            Set<String> unassigned = new HashSet<>();
            if (witnesses != null) {
                for (List<String> atoms : witnesses) {
                    List<String> tasks = null;
                    for (String atom : atoms) {
                        if (!atom.startsWith(DynamicAtoms.SVC_PREFIX) && !atom.startsWith(DynamicAtoms.RES_PREFIX)
                                && !atom.equals(DynamicAtoms.OUTPUT_LISTING)) continue;
                        if (tasks == null) tasks = atoms.stream().filter(TaskEnvironments::isTaskAtom).toList();
                        if (tasks.isEmpty()) unassigned.add(atom);
                        for (String task : tasks) {
                            byTask.computeIfAbsent(task, k -> new HashSet<>()).add(atom);
                            attributed.add(atom);
                        }
                    }
                }
            }
            List<String> resources = new ArrayList<>();
            boolean service = false;
            for (String key : dynamicKeys) {
                if (attributed.contains(key) && !unassigned.contains(key)) continue;
                if (key.startsWith(DynamicAtoms.SVC_PREFIX)) service = true;
                if (key.startsWith(DynamicAtoms.RES_PREFIX)) resources.add(decodeResource(key));
            }
            return new LookupIndex(byTask, resources, service);
        }

        // Only after the entire inventory delta passes the task-wide safety checks can
        // a lookup veto be restricted to witnesses that actually recorded that lookup.
        Set<String> affectedKeys(String task, List<String> classes) {
            Set<String> affected = new HashSet<>();
            for (String key : byTask.getOrDefault(task, Set.of())) {
                if (key.startsWith(DynamicAtoms.SVC_PREFIX) || key.startsWith(DynamicAtoms.OUTPUT_LISTING)) {
                    affected.add(key);
                    continue;
                }
                String resource = decodeResource(key);
                for (String cls : classes) {
                    if (resourceCollision(cls, resource) != null) {
                        affected.add(key);
                        break;
                    }
                }
            }
            return affected;
        }

        private static String decodeResource(String key) {
            return AxiomProbes.decodeField(key.substring(DynamicAtoms.RES_PREFIX.length()));
        }
    }

    private static String findResourceLookupCollision(String internalClassName, List<String> decodedResLookups) {
        for (String res : decodedResLookups) {
            String collision = resourceCollision(internalClassName, res);
            if (collision != null) return collision;
        }
        return null;
    }

    private static String resourceCollision(String internalClassName, String resource) {
        String norm = resource.replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        if (norm.isEmpty() || ".".equals(norm)) return "root resource lookup";
        String dirPrefix = norm.endsWith("/") ? norm : norm + "/";
        if (norm.equals(internalClassName + ".class") || norm.endsWith(".kotlin_module")
                || internalClassName.startsWith(dirPrefix)) return "RES:" + norm;
        return null;
    }

    // ---- Shared Shadowing & Scanner Cache ---------------------------------------------------

    private static final class ShadowAndScannerCache {
        private final TaskEnvironments.Computed curTaskEnv;
        private final Map<String, EntrySnapshot> currentEntryCache;
        private final TaskEnvironments.ManifestContext manifestContext;
        private final ConcurrentHashMap<Path, ArchiveInfo> archiveCache = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Path, String> scannerEntryCache = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Path, String> dormantScannerEntryCache = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Path, String> testClassCheckCache = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Path, String> testRootScannerCache = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Path, PathStat> pathStatCache = new ConcurrentHashMap<>();
        private final Map<String, String> taskScannerCache = new HashMap<>();

        ShadowAndScannerCache(
                TaskEnvironments.Computed curTaskEnv,
                Map<String, EntrySnapshot> currentEntryCache,
                TaskEnvironments.ManifestContext manifestContext) {
            this.curTaskEnv = curTaskEnv;
            this.currentEntryCache = currentEntryCache;
            this.manifestContext = manifestContext;
        }

        private Path resolveReal(String rawEntry) {
            return manifestContext != null
                    ? manifestContext.resolveRealPath(rawEntry)
                    : TaskEnvironments.realPath(Path.of(rawEntry));
        }

        PathStat stat(Path p) {
            return pathStatCache.computeIfAbsent(p, PathStat::of);
        }

        /**
         * Pre-populates scanner, archive manifest, and class-shadowing caches in parallel across
         * all unique test class roots and classpath entries of narrowing-candidate tasks, opening
         * each unique JAR at most once instead of up to 3-4 times single-threaded.
         */
        void prewarmForNarrowing(
                List<AxiomRunner.ModuleClasspath> candidateRows,
                Set<String> allChangedInternalNames) {
            Set<Path> uniqueTestRoots = new LinkedHashSet<>();
            Set<Path> uniqueEntries = new LinkedHashSet<>();
            for (AxiomRunner.ModuleClasspath row : candidateRows) {
                boolean hasExplicit = false;
                for (Path dir : row.launch().testClassesDirs()) {
                    PathStat st = stat(dir);
                    if (st.exists()) {
                        hasExplicit = true;
                        if (st.isDirectory() && st.isReadable()) uniqueTestRoots.add(dir);
                    }
                }
                if (!hasExplicit) {
                    for (String entry : row.rawEntries()) {
                        String lower = entry.replace('\\', '/').toLowerCase(Locale.ROOT);
                        if (!entry.contains("Test") && !lower.substring(lower.lastIndexOf('/') + 1).contains("test")
                                && !lower.contains("/test/")) {
                            continue;
                        }
                        Path dir = Path.of(entry);
                        PathStat st = stat(dir);
                        if (st.isDirectory() && st.isReadable()) uniqueTestRoots.add(dir);
                    }
                }
                for (String rawEntry : row.rawEntries()) {
                    uniqueEntries.add(resolveReal(rawEntry));
                }
            }

            if (!uniqueTestRoots.isEmpty()) {
                uniqueTestRoots.parallelStream().forEach(this::scanTestRootForArchUnit);
            }
            if (!uniqueEntries.isEmpty()) {
                List<String> probeClasses = new ArrayList<>(allChangedInternalNames);
                uniqueEntries.parallelStream().forEach(entryPath -> prewarmClasspathEntry(entryPath, probeClasses));
            }
        }

        private String scanTestRootForArchUnit(Path root) {
            return testRootScannerCache.computeIfAbsent(root, r -> {
                try (java.util.stream.Stream<Path> walk = Files.walk(r)) {
                    List<Path> classFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class"))
                            .toList();
                    for (Path cf : classFiles) {
                        String check = testClassCheckCache.computeIfAbsent(
                                cf, ShadowAndScannerCache::checkTestClassForArchUnit);
                        if (!check.isEmpty()) {
                            return check + " (" + cf.getFileName() + ")";
                        }
                    }
                    return "";
                } catch (IOException | RuntimeException e) {
                    return "unreadable test classes root blocks scanner check: " + r.getFileName();
                }
            });
        }

        private void prewarmClasspathEntry(Path entryPath, List<String> probeClasses) {
            PathStat st = stat(entryPath);
            if (!st.exists()) return;
            if (st.isDirectory()) {
                scannerEntryCache.computeIfAbsent(entryPath, p -> scanDirectoryForScannerFramework(p, st));
                return;
            }
            if (!st.isRegularFile()) {
                scannerEntryCache.putIfAbsent(entryPath,
                        "unsupported classpath entry blocks scanner check: " + entryPath.getFileName());
                return;
            }
            try {
                if (!TaskEnvironments.looksLikeZip(entryPath)) {
                    scannerEntryCache.putIfAbsent(entryPath, "");
                    dormantScannerEntryCache.putIfAbsent(entryPath, "invalid ArchUnit archive");
                    archiveCache.putIfAbsent(entryPath, ArchiveInfo.UNREADABLE);
                    return;
                }
            } catch (IOException e) {
                String msg = "unreadable classpath archive blocks scanner check: " + entryPath.getFileName();
                scannerEntryCache.putIfAbsent(entryPath, msg);
                dormantScannerEntryCache.putIfAbsent(entryPath, msg);
                archiveCache.putIfAbsent(entryPath, ArchiveInfo.UNREADABLE);
                return;
            }
            // Single ZipFile open extracts scanner markers (normal + dormant), manifest Class-Path /
            // Multi-Release flags, AND probes all changed internal names for shadowing!
            try (ZipFile zip = new ZipFile(entryPath.toFile())) {
                String normalBlock = scanZipForScannerFramework(zip, entryPath, false);
                String dormantBlock = scanZipForScannerFramework(zip, entryPath, true);
                scannerEntryCache.putIfAbsent(entryPath, normalBlock);
                dormantScannerEntryCache.putIfAbsent(entryPath, dormantBlock);
                ArchiveInfo info = ArchiveInfo.loadFromOpenZip(zip, probeClasses);
                archiveCache.putIfAbsent(entryPath, info);
            } catch (IOException e) {
                String msg = "unreadable classpath archive blocks scanner check: " + entryPath.getFileName();
                scannerEntryCache.putIfAbsent(entryPath, msg);
                dormantScannerEntryCache.putIfAbsent(entryPath, msg);
                archiveCache.putIfAbsent(entryPath, ArchiveInfo.UNREADABLE);
            }
        }

        String checkTaskForClasspathScanners(AxiomRunner.ModuleClasspath row, boolean archUnitAbsent) {
            String cached = taskScannerCache.get(row.key());
            if (cached != null) return cached.isEmpty() ? null : cached;
            String blocked = detectTaskScanner(row, archUnitAbsent);
            taskScannerCache.put(row.key(), blocked == null ? "" : blocked);
            return blocked;
        }

        private String detectTaskScanner(AxiomRunner.ModuleClasspath row, boolean archUnitAbsent) {
            // 1. Walk effective test roots directly (do NOT drop traversal failures silently!)
            List<Path> testRoots = new ArrayList<>();
            for (Path dir : row.launch().testClassesDirs()) {
                PathStat st = stat(dir);
                if (st.exists()) {
                    if (!st.isDirectory() || !st.isReadable()) {
                        return "unreadable test classes root blocks scanner check: " + dir.getFileName();
                    }
                    testRoots.add(dir);
                }
            }
            if (testRoots.isEmpty()) {
                for (String entry : row.rawEntries()) {
                    String lower = entry.replace('\\', '/').toLowerCase(Locale.ROOT);
                    if (!entry.contains("Test") && !lower.substring(lower.lastIndexOf('/') + 1).contains("test")
                            && !lower.contains("/test/")) {
                        continue;
                    }
                    Path dir = Path.of(entry);
                    PathStat st = stat(dir);
                    if (st.isDirectory()) {
                        if (!st.isReadable()) {
                            return "unreadable test classes root blocks scanner check: " + dir.getFileName();
                        }
                        testRoots.add(dir);
                    }
                }
            }
            for (Path root : testRoots) {
                String rootBlock = scanTestRootForArchUnit(root);
                if (!rootBlock.isEmpty()) return rootBlock;
            }
            // 2. Check ALL runtime classpath entries (exploded directories AND any ZIP/JAR archive)
            for (String rawEntry : row.rawEntries()) {
                Path entryPath = resolveReal(rawEntry);
                PathStat st = stat(entryPath);
                if (!st.exists()) {
                    return "missing classpath entry blocks scanner check: " + entryPath.getFileName();
                }
                String lower = entryPath.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                // Only consider ordinary ArchUnit artifacts when the entire task positively
                // attested absence. Test bytecode, other scanners and unreadable inputs still veto.
                boolean dormant = archUnitAbsent && st.isRegularFile()
                        && entryPath.getFileName().toString()
                                .matches("archunit(?:-junit(?:4|5(?:-(?:api|engine(?:-api)?))?))?-[0-9.]+[.]jar");
                if (dormant) {
                    String block = dormantScannerEntryCache.computeIfAbsent(
                            entryPath, p -> scanEntryForScannerFramework(p, true));
                    if (!block.isEmpty()) return block;
                    continue;
                }
                if (lower.contains("archunit") || lower.contains("classgraph") || lower.contains("reflections-")) {
                    return "classpath scanner dependency present (" + entryPath.getFileName() + ")";
                }
                String marker = scannerEntryCache.computeIfAbsent(entryPath, ShadowAndScannerCache::scanEntryForScannerFramework);
                if (!marker.isEmpty()) {
                    return marker;
                }
            }
            return null;
        }

        private static String checkTestClassForArchUnit(Path classFile) {
            try {
                byte[] bytes = Files.readAllBytes(classFile);
                if (indexOf(bytes, ARCHUNIT_MARKER) >= 0) {
                    return "ArchUnit test class present in task";
                }
                return "";
            } catch (IOException | RuntimeException e) {
                return "unreadable test class file blocks scanner check";
            }
        }

        private static int indexOf(byte[] haystack, byte[] needle) {
            outer:
            for (int i = 0; i <= haystack.length - needle.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (haystack[i + j] != needle[j]) continue outer;
                }
                return i;
            }
            return -1;
        }

        private static String scanDirectoryForScannerFramework(Path entryPath, PathStat st) {
            if (!st.isReadable()) {
                return "unreadable classpath directory blocks scanner check: " + entryPath.getFileName();
            }
            for (String dirMarker : SCANNER_DIR_MARKERS) {
                if (Files.exists(entryPath.resolve(dirMarker))) {
                    return "classpath scanner package in directory " + entryPath.getFileName() + " (" + dirMarker + ")";
                }
            }
            for (String clsMarker : SCANNER_CLASS_MARKERS) {
                if (Files.exists(entryPath.resolve(clsMarker))) {
                    return "classpath scanner class in directory " + entryPath.getFileName() + " (" + clsMarker + ")";
                }
            }
            return "";
        }

        private static String scanZipForScannerFramework(ZipFile zip, Path entryPath, boolean dormant) {
            for (String dirMarker : SCANNER_DIR_MARKERS) {
                if (dormant && dirMarker.equals("com/tngtech/archunit")) continue;
                if (zip.getEntry(dirMarker + "/") != null) {
                    return "classpath scanner framework in " + entryPath.getFileName() + " (" + dirMarker + "/)";
                }
            }
            for (String clsMarker : SCANNER_CLASS_MARKERS) {
                if (dormant && clsMarker.startsWith("com/tngtech/archunit/")) continue;
                if (zip.getEntry(clsMarker) != null) {
                    return "classpath scanner framework in " + entryPath.getFileName() + " (" + clsMarker + ")";
                }
            }
            return "";
        }

        private static String scanEntryForScannerFramework(Path entryPath) {
            return scanEntryForScannerFramework(entryPath, false);
        }

        private static String scanEntryForScannerFramework(Path entryPath, boolean dormant) {
            if (Files.isDirectory(entryPath)) {
                return scanDirectoryForScannerFramework(entryPath, PathStat.of(entryPath));
            }
            if (!Files.isRegularFile(entryPath)) {
                return "unsupported classpath entry blocks scanner check: " + entryPath.getFileName();
            }
            try {
                if (!TaskEnvironments.looksLikeZip(entryPath)) {
                    return dormant ? "invalid ArchUnit archive" : "";
                }
            } catch (IOException e) {
                return "unreadable classpath archive blocks scanner check: " + entryPath.getFileName();
            }
            try (ZipFile zip = new ZipFile(entryPath.toFile())) {
                return scanZipForScannerFramework(zip, entryPath, dormant);
            } catch (IOException e) {
                return "unreadable classpath archive blocks scanner check: " + entryPath.getFileName();
            }
        }

        /**
         * Batched shadowing check across JDK, every source JAR's own manifest ({@code Class-Path},
         * {@code Multi-Release} versioned entries), and every other classpath entry of {@code row}.
         */
        String checkShadowingBatched(
                AxiomRunner.ModuleClasspath row,
                Map<String, String> changedClassToSourceRel,
                List<String> changedInternalNames) {
            // 1. Check JDK / platform classloader + boot prefixes
            ClassLoader platformCl = ClassLoader.getPlatformClassLoader();
            for (String cls : changedInternalNames) {
                for (String pfx : JDK_BOOT_PREFIXES) {
                    if (cls.startsWith(pfx)) {
                        return "added class in JDK/boot package: " + cls;
                    }
                }
                if (platformCl != null && platformCl.getResource(cls + ".class") != null) {
                    return "added class shadows platform/JDK class: " + cls;
                }
            }

            // Map source real path -> relPath so we check source JAR's own manifest & versioned entries
            // without false-matching the newly added root entry in the same source JAR!
            Map<Path, String> sourceRealToRel = new HashMap<>();
            for (String srcRel : new HashSet<>(changedClassToSourceRel.values())) {
                Path srcReal = curTaskEnv.relPathToRealPath().get(srcRel);
                if (srcReal != null) sourceRealToRel.put(srcReal, srcRel);
            }

            // 2. Check every runtime classpath entry of this task (batched per entry!)
            for (String rawEntry : row.rawEntries()) {
                Path entryReal = resolveReal(rawEntry);
                PathStat st = stat(entryReal);
                if (!st.exists()) {
                    return "unreadable/missing classpath entry blocks shadowing check: " + entryReal.getFileName();
                }

                String sourceRelIfSelf = sourceRealToRel.get(entryReal);
                if (sourceRelIfSelf != null) {
                    // ALWAYS inspect the source archive's own manifest (Class-Path!) and
                    // Multi-Release versioned entries before skipping its own newly added root entries!
                    ArchiveInfo selfInfo = inspectArchive(entryReal);
                    if (selfInfo.unreadable()) {
                        return "unreadable source archive: " + sourceRelIfSelf;
                    }
                    if (selfInfo.hasManifestClassPath()) {
                        return "manifest Class-Path attribute in " + sourceRelIfSelf + " blocks shadowing proof";
                    }
                    if (selfInfo.multiRelease()) {
                        for (String cls : changedInternalNames) {
                            if (selfInfo.versionedClasses().contains(cls)) {
                                return "multi-release shadowing in source archive " + sourceRelIfSelf + ": " + cls;
                            }
                        }
                    }
                    // Also check classes added in OTHER source JARs against this source JAR's root entries
                    List<String> fromOtherSources = null;
                    for (String cls : changedInternalNames) {
                        if (!sourceRelIfSelf.equals(changedClassToSourceRel.get(cls))) {
                            if (fromOtherSources == null) fromOtherSources = new ArrayList<>();
                            fromOtherSources.add(cls);
                        }
                    }
                    if (fromOtherSources != null) {
                        String hit = checkArchiveForClasses(entryReal, selfInfo, sourceRelIfSelf, fromOtherSources);
                        if (hit != null) return hit;
                    }
                    continue;
                }

                if (st.isDirectory()) {
                    if (!st.isReadable()) {
                        return "unreadable classpath directory blocks shadowing check: " + entryReal.getFileName();
                    }
                    String otherRel = curTaskEnv.realPathToRelPath().get(entryReal);
                    EntrySnapshot cachedInv = otherRel != null ? currentEntryCache.get(otherRel) : null;
                    if (cachedInv != null) {
                        for (String cls : changedInternalNames) {
                            if (cachedInv.classInventory().containsKey(cls)) {
                                return "shadowing: " + cls + " also exists in " + otherRel;
                            }
                        }
                    } else {
                        for (String cls : changedInternalNames) {
                            if (Files.exists(entryReal.resolve(cls + ".class"))) {
                                return "shadowing: " + cls + " also exists in directory "
                                        + (otherRel != null ? otherRel : entryReal.getFileName());
                            }
                        }
                    }
                    continue;
                }

                // Any archive (external JAR, other REPO_MOD_JAR, R.jar, REPO_FULL_CONTENT)
                String label = curTaskEnv.realPathToRelPath().getOrDefault(entryReal,
                        entryReal.getFileName() != null ? entryReal.getFileName().toString() : entryReal.toString());
                ArchiveInfo info = inspectArchive(entryReal);
                if (info.unreadable()) {
                    return "unreadable classpath archive blocks shadowing check: " + label;
                }
                if (info.hasManifestClassPath()) {
                    return "manifest Class-Path attribute in " + label + " blocks shadowing proof";
                }
                String hit = checkArchiveForClasses(entryReal, info, label, changedInternalNames);
                if (hit != null) return hit;
            }
            return null;
        }

        private String checkArchiveForClasses(Path archive, ArchiveInfo info, String label, List<String> candidates) {
            if (info.multiRelease()) {
                for (String cls : candidates) {
                    if (info.allMultiReleaseClasses().contains(cls)) {
                        return "multi-release shadowing: " + cls + " also exists in " + label;
                    }
                }
                return null;
            }
            String hit = info.findAnyClass(archive, candidates);
            if (hit != null) {
                if (hit.startsWith("ERR:")) {
                    return "unreadable archive during shadowing check: " + label;
                }
                return "shadowing: " + hit + " also exists in " + label;
            }
            return null;
        }

        private ArchiveInfo inspectArchive(Path archivePath) {
            return archiveCache.computeIfAbsent(archivePath, ArchiveInfo::load);
        }
    }

    private static final class ArchiveInfo {
        static final ArchiveInfo UNREADABLE = new ArchiveInfo(true, false, false, Set.of(), Set.of());
        private final boolean unreadable;
        private final boolean hasManifestClassPath;
        private final boolean multiRelease;
        private final Set<String> versionedClasses;
        private final Set<String> allMultiReleaseClasses;
        private final ConcurrentHashMap<String, Boolean> lookupCache = new ConcurrentHashMap<>();

        private ArchiveInfo(
                boolean unreadable,
                boolean hasManifestClassPath,
                boolean multiRelease,
                Set<String> versionedClasses,
                Set<String> allMultiReleaseClasses) {
            this.unreadable = unreadable;
            this.hasManifestClassPath = hasManifestClassPath;
            this.multiRelease = multiRelease;
            this.versionedClasses = versionedClasses;
            this.allMultiReleaseClasses = allMultiReleaseClasses;
        }

        boolean unreadable() { return unreadable; }
        boolean hasManifestClassPath() { return hasManifestClassPath; }
        boolean multiRelease() { return multiRelease; }
        Set<String> versionedClasses() { return versionedClasses; }
        Set<String> allMultiReleaseClasses() { return allMultiReleaseClasses; }

        static ArchiveInfo load(Path archive) {
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                return loadFromOpenZip(zip, List.of());
            } catch (IOException e) {
                return UNREADABLE;
            }
        }

        static ArchiveInfo loadFromOpenZip(ZipFile zip, List<String> probeClasses) {
            boolean hasCp = false;
            boolean mr = false;
            // Check META-INF/MANIFEST.MF case-insensitively (JDK JarFile accepts META-INF/manifest.mf!)
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String ename = e.getName();
                if (ename.length() == 20 && "META-INF/MANIFEST.MF".equalsIgnoreCase(ename)) {
                    try (InputStream in = zip.getInputStream(e)) {
                        Manifest mf = new Manifest(in);
                        Attributes main = mf.getMainAttributes();
                        String cp = main.getValue(Attributes.Name.CLASS_PATH);
                        if (cp != null && !cp.isBlank()) hasCp = true;
                        String mrVal = main.getValue("Multi-Release");
                        if ("true".equalsIgnoreCase(mrVal == null ? null : mrVal.trim())) mr = true;
                    } catch (IOException badMf) {
                        return UNREADABLE;
                    }
                }
            }
            if (!mr) {
                ArchiveInfo info = new ArchiveInfo(false, hasCp, false, Set.of(), Set.of());
                for (String cls : probeClasses) {
                    info.lookupCache.put(cls, zip.getEntry(cls + ".class") != null);
                }
                return info;
            }
            // Re-scan entries for Multi-Release JARs (rare) so we capture entries seen before MANIFEST.MF too
            Set<String> versioned = new HashSet<>();
            Set<String> allClasses = new HashSet<>();
            Enumeration<? extends ZipEntry> mrEn = zip.entries();
            while (mrEn.hasMoreElements()) {
                ZipEntry e = mrEn.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (!name.endsWith(".class")) continue;
                if (name.startsWith("META-INF/versions/")) {
                    int slash = name.indexOf('/', "META-INF/versions/".length());
                    if (slash > 0 && slash + 1 < name.length() - 6) {
                        String cls = name.substring(slash + 1, name.length() - 6);
                        versioned.add(cls);
                        allClasses.add(cls);
                    }
                } else {
                    allClasses.add(name.substring(0, name.length() - 6));
                }
            }
            return new ArchiveInfo(false, hasCp, true, versioned, allClasses);
        }

        /** Batches uncached class-entry probes into a single ZipFile open. */
        String findAnyClass(Path archive, List<String> internalNames) {
            List<String> uncached = null;
            for (String cls : internalNames) {
                Boolean hit = lookupCache.get(cls);
                if (Boolean.TRUE.equals(hit)) return cls;
                if (hit == null) {
                    if (uncached == null) uncached = new ArrayList<>();
                    uncached.add(cls);
                }
            }
            if (uncached == null) return null;
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                String firstHit = null;
                for (String cls : uncached) {
                    boolean exists = zip.getEntry(cls + ".class") != null;
                    lookupCache.put(cls, exists);
                    if (exists && firstHit == null) firstHit = cls;
                }
                return firstHit;
            } catch (IOException e) {
                return "ERR:" + e.getMessage();
            }
        }
    }

    // ---- Strict Tier-1 Kotlin Bytecode Qualification ----------------------------------------

    private record ClassQualification(boolean qualified, String kindLabel, String reason) {
        static ClassQualification ok(String kind) { return new ClassQualification(true, kind, null); }
        static ClassQualification fail(String reason) { return new ClassQualification(false, null, reason); }
    }

    private record ParsedClassShape(
            String internalName,
            int access,
            String superName,
            List<String> interfaces,
            String outerOwner,
            String outerMethodName,
            String outerMethodDesc,
            boolean hasKotlinMetadata,
            Integer kotlinMetadataKind,
            boolean hasDebugMetadata,
            boolean hasOtherClassAnnotations,
            int methodCount,
            Set<String> declaredMethods,
            boolean allFieldsPrivateConst,
            boolean hasUnsupportedFieldAnnotations) {}

    private static final class JarBytecodeInspector implements AutoCloseable {
        private final Path jarPath;
        private final Map<String, Set<String>> looseClassByteHashes;
        private ZipFile zip;
        private boolean openFailed;
        private final Map<String, ParsedClassShape> parsedCache = new HashMap<>();
        private final Map<String, ClassQualification> qualCache = new HashMap<>();

        JarBytecodeInspector(Path jarPath, Map<String, Set<String>> looseClassByteHashes) {
            this.jarPath = jarPath;
            this.looseClassByteHashes = looseClassByteHashes;
        }

        ClassQualification qualify(
                String internalName,
                Set<String> addedInJar,
                TreeMap<String, Integer> baselineInv,
                Set<String> semanticChangedAtoms) {
            ClassQualification cached = qualCache.get(internalName);
            if (cached != null) return cached;
            ClassQualification result = computeQualification(
                    internalName, addedInJar, baselineInv, semanticChangedAtoms, new HashSet<>(), 0);
            qualCache.put(internalName, result);
            return result;
        }

        private ClassQualification computeQualification(
                String internalName,
                Set<String> addedInJar,
                TreeMap<String, Integer> baselineInv,
                Set<String> semanticChangedAtoms,
                Set<String> visiting,
                int depth) {
            if (depth > MAX_ENCLOSING_DEPTH) {
                return ClassQualification.fail("enclosing chain exceeds max depth for " + internalName);
            }
            if (!visiting.add(internalName)) {
                return ClassQualification.fail("cyclic EnclosingMethod chain at " + internalName);
            }
            ParsedClassShape shape = parseFromJar(internalName);
            if (shape == null) {
                return ClassQualification.fail("unreadable or unverified bytecode for " + internalName);
            }
            if (!internalName.equals(shape.internalName())) {
                return ClassQualification.fail("internal name mismatch in JAR for " + internalName);
            }

            // Tier 1a: Private-only Kotlin file facade (e.g. CoreKt from `private const val`)
            if (isPrivateOnlyKotlinFileFacade(shape)) {
                return ClassQualification.ok("private-only Kotlin file facade");
            }

            // Tier 1b: Enclosed Kotlin coroutine / lambda class (e.g. Core$job$1, nested Core$job$1$1)
            if (isKotlinEnclosedLambdaShape(shape)) {
                String owner = shape.outerOwner();
                String mName = shape.outerMethodName();
                String mDesc = shape.outerMethodDesc();
                if (owner == null || mName == null || mDesc == null) {
                    return ClassQualification.fail("missing EnclosingMethod on " + internalName);
                }
                ParsedClassShape ownerShape = parseFromJar(owner);
                if (ownerShape == null || !owner.equals(ownerShape.internalName())) {
                    return ClassQualification.fail("enclosing owner " + owner + " missing in same JAR for " + internalName);
                }
                String methodSig = mName + mDesc;
                if (!ownerShape.declaredMethods().contains(methodSig)) {
                    return ClassQualification.fail("enclosing method " + owner + "#" + methodSig + " missing for " + internalName);
                }
                if (addedInJar.contains(owner)) {
                    ClassQualification parentQ = computeQualification(
                            owner, addedInJar, baselineInv, semanticChangedAtoms, visiting, depth + 1);
                    if (!parentQ.qualified()) {
                        return parentQ;
                    }
                    return ClassQualification.ok("enclosed Kotlin coroutine/lambda");
                }
                if (!baselineInv.containsKey(owner)) {
                    return ClassQualification.fail("enclosing owner " + owner + " absent from baseline inventory");
                }
                boolean ownerChanged = semanticChangedAtoms.contains("H:" + owner)
                        || semanticChangedAtoms.contains("M:" + owner + "#" + methodSig);
                if (!ownerChanged) {
                    return ClassQualification.fail(
                            "enclosing owner " + owner + "#" + methodSig + " did not change in semantic atoms");
                }
                return ClassQualification.ok("enclosed Kotlin coroutine/lambda");
            }

            return ClassQualification.fail("non-narrowable added class " + internalName);
        }

        private static boolean isPrivateOnlyKotlinFileFacade(ParsedClassShape s) {
            int forbidden = Opcodes.ACC_INTERFACE | Opcodes.ACC_ANNOTATION | Opcodes.ACC_ENUM
                    | Opcodes.ACC_MODULE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNTHETIC;
            if ((s.access() & forbidden) != 0) return false;
            if (!"java/lang/Object".equals(s.superName())) return false;
            if (!s.interfaces().isEmpty()) return false;
            if (!s.hasKotlinMetadata() || s.kotlinMetadataKind() == null || s.kotlinMetadataKind() != 2) return false;
            if (s.hasDebugMetadata() || s.hasOtherClassAnnotations()) return false;
            if (s.methodCount() != 0) return false;
            return s.allFieldsPrivateConst() && !s.hasUnsupportedFieldAnnotations();
        }

        private static boolean isKotlinEnclosedLambdaShape(ParsedClassShape s) {
            int forbidden = Opcodes.ACC_INTERFACE | Opcodes.ACC_ANNOTATION | Opcodes.ACC_ENUM
                    | Opcodes.ACC_MODULE | Opcodes.ACC_ABSTRACT;
            if ((s.access() & forbidden) != 0) return false;
            if (s.hasOtherClassAnnotations()) return false;
            // Require explicit Kotlin @Metadata(k = 3) so arbitrary Java subclasses of Kotlin Lambda are rejected!
            if (!s.hasKotlinMetadata() || s.kotlinMetadataKind() == null || s.kotlinMetadataKind() != 3) {
                return false;
            }
            if (s.superName() == null) return false;
            // Superclass-specific exact interface requirements:
            if ("kotlin/coroutines/jvm/internal/ContinuationImpl".equals(s.superName())) {
                if (!s.interfaces().isEmpty()) return false;
            } else if ("kotlin/coroutines/jvm/internal/SuspendLambda".equals(s.superName())
                    || "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda".equals(s.superName())) {
                if (s.interfaces().size() != 1 || !isAllowedKotlinFunctionInterface(s.interfaces().get(0), 1)) {
                    return false;
                }
            } else if ("kotlin/jvm/internal/Lambda".equals(s.superName())) {
                if (s.interfaces().size() != 1 || !isAllowedKotlinFunctionInterface(s.interfaces().get(0), 0)) {
                    return false;
                }
            } else {
                return false;
            }
            return s.outerOwner() != null && s.outerMethodName() != null && s.outerMethodDesc() != null;
        }

        private static boolean isAllowedKotlinFunctionInterface(String iface, int minArity) {
            if ("kotlin/jvm/functions/FunctionN".equals(iface)) return true;
            if (!iface.startsWith("kotlin/jvm/functions/Function")) return false;
            String num = iface.substring("kotlin/jvm/functions/Function".length());
            if (num.isEmpty()) return false;
            try {
                int arity = Integer.parseInt(num);
                return arity >= minArity && arity <= 22 && num.equals(Integer.toString(arity));
            } catch (NumberFormatException e) {
                return false;
            }
        }

        private ParsedClassShape parseFromJar(String internalName) {
            if (parsedCache.containsKey(internalName)) return parsedCache.get(internalName);
            if (openFailed) return null;
            try {
                if (zip == null) zip = new ZipFile(jarPath.toFile());
                ZipEntry entry = zip.getEntry(internalName + ".class");
                if (entry == null) {
                    parsedCache.put(internalName, null);
                    return null;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                Set<String> loose = looseClassByteHashes == null ? null : looseClassByteHashes.get(internalName);
                if (loose == null || loose.size() != 1 || !loose.contains(sha256Hex16(bytes))) {
                    parsedCache.put(internalName, null);
                    return null;
                }
                ParsedClassShape shape = parseClassShape(bytes);
                parsedCache.put(internalName, shape);
                return shape;
            } catch (IOException | RuntimeException e) {
                if (zip == null) openFailed = true;
                parsedCache.put(internalName, null);
                return null;
            }
        }

        private static ParsedClassShape parseClassShape(byte[] bytecode) {
            ClassReader cr = new ClassReader(bytecode);
            String[] clsName = new String[1];
            int[] clsAccess = new int[1];
            String[] superName = new String[1];
            List<String> ifaces = new ArrayList<>();
            String[] outer = new String[3];
            boolean[] hasMeta = new boolean[1];
            Integer[] metaK = new Integer[1];
            boolean[] hasDebugMeta = new boolean[1];
            boolean[] hasOtherClassAnn = new boolean[1];
            int[] methodCount = new int[1];
            Set<String> declaredMethods = new HashSet<>();
            boolean[] allFieldsPrivateConst = {true};
            boolean[] hasUnsupportedFieldAnn = new boolean[1];

            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String sig, String sup, String[] interfaces) {
                    clsName[0] = name;
                    clsAccess[0] = access;
                    superName[0] = sup;
                    if (interfaces != null) Collections.addAll(ifaces, interfaces);
                }

                @Override
                public void visitOuterClass(String owner, String name, String desc) {
                    outer[0] = owner;
                    outer[1] = name;
                    outer[2] = desc;
                }

                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    if ("Lkotlin/Metadata;".equals(descriptor) && visible) {
                        hasMeta[0] = true;
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String name, Object value) {
                                if ("k".equals(name) && value instanceof Integer ki) {
                                    metaK[0] = ki;
                                }
                            }
                        };
                    }
                    if ("Lkotlin/coroutines/jvm/internal/DebugMetadata;".equals(descriptor) && visible) {
                        hasDebugMeta[0] = true;
                        return null;
                    }
                    hasOtherClassAnn[0] = true;
                    return null;
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(
                        int typeRef, TypePath typePath, String descriptor, boolean visible) {
                    hasOtherClassAnn[0] = true;
                    return null;
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor, String sig, Object value) {
                    int req = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;
                    if ((access & req) != req || (access & Opcodes.ACC_SYNTHETIC) != 0 || value == null) {
                        allFieldsPrivateConst[0] = false;
                    }
                    return new FieldVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                            if (visible || !ALLOWED_FACADE_FIELD_INVISIBLE_ANNS.contains(desc)) {
                                hasUnsupportedFieldAnn[0] = true;
                            }
                            return null;
                        }

                        @Override
                        public AnnotationVisitor visitTypeAnnotation(
                                int typeRef, TypePath typePath, String desc, boolean visible) {
                            hasUnsupportedFieldAnn[0] = true;
                            return null;
                        }
                    };
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    methodCount[0]++;
                    declaredMethods.add(name + desc);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

            return new ParsedClassShape(
                    clsName[0], clsAccess[0], superName[0], ifaces,
                    outer[0], outer[1], outer[2],
                    hasMeta[0], metaK[0], hasDebugMeta[0], hasOtherClassAnn[0],
                    methodCount[0], declaredMethods,
                    allFieldsPrivateConst[0], hasUnsupportedFieldAnn[0]);
        }

        @Override
        public void close() {
            if (zip != null) {
                try { zip.close(); } catch (IOException ignored) {}
                zip = null;
            }
        }
    }

    // ---- Formatting & Portable Label Helpers ------------------------------------------------

    static String portableExternalLabel(Path realPath) {
        String norm = realPath.toString().replace('\\', '/');
        int tfIdx = norm.indexOf("/transformed/");
        if (tfIdx >= 0) {
            String rest = norm.substring(tfIdx + "/transformed/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                String transformName = rest.substring(0, slash);
                String fileName = realPath.getFileName() != null ? realPath.getFileName().toString() : "entry";
                return transformName + "/" + fileName;
            }
        }
        Path fn = realPath.getFileName();
        return fn != null ? fn.toString() : "external";
    }

    /** Formats a bounded sample of class names, e.g. {@code demo/CoreKt, demo/Foo (+3 more)}. */
    public static String sampleClasses(List<String> classes, int max) {
        if (classes == null || classes.isEmpty()) return "";
        if (classes.size() <= max) return String.join(", ", classes);
        return String.join(", ", classes.subList(0, max)) + " (+" + (classes.size() - max) + " more)";
    }

    /** Formats one {@link EntryChange} for verbose CLI output. */
    public static String formatEntryChange(EntryChange c) {
        if (c.category() == ChangeCategory.JAR_INVENTORY || c.category() == ChangeCategory.CLASSES_DIR_INVENTORY) {
            if (c.detail() != null) {
                return c.category() + " " + c.entryLabel() + " (" + c.detail() + ")";
            }
            List<String> parts = new ArrayList<>();
            if (!c.addedClasses().isEmpty()) {
                parts.add("+" + c.addedClasses().size() + " added: " + sampleClasses(c.addedClasses(), 5));
            }
            if (!c.removedClasses().isEmpty()) {
                parts.add("-" + c.removedClasses().size() + " removed: " + sampleClasses(c.removedClasses(), 5));
            }
            if (!c.multiplicityChangedClasses().isEmpty()) {
                parts.add("~" + c.multiplicityChangedClasses().size() + " multiplicity: "
                        + sampleClasses(c.multiplicityChangedClasses(), 5));
            }
            return c.category() + " " + c.entryLabel() + " (" + String.join("; ", parts) + ")";
        }
        return c.category() + " " + c.entryLabel() + (c.detail() != null ? " (" + c.detail() + ")" : "");
    }

    // ---- Low-level compression & binary framing helpers -------------------------------------

    private static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        byte[] buf = new byte[4096];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            if (n > 0) out.write(buf, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static byte[] inflate(byte[] compressed, int expectedLen) throws IOException, DataFormatException {
        if (expectedLen < 0 || expectedLen > MAX_DECODED_META_BYTES) {
            throw new IOException("declared length exceeds budget: " + expectedLen);
        }
        Inflater inflater = new Inflater(true);
        inflater.setInput(compressed);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(Math.max(64, expectedLen), 256 * 1024));
        byte[] buf = new byte[4096];
        int total = 0;
        try {
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IOException("truncated deflate stream");
                    }
                } else {
                    total += n;
                    if (total > expectedLen || total > MAX_DECODED_META_BYTES) {
                        throw new IOException("inflated stream exceeded declared length");
                    }
                    out.write(buf, 0, n);
                }
            }
            if (inflater.getRemaining() != 0) {
                throw new IOException("trailing compressed bytes (" + inflater.getRemaining() + ")");
            }
        } finally {
            inflater.end();
        }
        return out.toByteArray();
    }

    private static void writeVarInt(DataOutputStream dos, int v) throws IOException {
        int val = v;
        while ((val & ~0x7F) != 0) {
            dos.writeByte((val & 0x7F) | 0x80);
            val >>>= 7;
        }
        dos.writeByte(val);
    }

    private static int readVarInt(DataInputStream dis) throws IOException {
        int shift = 0;
        int result = 0;
        while (shift < 35) {
            int b = dis.readUnsignedByte();
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
        throw new IOException("varint overflow");
    }

    private static void writeString(DataOutputStream dos, String s) throws IOException {
        byte[] utf = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        writeVarInt(dos, utf.length);
        dos.write(utf);
    }

    private static String readString(DataInputStream dis) throws IOException {
        int len = readVarInt(dis);
        if (len < 0 || len > 1_000_000) throw new IOException("invalid string length " + len);
        byte[] buf = dis.readNBytes(len);
        if (buf.length != len) throw new IOException("truncated string");
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static int commonPrefixLen(String a, String b) {
        int max = Math.min(a.length(), b.length());
        int i = 0;
        while (i < max && a.charAt(i) == b.charAt(i)) i++;
        return i;
    }

    private static String sha256Hex16(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xF, 16))
                        .append(Character.forDigit(d[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
