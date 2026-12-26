package dev.axiom.hash;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Computes canonical, semantic SHA-256 (128-bit hex) atom hashes from compiled JVM {@code .class}
 * files and Android/Compose XML resource files.
 *
 * <p>Strips non-semantic compiler noise ({@code LineNumberTable}, {@code LocalVariableTable},
 * constant-pool slot numbering, timestamps) while preserving:
 * <ul>
 *   <li>{@code M:<fqcn>#<name><desc>} — normalized bytecode instructions, control flow, try/catch, annotations</li>
 *   <li>{@code H:<fqcn>} — superclass, interfaces, class modifiers, and sorted method signature vtable</li>
 *   <li>{@code F:<fqcn>#<name>} — field descriptor, modifiers, constant initial value</li>
 *   <li>{@code R:compose:<key>} — exact per-key XML resource value across locales</li>
 * </ul>
 */
public final class AxiomCanonicalHasher {

    private static final java.util.Set<String> XML_RESOURCE_TAGS = java.util.Set.of(
            "string", "plurals", "string-array", "integer-array", "array",
            "bool", "integer", "color", "dimen", "fraction", "style",
            "attr", "declare-styleable", "id");

    private static final ThreadLocal<DocumentBuilder> XML_BUILDER = ThreadLocal.withInitial(() -> {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            try {
                dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignored) {
            }
            DocumentBuilder db = dbf.newDocumentBuilder();
            db.setErrorHandler(new org.xml.sax.ErrorHandler() {
                @Override public void warning(org.xml.sax.SAXParseException e) {}
                @Override public void error(org.xml.sax.SAXParseException e) {}
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                    throw e;
                }
            });
            return db;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize XML DocumentBuilder", e);
        }
    });

    private AxiomCanonicalHasher() {}

    /**
     * Scans a repository (single-project or multi-composite) for compiled {@code .class} files
     * and Android/Compose XML resource files under {@code values} directories.
     */
    public static Map<String, String> hashRepository(Path repoRoot) throws IOException {
        return hashRepository(repoRoot, null);
    }

    /**
     * Scans a repository (single-project or multi-composite) for compiled {@code .class} files
     * and Android/Compose XML resource files under {@code values} directories.
     *
     * @param targetFilter optional KMP/Android target substring (e.g. {@code "android"}, {@code "desktop"})
     *                     to avoid hashing unrelated KMP targets when targeting a specific test runtime.
     */
    public static Map<String, String> hashRepository(Path repoRoot, String targetFilter) throws IOException {
        return hashRepositoryInternal(repoRoot, targetFilter, false, null, false).atoms();
    }

    /**
     * @param serviceFiles every {@code META-INF/services/*} file in the repository, sources and
     *     build outputs alike (see {@code DynamicAtoms}, {@code SVC:} atoms)
     * @param sourceFiles the files outside build directories that the same walk saw, so that
     *     {@code DynamicAtoms} need not walk the repository a second time; null when not known
     */
    public record HashStats(
            int classFileCount,
            int xmlResourceCount,
            int manifestAndAssetCount,
            Map<String, String> atoms,
            List<Path> serviceFiles,
            DynamicAtoms.SourceFiles sourceFiles,
            Enclosures enclosures,
            Map<String, java.util.Set<String>> looseClassByteHashes,
            Map<String, String> looseFileByteHashes,
            Map<String, List<String>> looseClassPaths,
            long classFileBytes) {

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles,
                DynamicAtoms.SourceFiles sourceFiles,
                Enclosures enclosures,
                Map<String, java.util.Set<String>> looseClassByteHashes,
                Map<String, String> looseFileByteHashes,
                Map<String, List<String>> looseClassPaths) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles,
                    sourceFiles, enclosures, looseClassByteHashes, looseFileByteHashes, looseClassPaths, 0L);
        }

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles, null, null, Map.of(), Map.of(), Map.of(), 0L);
        }

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles,
                DynamicAtoms.SourceFiles sourceFiles) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles, sourceFiles, null, Map.of(), Map.of(), Map.of(), 0L);
        }

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles,
                DynamicAtoms.SourceFiles sourceFiles,
                Enclosures enclosures) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles, sourceFiles, enclosures, Map.of(), Map.of(), Map.of(), 0L);
        }

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles,
                DynamicAtoms.SourceFiles sourceFiles,
                Enclosures enclosures,
                Map<String, java.util.Set<String>> looseClassByteHashes) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles, sourceFiles, enclosures, looseClassByteHashes, Map.of(), Map.of(), 0L);
        }

        public HashStats(
                int classFileCount,
                int xmlResourceCount,
                int manifestAndAssetCount,
                Map<String, String> atoms,
                List<Path> serviceFiles,
                DynamicAtoms.SourceFiles sourceFiles,
                Enclosures enclosures,
                Map<String, java.util.Set<String>> looseClassByteHashes,
                Map<String, String> looseFileByteHashes) {
            this(classFileCount, xmlResourceCount, manifestAndAssetCount, atoms, serviceFiles, sourceFiles, enclosures, looseClassByteHashes, looseFileByteHashes, Map.of(), 0L);
        }
    }

    /**
     * Code a method creates without running it: the lambdas and local and anonymous classes it
     * defines (Kotlin lambdas and coroutine bodies, {@code object :} expressions; the class file's
     * {@code EnclosingMethod}), and the methods it makes references to ({@code invokedynamic}
     * method handles: Java and Kotlin lambdas, {@code Foo::bar}). When that code runs depends on
     * scheduling: a coroutine resumed after the test ended, a polling loop that happened to be
     * satisfied at once. A test that ran the method depends on it all the same.
     */
    public static final class Enclosures {
        /** By {@code M:} atom of the creating method: {@code C:<class>} and {@code M:} atoms. */
        private final Map<String, List<String>> created = new HashMap<>();
        /** The {@code H:} and {@code M:} atoms of each class some method creates. */
        private final Map<String, List<String>> classAtoms = new HashMap<>();

        Enclosures(AtomList[] files, Map<String, String> atoms) {
            for (AtomList file : files) {
                for (int i = 0; i + 1 < file.enclosedSize; i += 2) {
                    created.computeIfAbsent(file.enclosed[i], k -> new ArrayList<>(2)).add(file.enclosed[i + 1]);
                }
            }
            for (List<String> targets : created.values()) {
                for (String t : targets) {
                    if (t.startsWith("C:") && !classAtoms.containsKey(t)) {
                        String cls = t.substring(2);
                        List<String> of = new ArrayList<>();
                        if (atoms.containsKey("H:" + cls)) of.add("H:" + cls);
                        if (atoms instanceof java.util.NavigableMap<String, String> sorted) {
                            of.addAll(sorted.subMap("M:" + cls + "#", true, "M:" + cls + "#\uffff", true).keySet());
                        } else {
                            for (String k : atoms.keySet()) {
                                if (k.startsWith("M:" + cls + "#")) of.add(k);
                            }
                        }
                        classAtoms.put(t, of);
                    }
                }
            }
        }

        public boolean isEmpty() {
            return created.isEmpty();
        }

        /**
         * {@code atoms} with, for every method in it, the code that method creates, transitively.
         * Only atoms the repository has are added: library code is not hashed.
         */
        public java.util.TreeSet<String> expand(java.util.Collection<String> atoms, Map<String, String> hashed) {
            java.util.TreeSet<String> out = new java.util.TreeSet<>(atoms);
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
            for (String a : atoms) {
                if (a.startsWith("M:") && created.containsKey(a)) queue.add(a);
            }
            while (!queue.isEmpty()) {
                List<String> targets = created.get(queue.poll());
                if (targets == null) continue;
                for (String t : targets) {
                    List<String> add = t.startsWith("C:") ? classAtoms.getOrDefault(t, List.of()) : List.of(t);
                    for (String a : add) {
                        if (!hashed.containsKey(a) || !out.add(a)) continue;
                        if (a.startsWith("M:") && created.containsKey(a)) queue.add(a);
                    }
                }
            }
            return out;
        }
    }

    public static HashStats hashRepositoryWithStats(Path repoRoot, String targetFilter) throws IOException {
        return hashRepositoryInternal(repoRoot, targetFilter, true, null, true);
    }

    /**
     * Hashes the repository with manifest awareness: when {@code manifestCoveredClassDirs} is
     * non-null (a test manifest was provided), off-classpath JaCoCo-instrumented class copies that
     * duplicate an uninstrumented class file are ignored rather than polluting canonical atoms or
     * loose-class verification. Any runtime that actually loads instrumented bytecode is still
     * tracked via its manifest entry ({@code REPO_FULL_CONTENT} or {@code CBYTES}).
     */
    public static HashStats hashRepositoryWithStats(
            Path repoRoot, String targetFilter, java.util.Set<String> manifestCoveredClassDirs) throws IOException {
        return hashRepositoryInternal(repoRoot, targetFilter, true, manifestCoveredClassDirs, true);
    }

    /**
     * Starts {@link #hashRepositoryWithStats} on threads of its own, for a caller that has other
     * work to do meanwhile (loading the golden store). As many threads hash as when the caller
     * hashes itself. Closing abandons a hash that is still running.
     */
    public static PendingHash startHashingRepository(Path repoRoot, String targetFilter) {
        return new PendingHash(repoRoot, targetFilter, null, true);
    }

    public static PendingHash startHashingRepository(
            Path repoRoot, String targetFilter, java.util.Set<String> manifestCoveredClassDirs) {
        return new PendingHash(repoRoot, targetFilter, manifestCoveredClassDirs, true);
    }

    public static PendingHash startHashingRepository(
            Path repoRoot,
            String targetFilter,
            java.util.Set<String> manifestCoveredClassDirs,
            boolean needEnclosures) {
        return new PendingHash(repoRoot, targetFilter, manifestCoveredClassDirs, needEnclosures);
    }

    /** A repository hash in progress; see {@link #startHashingRepository}. */
    public static final class PendingHash implements AutoCloseable {
        // The common pool plus the calling thread is what a parallel stream started by the caller uses
        private final ForkJoinPool pool = new ForkJoinPool(ForkJoinPool.getCommonPoolParallelism() + 1);
        private final ForkJoinTask<?> task;
        private volatile HashStats stats;
        private volatile Throwable failure;
        private volatile long elapsedNanos;

        private PendingHash(
                Path repoRoot,
                String targetFilter,
                java.util.Set<String> manifestCoveredClassDirs,
                boolean needEnclosures) {
            task = pool.submit(() -> {
                long t0 = System.nanoTime();
                try {
                    stats = hashRepositoryInternal(repoRoot, targetFilter, true, manifestCoveredClassDirs, needEnclosures);
                } catch (Throwable t) {
                    failure = t;
                } finally {
                    elapsedNanos = System.nanoTime() - t0;
                }
            });
        }

        /** Wall time spent hashing the repository on the background pool, in nanoseconds. */
        public long elapsedNanos() {
            return elapsedNanos;
        }

        /** Waits for the hash; fails exactly as {@link #hashRepositoryWithStats} would have. */
        public HashStats await() throws IOException {
            task.join();
            Throwable t = failure;
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            if (t instanceof Error) throw (Error) t;
            if (t != null) throw new IllegalStateException(t);
            return stats;
        }

        @Override
        public void close() {
            pool.shutdownNow();
        }
    }

    /**
     * Returns whether a {@code /}-normalized path under {@code /build/} belongs to a derived,
     * packaged, transformed, or coverage-instrumented intermediate directory rather than a
     * canonical compiled class output directory.
     */
    static boolean isExcludedBuildClassPath(String normPath) {
        return normPath.contains("/transforms/")
                || normPath.contains("/.transforms/")
                || normPath.contains("/intermediates/dex")
                || normPath.contains("/intermediates/runtime_library_classes")
                || normPath.contains("/intermediates/runtime_app_classes")
                || normPath.contains("/intermediates/merged_")
                || normPath.contains("/intermediates/asm_instrumented")
                || normPath.contains("/intermediates/jacoco_instrumented")
                || normPath.contains("/intermediates/jacoco/");
    }

    /**
     * Whether {@code dir} holds the build outputs of a Maven module: a {@code target} directory beside a
     * {@code pom.xml}. Any other directory of that name can be source, and so is one in a project that is test
     * data ({@code src/test/resources/sample/pom.xml}).
     *
     * @param root the repository: where it was checked out ({@code /home/ci/src/test/shop}) does not matter
     */
    static boolean isMavenOutputDir(Path root, Path dir) {
        if (!dir.endsWith("target") || !Files.isRegularFile(dir.resolveSibling("pom.xml"))) return false;
        String path = "/" + (dir.startsWith(root) ? root.relativize(dir) : dir).toString().replace('\\', '/');
        return !path.contains("/src/test/") && !MAVEN_TEST_DATA.matcher(path).find();
    }

    private static final Pattern MAVEN_TEST_DATA = Pattern.compile("/src/[^/]+/resources/");

    /** The two directories that Maven compiles into, below {@link #isMavenOutputDir}. */
    static boolean isMavenClassesDir(Path root, Path dir) {
        return (dir.endsWith("target/classes") || dir.endsWith("target/test-classes"))
                && isMavenOutputDir(root, dir.getParent());
    }

    // ---- Repository walk --------------------------------------------------------------------

    /**
     * One walk of the repository, directories in parallel. It visits exactly the files a
     * {@code Files.walkFileTree} that does not follow links visits; the order of the visits is
     * undefined, so every list it fills is sorted before use. Class files are hashed by the same
     * pool as soon as their directory has been listed: opening files and listing directories then
     * overlap instead of following each other.
     */
    private static final class RepoWalk {
        /** Class files hashed by one task: small enough for a large directory to spread over all threads. */
        private static final int HASH_BATCH = 32;

        final String targetFilter;
        final boolean withStats;
        final boolean needEnclosures;
        /** Set before the walk starts its tasks. */
        private int rootLength;
        final ConcurrentLinkedQueue<AtomList> classFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Path> xmlResourceFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Path> manifestFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Path> rawAssetFiles = new ConcurrentLinkedQueue<>();
        /** Drawables, fonts and {@code files/} of Compose resources: one atom per key or path. */
        final ConcurrentLinkedQueue<Path> composeFiles = new ConcurrentLinkedQueue<>();
        /** What an installed app holds besides code and Compose resources ({@code ENV:android}). */
        final ConcurrentLinkedQueue<Path> packagedFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Path> serviceFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Path> sourceFiles = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Map.Entry<Path, IOException>> failures = new ConcurrentLinkedQueue<>();

        RepoWalk(String targetFilter, boolean withStats, boolean needEnclosures) {
            this.targetFilter = targetFilter;
            this.withStats = withStats;
            this.needEnclosures = needEnclosures;
        }

        /** @return whether {@code root} was walked as a directory, that is whether {@link #sourceFiles} is complete */
        boolean walk(Path root) throws IOException {
            BasicFileAttributes attrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            boolean walkedAsDirectory = false;
            if (!attrs.isDirectory()) {
                if (visitFile(root, true, false)) {
                    classFiles.add(hashClassFile(root, needEnclosures));
                }
            } else if (!isSkippedDir(root)) {
                // A trailing separator (only "/" has one) belongs to the path below
                String rootPath = root.toString();
                rootLength = rootPath.length() - (rootPath.endsWith(root.getFileSystem().getSeparator()) ? 1 : 0);
                new DirTask(root, root, false, false).invoke();
                walkedAsDirectory = true;
            }
            if (!failures.isEmpty()) {
                // A serial walk stops at the first entry it cannot read. Fail in the same way, and
                // always with the same entry.
                throw Collections.min(failures, Map.Entry.comparingByKey()).getValue();
            }
            return walkedAsDirectory;
        }

        static boolean isSkippedDir(Path dir) {
            String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
            return name.equals(".git") || name.equals(".gradle") || name.equals(".idea")
                    || name.equals("node_modules") || name.equals(".kotlin");
        }

        /**
         * @param underBuildDir whether {@code file} is in a build output directory below the root
         * @param underMavenClasses whether it is in one that Maven compiles into
         * @return whether {@code file} is a class file to hash
         */
        boolean visitFile(Path file, boolean underBuildDir, boolean underMavenClasses) {
            if (withStats && !underBuildDir) {
                sourceFiles.add(file);
            }
            String pathStr = file.toString().replace('\\', '/');
            // Below the root only: the checkout itself can be in a directory called build
            boolean inBuild = pathStr.indexOf("/build/", rootLength) >= 0;
            if (withStats && pathStr.contains("/META-INF/services/")) {
                serviceFiles.add(file);
            }
            if (underMavenClasses) return pathStr.endsWith(".class");
            if (!inBuild) {
                if (pathStr.contains("/composeResources/")) {
                    if (!pathStr.contains("/composeResources/values")) composeFiles.add(file);
                } else if (pathStr.endsWith("/AndroidManifest.xml") || pathStr.contains("/res/")
                        || pathStr.contains("/assets/") || pathStr.contains("/jniLibs/")
                        || pathStr.contains("/META-INF/services/")) {
                    packagedFiles.add(file);
                }
            }
            if (pathStr.endsWith(".class") && pathStr.contains("/build/")) {
                if (!isExcludedBuildClassPath(pathStr)) {
                    if (targetFilter == null || targetFilter.isBlank() || matchesTarget(pathStr, targetFilter)) {
                        return true;
                    }
                }
            } else if (pathStr.endsWith(".xml")
                    && (pathStr.contains("/composeResources/values") || pathStr.contains("/res/values"))
                    && !inBuild) {
                xmlResourceFiles.add(file);
            } else if (pathStr.endsWith(".xml")
                    && pathStr.contains("/build/generated/res/resValues/")
                    && pathStr.contains("/values")
                    && (targetFilter == null || targetFilter.isBlank() || matchesTarget(pathStr, targetFilter))) {
                xmlResourceFiles.add(file);
            } else if (pathStr.endsWith("/AndroidManifest.xml") && !inBuild) {
                manifestFiles.add(file);
            } else if (!inBuild
                    && (pathStr.contains("/res/raw/")
                            || pathStr.contains("/assets/")
                            || pathStr.contains("/composeResources/files/"))) {
                rawAssetFiles.add(file);
            }
            return false;
        }

        private final class HashTask extends RecursiveAction {
            private final List<Path> files;

            HashTask(List<Path> files) {
                this.files = files;
            }

            @Override
            protected void compute() {
                for (Path file : files) {
                    classFiles.add(hashClassFile(file, needEnclosures));
                }
            }
        }

        private final class DirTask extends RecursiveAction {
            private final Path root;
            private final Path dir;
            private final boolean underBuildDir;
            private final boolean underMavenClasses;

            DirTask(Path root, Path dir, boolean underBuildDir, boolean underMavenClasses) {
                this.root = root;
                this.dir = dir;
                this.underBuildDir = underBuildDir;
                this.underMavenClasses = underMavenClasses;
            }

            @Override
            protected void compute() {
                List<RecursiveAction> tasks = new ArrayList<>();
                List<Path> toHash = new ArrayList<>();
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
                    for (Path entry : entries) {
                        BasicFileAttributes attrs;
                        try {
                            attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        } catch (IOException e) {
                            failures.add(Map.entry(entry, e));
                            continue;
                        }
                        if (!attrs.isDirectory()) {
                            if (visitFile(entry, underBuildDir, underMavenClasses)) {
                                toHash.add(entry);
                            }
                        } else if (!isSkippedDir(entry)) {
                            tasks.add(new DirTask(root, entry,
                                    underBuildDir || "build".equals(entry.getFileName().toString()) || isMavenOutputDir(root, entry),
                                    underMavenClasses || isMavenClassesDir(root, entry)));
                        }
                    }
                } catch (DirectoryIteratorException e) {
                    failures.add(Map.entry(dir, e.getCause()));
                } catch (IOException e) {
                    failures.add(Map.entry(dir, e));
                }
                for (int from = 0; from < toHash.size(); from += HASH_BATCH) {
                    tasks.add(new HashTask(toHash.subList(from, Math.min(from + HASH_BATCH, toHash.size()))));
                }
                // The directory is closed by now: open handles do not pile up along the depth of the tree
                invokeAll(tasks);
            }
        }
    }

    private static List<Path> sorted(ConcurrentLinkedQueue<Path> files) {
        Path[] array = files.toArray(new Path[0]);
        Arrays.parallelSort(array);
        return new ArrayList<>(Arrays.asList(array));
    }

    // ---- Atoms of all class files, merged ---------------------------------------------------

    /** One atom as a class file produced it. */
    private static final class AtomEntry implements Map.Entry<String, String> {
        final String key;
        final String hash;
        final AtomList file;
        /** Position among the sorted atoms of the file. */
        int index;

        AtomEntry(String key, String hash, AtomList file) {
            this.key = key;
            this.hash = hash;
            this.file = file;
        }

        @Override
        public String getKey() {
            return key;
        }

        @Override
        public String getValue() {
            return hash;
        }

        @Override
        public String setValue(String value) {
            throw new UnsupportedOperationException();
        }
    }

    private static final Comparator<AtomEntry> BY_KEY = (a, b) -> a.key.compareTo(b.key);

    /** Atoms with the same key: by file, in the order of the paths, then in the order the file yielded them. */
    private static final Comparator<AtomEntry> BY_KEY_THEN_ORIGIN = (a, b) -> {
        int c = a.key.compareTo(b.key);
        if (c != 0) return c;
        return a.file != b.file ? a.file.file.compareTo(b.file.file) : Integer.compare(a.index, b.index);
    };

    /** The atoms of one class file. */
    private static final class AtomList implements BiConsumer<String, String> {
        final Path file;
        AtomEntry[] entries = new AtomEntry[16];
        int size;
        /** Of the class the {@code H:} atom is for; null when the file has none (not a readable class file). */
        String className;
        /** SHA-256 (128-bit hex) of the raw loose {@code .class} file bytes, for proving jar-entry equivalence. */
        String rawByteHash;
        /** Raw byte size of the loose {@code .class} file. */
        int rawByteLength;
        /** True when ASM observed synthetic JaCoCo instrumentation markers ({@code $jacocoData}/{@code $jacocoInit}). */
        boolean jacocoInstrumented;
        /** Once sorted: where the atoms end whose key starts with a character up to F, up to H, up to M. */
        final int[] kindEnd = new int[3];
        /** Pairs: the {@code M:} atom of a method, then {@code C:<class>} or an {@code M:} atom it creates. */
        String[] enclosed = new String[0];
        int enclosedSize;

        void created(String creator, String created) {
            if (enclosedSize + 2 > enclosed.length) enclosed = Arrays.copyOf(enclosed, Math.max(8, enclosed.length * 2));
            enclosed[enclosedSize++] = creator;
            enclosed[enclosedSize++] = created;
        }

        AtomList(Path file) {
            this.file = file;
        }

        @Override
        public void accept(String key, String hash) {
            if (size == entries.length) entries = Arrays.copyOf(entries, size * 2);
            entries[size++] = new AtomEntry(key, hash, this);
        }
    }

    private static final char[] KINDS = {'F', 'H', 'M'}; // F:, H:, M: and what sorts after them (TDECL:)

    /** Never fails: a file that cannot be read or parsed yields the atoms found before the failure. */
    private static AtomList hashClassFile(Path file, boolean needEnclosures) {
        AtomList atoms = new AtomList(file);
        try {
            byte[] raw = Files.readAllBytes(file);
            atoms.rawByteLength = raw.length;
            atoms.rawByteHash = SCRATCH.get().hash(raw);
            boolean[] jacoco = new boolean[1];
            hashClass(raw, atoms, needEnclosures ? atoms::created : null, jacoco);
            atoms.jacocoInstrumented = jacoco[0];
        } catch (Throwable ignored) {
        }
        // Sorted here, while the atoms are in this thread's cache. Stable: atoms of one class with
        // the same key (overloaded test methods share a TDECL: atom) stay in the order they were found.
        Arrays.sort(atoms.entries, 0, atoms.size, BY_KEY);
        int kind = 0;
        for (int i = 0; i < atoms.size; i++) {
            AtomEntry e = atoms.entries[i];
            e.index = i;
            char first = e.key.charAt(0);
            while (kind < KINDS.length && first > KINDS[kind]) atoms.kindEnd[kind++] = i;
            if (first == 'H' && e.key.startsWith("H:")) atoms.className = e.key.substring(2);
        }
        while (kind < KINDS.length) atoms.kindEnd[kind++] = atoms.size;
        return atoms;
    }

    private static final Comparator<AtomList> BY_CLASS_NAME = (a, b) -> {
        if (a.className == null || b.className == null) {
            return a.className == b.className ? 0 : a.className == null ? 1 : -1;
        }
        return a.className.compareTo(b.className);
    };

    /**
     * Merges the atoms of all class files into what putting every atom into one map would give,
     * file after file in the order of their paths and atom after atom as the file yields them:
     * where several class files (build variants, targets) or several members of one class yield
     * the same atom key, the last one wins, whatever the scheduling of the threads has been.
     */
    static TreeMap<String, String> mergeAtoms(AtomList[] files) {
        int total = 0;
        for (AtomList file : files) total += file.size;

        // A million keys with long common prefixes are costly to sort from scratch, and need not
        // be. Kind by kind (F:, H:, M:, TDECL:), with the classes in the order of their names and
        // each class's atoms sorted, they are in ascending order already, but for unusual class
        // names and for classes that several files define. So: arrange them that way, and sort only
        // if a look at every neighbouring pair finds the order wanting. The check and the sort are
        // what make the result right; the arrangement only makes it quick.
        Arrays.parallelSort(files, BY_CLASS_NAME);
        AtomEntry[] all = new AtomEntry[total];
        int n = 0;
        for (int kind = 0; kind <= KINDS.length; kind++) {
            for (AtomList file : files) {
                int from = kind == 0 ? 0 : file.kindEnd[kind - 1];
                int to = kind == KINDS.length ? file.size : file.kindEnd[kind];
                System.arraycopy(file.entries, from, all, n, to - from);
                n += to - from;
            }
        }
        final int count = total;
        boolean strictlyAscending = java.util.stream.IntStream.range(0, Math.max(0, count - 1))
                .parallel()
                .allMatch(i -> all[i].key.compareTo(all[i + 1].key) < 0);
        int unique = count;
        if (!strictlyAscending) {
            Arrays.parallelSort(all, BY_KEY_THEN_ORIGIN);
            // Within a single class file (e.g. overloaded test methods sharing a TDECL: key), keep
            // the last entry from that file; across DIFFERENT class files (e.g. product flavors or
            // debug/release variants) defining the same atom key, aggregate all distinct hashes
            // deterministically in file-path order so an edit in an earlier variant can never be
            // masked by an unchanged later variant.
            unique = 0;
            int i = 0;
            while (i < count) {
                int j = i + 1;
                while (j < count && all[j].key.equals(all[i].key)) j++;
                if (j == i + 1) {
                    all[unique++] = all[i];
                } else {
                    List<String> perFileHashes = new ArrayList<>(j - i);
                    for (int k = i; k < j; k++) {
                        // Last entry per distinct file wins (matches per-file Map.put semantics)
                        if (k + 1 == j || all[k].file != all[k + 1].file) {
                            perFileHashes.add(all[k].hash);
                        }
                    }
                    String firstHash = perFileHashes.get(0);
                    boolean allSame = true;
                    for (int k = 1; k < perFileHashes.size(); k++) {
                        if (!perFileHashes.get(k).equals(firstHash)) {
                            allSame = false;
                            break;
                        }
                    }
                    if (allSame) {
                        all[unique++] = all[j - 1];
                    } else {
                        StringBuilder combined = new StringBuilder("DUP:");
                        for (int k = 0; k < perFileHashes.size(); k++) {
                            if (k > 0) combined.append('|');
                            combined.append(perFileHashes.get(k));
                        }
                        String mergedHash = sha256Hex16(combined.toString().getBytes(StandardCharsets.UTF_8));
                        all[unique++] = new AtomEntry(all[i].key, mergedHash, all[j - 1].file);
                    }
                }
                i = j;
            }
        }
        // Ascending and unique: the tree is built in linear time, without comparing keys again
        return AscendingMaps.treeMap(all, unique);
    }

    private static HashStats hashRepositoryInternal(
            Path repoRoot,
            String targetFilter,
            boolean withStats,
            java.util.Set<String> manifestCoveredClassDirs,
            boolean needEnclosures) throws IOException {
        RepoWalk walk = new RepoWalk(targetFilter, withStats, needEnclosures);
        boolean walkedAsDirectory = walk.walk(repoRoot);

        // Hashed in parallel, merged deterministically (in the order of the paths) so duplicate
        // multi-target class names can NEVER race across runs.
        AtomList[] classFiles = walk.classFiles.toArray(new AtomList[0]);
        Path normRoot = repoRoot.toAbsolutePath().normalize();
        if (manifestCoveredClassDirs != null) {
            classFiles = filterOffClasspathCoverageCopies(classFiles, normRoot, manifestCoveredClassDirs);
            // A Gradle build that also has a pom.xml: what Maven once compiled is not what its tests run
            if (!manifestCoveredClassDirs.isEmpty() && manifestCoveredClassDirs.stream().noneMatch(d -> isMavenClassesDir(normRoot, normRoot.resolve(d)))) {
                classFiles = Arrays.stream(classFiles).filter(cf -> !isInMavenClassesDir(cf.file, normRoot)).toArray(AtomList[]::new);
            }
        }
        List<Path> xmlResourceFiles = sorted(walk.xmlResourceFiles);
        List<Path> manifestFiles = sorted(walk.manifestFiles);
        List<Path> rawAssetFiles = sorted(walk.rawAssetFiles);

        // Resources are read and hashed while the class atoms are merged
        ForkJoinTask<Map<String, String>> resources = ForkJoinTask.adapt(
                () -> {
                    Map<String, String> atoms = hashResources(repoRoot, xmlResourceFiles, manifestFiles, rawAssetFiles);
                    hashPackagedFiles(repoRoot, sorted(walk.composeFiles), sorted(walk.packagedFiles), atoms);
                    return atoms;
                }).fork();
        Map<String, String> atoms = mergeAtoms(classFiles);
        atoms.putAll(resources.join());
        Enclosures enclosures = (withStats && needEnclosures) ? new Enclosures(classFiles, atoms) : null;
        Map<String, java.util.Set<String>> looseByteHashes = Map.of();
        Map<String, String> looseFileHashes = Map.of();
        Map<String, List<String>> looseClassPaths = Map.of();
        long totalClassBytes = 0L;
        if (withStats) {
            String rawRootStr = repoRoot.toString();
            String rawRootPrefix = rawRootStr.endsWith(java.io.File.separator)
                    ? rawRootStr : (rawRootStr + java.io.File.separator);
            boolean rootIsNormAbs = repoRoot.equals(normRoot);
            Map<String, java.util.Set<String>> byClass = new HashMap<>(classFiles.length * 2);
            Map<String, String> byFile = new HashMap<>(classFiles.length * 2);
            Map<String, List<String>> byClassPaths = new HashMap<>(classFiles.length * 2);
            for (AtomList cf : classFiles) {
                totalClassBytes += cf.rawByteLength;
                if (cf.className != null && cf.rawByteHash != null) {
                    byClass.computeIfAbsent(cf.className, k -> new java.util.HashSet<>(2)).add(cf.rawByteHash);
                }
                if (cf.rawByteHash != null) {
                    String rel = null;
                    if (rootIsNormAbs) {
                        String pStr = cf.file.toString();
                        if (pStr.startsWith(rawRootPrefix)) {
                            rel = pStr.substring(rawRootPrefix.length()).replace('\\', '/');
                        }
                    }
                    if (rel == null) {
                        Path normFile = cf.file.toAbsolutePath().normalize();
                        if (normFile.startsWith(normRoot)) {
                            rel = normRoot.relativize(normFile).toString().replace('\\', '/');
                        }
                    }
                    if (rel != null) {
                        byFile.put(rel, cf.rawByteHash);
                        if (cf.className != null) {
                            byClassPaths.computeIfAbsent(cf.className, k -> new ArrayList<>(1)).add(rel);
                        }
                    }
                }
            }
            for (List<String> paths : byClassPaths.values()) {
                if (paths.size() > 1) Collections.sort(paths);
            }
            looseByteHashes = byClass;
            looseFileHashes = byFile;
            looseClassPaths = byClassPaths;
        }

        return new HashStats(
                classFiles.length,
                xmlResourceFiles.size(),
                manifestFiles.size() + rawAssetFiles.size(),
                atoms,
                withStats ? sorted(walk.serviceFiles) : new ArrayList<>(),
                withStats && walkedAsDirectory
                        ? new DynamicAtoms.SourceFiles(repoRoot, new ArrayList<>(walk.sourceFiles))
                        : null,
                enclosures,
                looseByteHashes,
                looseFileHashes,
                looseClassPaths,
                totalClassBytes);
    }

    /**
     * When a test manifest is provided, drops off-classpath JaCoCo-instrumented class copies that
     * duplicate an uninstrumented compiled class file. Any directory on the manifest that is NOT a
     * covered compiled-classes directory is hashed byte-for-byte via {@code REPO_FULL_CONTENT}, and
     * any module JAR that packages instrumented bytes fails byte-equivalence against the
     * uninstrumented loose class and is hashed via {@code CBYTES} conservatively.
     */
    private static AtomList[] filterOffClasspathCoverageCopies(
            AtomList[] classFiles, Path normRoot, java.util.Set<String> manifestCoveredClassDirs) {
        boolean anyJacoco = false;
        for (AtomList cf : classFiles) {
            if (cf.jacocoInstrumented) {
                anyJacoco = true;
                break;
            }
        }
        if (!anyJacoco) return classFiles;

        java.util.Set<String> uninstrumentedClasses = new java.util.HashSet<>();
        for (AtomList cf : classFiles) {
            if (!cf.jacocoInstrumented && cf.className != null) {
                uninstrumentedClasses.add(cf.className);
            }
        }
        if (uninstrumentedClasses.isEmpty()) return classFiles;

        List<AtomList> kept = new ArrayList<>(classFiles.length);
        for (AtomList cf : classFiles) {
            if (cf.jacocoInstrumented && cf.className != null && uninstrumentedClasses.contains(cf.className)) {
                Path normFile = cf.file.toAbsolutePath().normalize();
                if (normFile.startsWith(normRoot)) {
                    String rel = normRoot.relativize(normFile).toString().replace('\\', '/');
                    if (!isUnderAnyDir(rel, manifestCoveredClassDirs)) {
                        continue;
                    }
                }
            }
            kept.add(cf);
        }
        return kept.size() == classFiles.length ? classFiles : kept.toArray(new AtomList[0]);
    }

    private static boolean isInMavenClassesDir(Path file, Path normRoot) {
        String path = file.toString().replace('\\', '/');
        if (!path.contains("/target/classes/") && !path.contains("/target/test-classes/")) return false;
        for (Path dir = file.toAbsolutePath().normalize().getParent(); dir != null && dir.startsWith(normRoot); dir = dir.getParent()) {
            if (isMavenClassesDir(normRoot, dir)) return true;
        }
        return false;
    }

    private static boolean isUnderAnyDir(String relFile, java.util.Set<String> relDirs) {
        if (relDirs.isEmpty()) return false;
        for (String dir : relDirs) {
            if (dir.isEmpty() || relFile.startsWith(dir + "/")) {
                return true;
            }
        }
        return false;
    }

    /** The {@code R:} atoms of the XML resource files and {@code ENV:robolectric}; each list sorted. */
    private static Map<String, String> hashResources(
            Path repoRoot, List<Path> xmlResourceFiles, List<Path> manifestFiles, List<Path> rawAssetFiles) {
        Map<String, String> atoms = new TreeMap<>();

        // Deterministic per-key XML resource hashing (aggregates across locales sorted by relative path).
        // The files are read and parsed in parallel via DOM, their entries appended file after file.
        List<List<String[]>> xmlEntries = xmlResourceFiles.parallelStream()
                .map(xml -> parseXmlResourceEntries(repoRoot, xml))
                .collect(Collectors.toList());
        Map<String, StringBuilder> resourceValues = new TreeMap<>();
        for (List<String[]> entries : xmlEntries) {
            for (String[] e : entries) {
                resourceValues.computeIfAbsent(e[0], k -> new StringBuilder())
                        .append(e[1]).append('|').append(e[2]).append('|').append(e[3]).append('\n');
            }
        }
        List<Map.Entry<String, StringBuilder>> values = new ArrayList<>(resourceValues.entrySet());
        List<String> valueHashes = values.parallelStream()
                .map(e -> sha256Hex16(e.getValue().toString().getBytes(StandardCharsets.UTF_8)))
                .collect(Collectors.toList());
        for (int i = 0; i < values.size(); i++) {
            atoms.put(values.get(i).getKey(), valueHashes.get(i));
        }

        // Hash AndroidManifest.xml + raw/assets files into ENV:robolectric so manifest or binary
        // asset edits always invalidate Robolectric tests.
        if (!manifestFiles.isEmpty() || !rawAssetFiles.isEmpty()) {
            // Read and hash in parallel (null: unreadable), then assemble the digest in file order
            List<String> manifestContents = manifestFiles.parallelStream()
                    .map(mf -> {
                        try {
                            return Files.readString(mf, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .collect(Collectors.toList());
            List<String> assetHashes = rawAssetFiles.parallelStream()
                    .map(af -> {
                        try {
                            return sha256Hex16(Files.readAllBytes(af));
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .collect(Collectors.toList());
            StringBuilder envDigest = new StringBuilder();
            for (int i = 0; i < manifestFiles.size(); i++) {
                // The path line of an unreadable file has always been part of the digest: keep it so
                envDigest.append("M:").append(repoRoot.relativize(manifestFiles.get(i))).append('\n');
                if (manifestContents.get(i) != null) {
                    envDigest.append(manifestContents.get(i)).append('\n');
                }
            }
            for (int i = 0; i < rawAssetFiles.size(); i++) {
                envDigest.append("A:").append(repoRoot.relativize(rawAssetFiles.get(i))).append('=');
                if (assetHashes.get(i) != null) {
                    envDigest.append(assetHashes.get(i)).append('\n');
                }
            }
            atoms.put("ENV:robolectric", sha256Hex16(envDigest.toString().getBytes(StandardCharsets.UTF_8)));
        }
        return atoms;
    }

    /**
     * The files an installed app carries beside its code:
     * <ul>
     *   <li>{@code R:compose:<key>} of a drawable or font: its bytes in every variant
     *       ({@code drawable-dark/logo.xml}). A string of the same name shares the atom.</li>
     *   <li>{@code R:compose-file:<path>}: a file read by path, as {@code Res.readBytes} names it.</li>
     *   <li>{@code ENV:android}: manifests, Android resources, assets, {@code jniLibs} and service
     *       registrations, as one. A Java resource is tracked by its lookup ({@code RES:}), not here.</li>
     * </ul>
     */
    private static void hashPackagedFiles(
            Path repoRoot, List<Path> composeFiles, List<Path> packagedFiles, Map<String, String> atoms) {
        Map<String, StringBuilder> values = new TreeMap<>();
        List<String> composeHashes = composeFiles.parallelStream().map(AxiomCanonicalHasher::hashBytes).toList();
        for (int i = 0; i < composeFiles.size(); i++) {
            String rel = repoRoot.relativize(composeFiles.get(i)).toString().replace('\\', '/');
            String path = rel.substring(rel.indexOf("composeResources/") + "composeResources/".length());
            String key;
            if (path.startsWith("files/")) {
                key = "R:compose-file:" + path;
            } else {
                String name = path.substring(path.lastIndexOf('/') + 1);
                int dot = name.indexOf('.');
                // The generated accessor turns what a Kotlin name cannot hold into an underscore
                key = "R:compose:" + (dot > 0 ? name.substring(0, dot) : name).replace('-', '_').replace(' ', '_');
            }
            values.computeIfAbsent(key, k -> new StringBuilder())
                    .append(rel).append('=').append(composeHashes.get(i)).append('\n');
        }
        values.forEach((key, digest) -> atoms.merge(
                key, sha256Hex16(digest.toString().getBytes(StandardCharsets.UTF_8)),
                (string, file) -> sha256Hex16((string + file).getBytes(StandardCharsets.UTF_8))));

        if (packagedFiles.isEmpty()) return;
        List<String> hashes = packagedFiles.parallelStream().map(AxiomCanonicalHasher::hashBytes).toList();
        StringBuilder digest = new StringBuilder();
        for (int i = 0; i < packagedFiles.size(); i++) {
            digest.append(repoRoot.relativize(packagedFiles.get(i))).append('=').append(hashes.get(i)).append('\n');
        }
        atoms.put("ENV:android", sha256Hex16(digest.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static String hashBytes(Path file) {
        try {
            return sha256Hex16(Files.readAllBytes(file));
        } catch (IOException e) {
            return "unreadable";
        }
    }

    /**
     * Parses an Android/Compose {@code values/*.xml} resource file using a real XML DOM parser,
     * preserving all opening-tag attributes (e.g. {@code parent} on {@code <style>},
     * {@code formatted}, {@code translatable}) and nested child elements without regex pitfalls.
     */
    public static List<String[]> parseXmlResourceEntries(Path repoRoot, Path xml) {
        List<String[]> entries = new ArrayList<>();
        try {
            String rel = repoRoot.relativize(xml).toString();
            boolean isCompose = rel.contains("composeResources");
            DocumentBuilder db = XML_BUILDER.get();
            db.reset();
            Document doc;
            try (java.io.InputStream in = Files.newInputStream(xml)) {
                doc = db.parse(in);
            }
            Element root = doc.getDocumentElement();
            if (root == null || !"resources".equals(root.getTagName())) {
                return entries;
            }
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node child = children.item(i);
                if (child.getNodeType() != Node.ELEMENT_NODE) continue;
                Element el = (Element) child;
                String tag = el.getTagName();
                if (XML_RESOURCE_TAGS.contains(tag)) {
                    String key = el.getAttribute("name").trim();
                    if (key.isEmpty()) continue;
                    String androidType = ("string-array".equals(tag) || "integer-array".equals(tag)) ? "array" : tag;
                    String atomKey = isCompose ? ("R:compose:" + key) : ("R:android:" + androidType + ":" + key);
                    entries.add(new String[] {atomKey, rel, tag, canonicalizeXmlElement(el)});
                } else if (!isCompose && "item".equals(tag)) {
                    String type = el.getAttribute("type").trim();
                    String key = el.getAttribute("name").trim();
                    if (!type.isEmpty() && !key.isEmpty()) {
                        entries.add(new String[] {"R:android:" + type + ":" + key, rel, "item:" + type, canonicalizeXmlElement(el)});
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return entries;
    }

    private static String canonicalizeXmlElement(Element el) {
        StringBuilder sb = new StringBuilder();
        appendCanonicalXml(el, sb);
        return sb.toString();
    }

    private static final java.util.Set<String> XML_CONTAINER_TAGS = java.util.Set.of(
            "plurals", "string-array", "integer-array", "array", "style", "declare-styleable");

    private static void appendCanonicalXml(Element el, StringBuilder sb) {
        String tag = el.getTagName();
        sb.append('<').append(tag);
        NamedNodeMap attrs = el.getAttributes();
        if (attrs != null && attrs.getLength() > 0) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (int i = 0; i < attrs.getLength(); i++) {
                Node a = attrs.item(i);
                sorted.put(a.getNodeName(), a.getNodeValue());
            }
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                sb.append(' ').append(e.getKey()).append("=\"")
                        .append(e.getValue().replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;"))
                        .append('"');
            }
        }
        sb.append('>');
        NodeList children = el.getChildNodes();
        boolean isContainer = XML_CONTAINER_TAGS.contains(tag);
        for (int i = 0; i < children.getLength(); i++) {
            Node c = children.item(i);
            short type = c.getNodeType();
            if (type == Node.ELEMENT_NODE) {
                appendCanonicalXml((Element) c, sb);
            } else if (type == Node.TEXT_NODE || type == Node.CDATA_SECTION_NODE) {
                String txt = c.getNodeValue();
                if (txt != null) {
                    if (isContainer && txt.isBlank()) continue;
                    // Preserve exact whitespace and escape XML entities so `a <b>b</b>`, `a<b>b</b>`,
                    // and `a&lt;b&gt;b&lt;/b&gt;` never collide.
                    sb.append(txt.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"));
                }
            }
        }
        sb.append("</").append(tag).append('>');
    }

    private static boolean matchesTarget(String pathStr, String targetFilter) {
        String lower = pathStr.toLowerCase();
        if ("android".equalsIgnoreCase(targetFilter)) {
            // Match non-Android KMP build output prefixes strictly (never package segments like
            // `com/example/js/` or `com/example/native/`) while accepting all Android variants
            // (including flavors, AGP 9 built_in_kotlinc) and JVM/Java class directories.
            if (lower.contains("/build/classes/kotlin/desktop/")
                    || lower.contains("/build/classes/kotlin/desktopmain/")
                    || lower.contains("/build/classes/kotlin/desktoptest/")
                    || lower.contains("/build/classes/kotlin/ios")
                    || lower.contains("/build/classes/kotlin/macos")
                    || lower.contains("/build/classes/kotlin/js/")
                    || lower.contains("/build/classes/kotlin/wasm")
                    || lower.contains("/build/classes/kotlin/mingw")
                    || lower.contains("/build/classes/kotlin/linux")
                    || lower.contains("/build/classes/kotlin/native")) {
                return false;
            }
            return true;
        }
        if ("desktop".equalsIgnoreCase(targetFilter)) {
            return lower.contains("/desktop/")
                    || lower.contains("/classes/kotlin/main/")
                    || lower.contains("/classes/kotlin/test/")
                    || lower.contains("/classes/kotlin/jvm/")
                    || lower.contains("/classes/java/");
        }
        return lower.contains("/" + targetFilter.toLowerCase() + "/");
    }

    // ---- One class file ---------------------------------------------------------------------

    /**
     * Per-thread working state: the SHA-256 instance and the buffer a method's canonical form is
     * written to. The bytes written are those {@code java.io.DataOutputStream} writes for the
     * same calls ({@code writeInt}, {@code writeUTF}); only the allocations are gone.
     */
    private static final class Scratch {
        private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);
        private static final int MAX_UTF_LENGTH = 65535;

        private final MessageDigest sha256;
        private final byte[] digest = new byte[32];
        private final byte[] hex = new byte[32]; // 128-bit prefix (16 bytes -> 32 hex chars)
        private byte[] buf = new byte[4096];
        private int len;

        Scratch() {
            try {
                sha256 = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        void reset() {
            len = 0;
        }

        private void ensure(int extra) {
            if (len + extra > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + extra));
            }
        }

        void writeInt(int v) {
            ensure(4);
            byte[] b = buf;
            int p = len;
            b[p] = (byte) (v >>> 24);
            b[p + 1] = (byte) (v >>> 16);
            b[p + 2] = (byte) (v >>> 8);
            b[p + 3] = (byte) v;
            len = p + 4;
        }

        /**
         * Keep writeUTF framing for short values. An instruction prefix plus a legal constant
         * can exceed the class file limit even though each component fits.
         */
        void writeUTF(String s) {
            int mark = beginUTF();
            append(s);
            endUTF(mark);
        }

        /** Starts a string that is written in pieces: {@code beginUTF}, {@code append}..., {@code endUTF}. */
        int beginUTF() {
            ensure(2);
            int mark = len;
            len += 2;
            return mark;
        }

        /** Appends as string concatenation does: null is the four characters {@code null}. */
        void append(String s) {
            if (s == null) s = "null";
            int n = s.length();
            ensure(3 * n);
            byte[] b = buf;
            int p = len;
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (c >= 0x0001 && c <= 0x007F) {
                    b[p++] = (byte) c;
                } else if (c > 0x07FF) {
                    b[p++] = (byte) (0xE0 | ((c >> 12) & 0x0F));
                    b[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                    b[p++] = (byte) (0x80 | (c & 0x3F));
                } else {
                    b[p++] = (byte) (0xC0 | ((c >> 6) & 0x1F));
                    b[p++] = (byte) (0x80 | (c & 0x3F));
                }
            }
            len = p;
        }

        void append(char ascii) {
            ensure(1);
            buf[len++] = (byte) ascii;
        }

        /** Appends the decimal digits of {@code v}. */
        void append(int v) {
            if (v < 0) {
                append(Integer.toString(v));
                return;
            }
            ensure(10);
            int digits = 1;
            for (int t = v; t >= 10; t /= 10) digits++;
            int p = len + digits;
            len = p;
            do {
                buf[--p] = (byte) ('0' + v % 10);
                v /= 10;
            } while (v > 0);
        }

        void endUTF(int mark) {
            int utfLength = len - mark - 2;
            if (utfLength > MAX_UTF_LENGTH) {
                // A literal zero is impossible at the start of modified UTF-8 (NUL is c0 80).
                // Escape with ff ff 00, then the full byte length and the original payload.
                ensure(5);
                System.arraycopy(buf, mark + 2, buf, mark + 7, utfLength);
                buf[mark] = buf[mark + 1] = (byte) 0xff;
                buf[mark + 2] = 0;
                len = mark + 3;
                writeInt(utfLength);
                len += utfLength;
                return;
            }
            buf[mark] = (byte) (utfLength >>> 8);
            buf[mark + 1] = (byte) utfLength;
        }

        /** Hex of the first 128 bits of the SHA-256 of what was written since {@link #reset}. */
        String hashWritten() {
            sha256.update(buf, 0, len);
            return finish();
        }

        String hash(byte[] data) {
            sha256.update(data, 0, data.length);
            return finish();
        }

        private String finish() {
            try {
                sha256.digest(digest, 0, digest.length); // also resets the instance
            } catch (DigestException e) {
                throw new IllegalStateException(e);
            }
            for (int i = 0; i < 16; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = HEX[v >>> 4];
                hex[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(hex, StandardCharsets.ISO_8859_1);
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /**
     * Present for a class that Kotest finds by scanning the class path and then applies to every spec. A class
     * that only becomes one was in no spec's run before, so no witness names it.
     */
    public static final String SCANNED_PREFIX = "TSCAN:";
    private static final String SCANNED = sha256Hex16(new byte[0]);

    /** Hashes a single JVM classfile into canonical {@code H:}, {@code F:}, {@code M:}, and {@code TDECL:} atoms. */
    public static void hashClassBytes(byte[] bytecode, Map<String, String> outAtoms) {
        hashClass(bytecode, outAtoms::put, null, null);
    }

    /**
     * @param outCreated given the {@code M:} atom of a method and what it creates without running
     *     it ({@code C:<class>} of a class whose enclosing method it is, or the {@code M:} atom of a
     *     method an {@code invokedynamic} in it refers to); null to skip
     * @param jacocoFlag optional 1-element array set to {@code true} if synthetic JaCoCo
     *     instrumentation members ({@code $jacocoData} or {@code $jacocoInit}) are present
     */
    private static void hashClass(byte[] bytecode, BiConsumer<String, String> outAtoms,
            BiConsumer<String, String> outCreated, boolean[] jacocoFlag) {
        final Scratch out = SCRATCH.get();
        ClassReader cr = new ClassReader(bytecode);
        List<String> vtableEntries = new ArrayList<>();
        List<String> staticFieldEntries = new ArrayList<>();
        List<String> classAnnotations = new ArrayList<>();
        String[] clinitHash = new String[1];
        String[] meta = new String[3]; // [0]=name, [1]=superName, [2]=access+interfaces
        boolean[] isAbstractOrInterface = new boolean[1];

        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            private String internalName;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                this.internalName = name;
                meta[0] = name;
                meta[1] = superName == null ? "" : superName;
                isAbstractOrInterface[0] = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0;
                String[] sortedIfaces = interfaces == null ? new String[0] : interfaces.clone();
                Arrays.sort(sortedIfaces);
                if ("io/kotest/core/config/AbstractProjectConfig".equals(superName)) outAtoms.accept(SCANNED_PREFIX + name, SCANNED);
                meta[2] = access + "|" + String.join(",", sortedIfaces) + "|" + (signature == null ? "" : signature);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                if ("Lkotlin/Metadata;".equals(desc) || isSourcePositionAnnotation(desc)) return null;
                if ("Lio/kotest/core/annotation/AutoScan;".equals(desc)) outAtoms.accept(SCANNED_PREFIX + internalName, SCANNED);
                out.reset();
                out.writeUTF("CANN:" + desc + ":" + visible);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(out)) {
                    @Override
                    public void visitEnd() {
                        classAnnotations.add(desc + ":" + visible + ":" + out.hashWritten());
                    }
                };
            }

            @Override
            public void visitOuterClass(String owner, String name, String descriptor) {
                // A local or anonymous class (a lambda, a coroutine body) and the method that defines it
                if (outCreated != null && name != null && descriptor != null) {
                    outCreated.accept("M:" + owner + "#" + name + descriptor, "C:" + internalName);
                }
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                if (jacocoFlag != null && (access & Opcodes.ACC_SYNTHETIC) != 0 && "$jacocoData".equals(name)) {
                    jacocoFlag[0] = true;
                }
                String key = "F:" + internalName + "#" + name;
                String payload = access + "|" + descriptor + "|" + (signature == null ? "" : signature) + "|" + value;
                outAtoms.accept(key, out.hash(payload.getBytes(StandardCharsets.UTF_8)));
                if ((access & Opcodes.ACC_STATIC) != 0) {
                    staticFieldEntries.add(name + "|" + payload);
                }
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                if (jacocoFlag != null && (access & Opcodes.ACC_SYNTHETIC) != 0 && "$jacocoInit".equals(name)) {
                    jacocoFlag[0] = true;
                }
                // Record method signature into class vtable/hierarchy hash
                vtableEntries.add(access + "|" + name + descriptor);

                String methodAtomKey = "M:" + internalName + "#" + name + descriptor;
                boolean isClinit = "<clinit>".equals(name);

                // Methods are visited one after the other, each to its visitEnd: one buffer serves them all
                out.reset();
                out.writeInt(access);
                out.writeUTF(name);
                out.writeUTF(descriptor);
                out.writeUTF(signature == null ? "" : signature);
                if (exceptions != null) {
                    String[] sortedEx = exceptions.clone();
                    Arrays.sort(sortedEx);
                    for (String ex : sortedEx) {
                        out.writeUTF(ex);
                    }
                }

                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean isTestMethod;
                    private int labelCount;
                    /** Where the last string constant starts and ends in {@code out}. */
                    private int stringStart = -1;
                    private int stringEnd = -1;

                    /** Labels are numbered in the order this method first mentions them. */
                    private int labelId(Label l) {
                        // ClassReader makes fresh labels for every method and leaves `info` to the visitor
                        Object id = l.info;
                        if (id == null) {
                            int next = labelCount++;
                            l.info = next;
                            return next;
                        }
                        return (Integer) id;
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (isTestAnnotation(desc)) {
                            isTestMethod = true;
                        }
                        if (isSourcePositionAnnotation(desc)) return null;
                        writeStr("ANN:" + desc + ":" + visible);
                        return deterministicAnnotationVisitor(out);
                    }

                    // What a proxy's handler reads of the interface (Retrofit's @Query), and an annotation's
                    // default. Annotations that reflection does not see, such as nullability, stay out
                    @Override
                    public AnnotationVisitor visitParameterAnnotation(int parameter, String desc, boolean visible) {
                        if (!visible) return null;
                        writeStr("PANN:" + parameter + ":" + desc);
                        return deterministicAnnotationVisitor(out);
                    }

                    @Override
                    public AnnotationVisitor visitAnnotationDefault() {
                        writeStr("ANN_DEFAULT");
                        return deterministicAnnotationVisitor(out);
                    }

                    @Override public void visitInsn(int opcode) { writeInt(opcode); }
                    @Override public void visitIntInsn(int opcode, int operand) { writeInt(opcode); writeInt(operand); }
                    @Override public void visitVarInsn(int opcode, int varIndex) { writeInt(opcode); writeInt(varIndex); }
                    @Override public void visitTypeInsn(int opcode, String type) { writeInt(opcode); writeStr(type); }
                    @Override public void visitFieldInsn(int opcode, String owner, String n, String d) {
                        writeInt(opcode); writeStr(owner); writeStr(n); writeStr(d);
                    }
                    @Override public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isIface) {
                        if (out.len == stringEnd && isComposeSourceInformation(owner, n)) out.len = stringStart;
                        writeInt(opcode); writeStr(owner); writeStr(n); writeStr(d); writeInt(isIface ? 1 : 0);
                    }
                    @Override public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) {
                        // "INDY:" + n + d + "|" + bsm.getOwner() + "#" + bsm.getName() + bsm.getDesc()
                        int mark = out.beginUTF();
                        out.append("INDY:"); out.append(n); out.append(d); out.append('|');
                        out.append(bsm.getOwner()); out.append('#'); out.append(bsm.getName()); out.append(bsm.getDesc());
                        out.endUTF(mark);
                        for (Object a : args) {
                            writeStr(String.valueOf(a));
                            if (outCreated != null && a instanceof Handle h && h.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
                                // The body of a lambda, or the target of a method reference
                                outCreated.accept(methodAtomKey, "M:" + h.getOwner() + "#" + h.getName() + h.getDesc());
                            }
                        }
                    }
                    @Override public void visitJumpInsn(int opcode, Label label) { writeInt(opcode); writeInt(labelId(label)); }
                    @Override public void visitLabel(Label label) {
                        // "L:" + labelId(label)
                        int id = labelId(label);
                        int mark = out.beginUTF();
                        out.append('L'); out.append(':'); out.append(id);
                        out.endUTF(mark);
                    }
                    @Override public void visitLdcInsn(Object value) {
                        // "LDC:" + value.getClass().getName() + ":" + value
                        String className = value.getClass().getName();
                        String text = String.valueOf(value);
                        int mark = out.beginUTF();
                        out.append("LDC:"); out.append(className); out.append(':'); out.append(text);
                        out.endUTF(mark);
                        if (value instanceof String) {
                            stringStart = mark;
                            stringEnd = out.len;
                        }
                    }
                    @Override public void visitIincInsn(int varIndex, int increment) { writeInt(132); writeInt(varIndex); writeInt(increment); }
                    @Override public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
                        writeInt(170); writeInt(min); writeInt(max); writeInt(labelId(dflt));
                        for (Label l : labels) writeInt(labelId(l));
                    }
                    @Override public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
                        writeInt(171); writeInt(labelId(dflt));
                        for (int i = 0; i < keys.length; i++) { writeInt(keys[i]); writeInt(labelId(labels[i])); }
                    }
                    @Override public void visitMultiANewArrayInsn(String d, int dims) { writeStr("MANEW:" + d); writeInt(dims); }
                    @Override public void visitTryCatchBlock(Label s, Label e, Label h, String type) {
                        // "TCB:" + labelId(s) + ":" + labelId(e) + ":" + labelId(h) + ":" + type
                        int start = labelId(s);
                        int end = labelId(e);
                        int handler = labelId(h);
                        int mark = out.beginUTF();
                        out.append("TCB:"); out.append(start); out.append(':'); out.append(end); out.append(':');
                        out.append(handler); out.append(':'); out.append(type);
                        out.endUTF(mark);
                    }
                    // Intentionally ignore visitLineNumber & visitLocalVariable (non-semantic noise!)

                    @Override
                    public void visitEnd() {
                        String methodHash = out.hashWritten();
                        outAtoms.accept(methodAtomKey, methodHash);
                        if (isClinit) {
                            clinitHash[0] = methodHash;
                        }
                        if (isTestMethod && !isAbstractOrInterface[0]) {
                            outAtoms.accept("TDECL:" + internalName.replace('/', '.') + "#" + name, methodHash);
                        }
                    }

                    private void writeInt(int v) {
                        out.writeInt(v);
                    }
                    private void writeStr(String s) {
                        out.writeUTF(s == null ? "" : s);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG);

        if (meta[0] != null) {
            Collections.sort(vtableEntries);
            Collections.sort(staticFieldEntries);
            String hierarchyPayload = meta[0] + "|" + meta[1] + "|" + meta[2]
                    + "|" + String.join(";", vtableEntries)
                    + "|CLINIT:" + (clinitHash[0] == null ? "" : clinitHash[0])
                    + "|SFIELDS:" + String.join(";", staticFieldEntries);
            if (!classAnnotations.isEmpty()) {
                Collections.sort(classAnnotations);
                hierarchyPayload += "|CANN:" + String.join(";", classAnnotations);
            }
            hierarchyPayload += "|DECL:" + declarationsOf(cr, out);
            outAtoms.accept("H:" + meta[0], out.hash(hierarchyPayload.getBytes(StandardCharsets.UTF_8)));
        }
    }

    /**
     * What else reflection sees of a class: a mapper that reads {@code @JsonProperty} on a field, or a validator,
     * runs none of its methods. Its instance fields in their order (which is the order of the written properties),
     * generic types, annotations with runtime retention, parameter names, record components, nested classes and
     * Kotlin's metadata. The annotations of a test method are for its engine and part of the test's own atoms.
     */
    public static String declarationsOf(ClassReader cr) {
        return declarationsOf(cr, new Scratch());
    }

    private static String declarationsOf(ClassReader cr, Scratch out) {
        List<String> ordered = new ArrayList<>();
        List<String> methods = new ArrayList<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            private String self;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                self = name;
                // The payload has them sorted. The order is that of getInterfaces()
                if (interfaces != null && interfaces.length > 1) ordered.add("X" + String.join(",", interfaces));
            }

            @Override
            public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                // The other class annotations are in the payload already
                return "Lkotlin/Metadata;".equals(desc) ? single(desc) : null;
            }

            @Override
            public AnnotationVisitor visitTypeAnnotation(int typeRef, org.objectweb.asm.TypePath path, String desc, boolean visible) {
                return visible ? single("T" + typeRef + ":" + path + ":" + desc) : null;
            }

            private AnnotationVisitor single(String what) {
                out.reset();
                out.writeUTF(what);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(out)) {
                    @Override
                    public void visitEnd() {
                        ordered.add("A" + out.hashWritten());
                    }
                };
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                // The other entries are the nested classes that the code of this one names
                if (self.equals(outerName) || self.equals(name)) methods.add("I" + name + "|" + outerName + "|" + access);
            }

            @Override
            public void visitPermittedSubclass(String permitted) {
                ordered.add("P" + permitted);
            }

            @Override
            public org.objectweb.asm.RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
                Member member = new Member(out, "R" + name + "|" + descriptor + "|" + signature, ordered);
                return new org.objectweb.asm.RecordComponentVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        return member.annotation(desc, visible);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int ref, org.objectweb.asm.TypePath path, String desc, boolean visible) {
                        return member.annotation("T" + ref + ":" + path + ":" + desc, visible);
                    }

                    @Override
                    public void visitEnd() {
                        member.end();
                    }
                };
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                if ((access & Opcodes.ACC_SYNTHETIC) != 0) return null;
                Member member = new Member(out, "F" + access + "|" + name + "|" + descriptor + "|" + signature, ordered);
                return new FieldVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        return member.annotation(desc, visible);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int ref, org.objectweb.asm.TypePath path, String desc, boolean visible) {
                        return member.annotation("T" + ref + ":" + path + ":" + desc, visible);
                    }

                    @Override
                    public void visitEnd() {
                        member.end();
                    }
                };
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                // Kotlin keeps the annotations of a property on a synthetic method
                boolean plain = (access & Opcodes.ACC_SYNTHETIC) != 0 || signature == null && exceptions == null;
                Member member = new Member(out, null, methods);
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean test;

                    @Override
                    public void visitParameter(String parameter, int parameterAccess) {
                        member.add("N" + parameter + "|" + parameterAccess);
                    }

                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (isTestAnnotation(desc)) test = true;
                        return isSourcePositionAnnotation(desc) ? null : member.annotation(desc, visible);
                    }

                    @Override
                    public AnnotationVisitor visitTypeAnnotation(int ref, org.objectweb.asm.TypePath path, String desc, boolean visible) {
                        return member.annotation("T" + ref + ":" + path + ":" + desc, visible);
                    }

                    @Override
                    public AnnotationVisitor visitParameterAnnotation(int parameter, String desc, boolean visible) {
                        return member.annotation(parameter + ":" + desc, visible);
                    }

                    @Override
                    public AnnotationVisitor visitAnnotationDefault() {
                        return member.annotation("DEFAULT", true);
                    }

                    @Override
                    public void visitEnd() {
                        // The payload lists every method: most have nothing to add to it
                        if (test || plain && !member.details) return;
                        member.declaration = "M" + name + descriptor + "|" + signature + "|"
                                + (exceptions == null ? "" : String.join(",", exceptions));
                        member.end();
                    }
                };
            }
        }, ClassReader.SKIP_CODE);
        Collections.sort(methods);
        return String.join(";", ordered) + "|" + String.join(";", methods);
    }

    /** A declaration, and a hash of its annotations if it has any that reflection sees. */
    private static final class Member {
        private final Scratch out;
        private String declaration;
        private final List<String> into;
        boolean details;

        Member(Scratch out, String declaration, List<String> into) {
            this.out = out;
            this.declaration = declaration;
            this.into = into;
        }

        void add(String detail) {
            if (!details) out.reset();
            details = true;
            out.writeUTF(detail);
        }

        AnnotationVisitor annotation(String desc, boolean visible) {
            if (!visible) return null;
            add("ANN:" + desc);
            return deterministicAnnotationVisitor(out);
        }

        void end() {
            into.add(details ? declaration + "|" + out.hashWritten() : declaration);
        }
    }

    /**
     * Annotations that only say where in the source file code came from, as line numbers do: Kotlin's map
     * of inlined lines and of a coroutine's suspension points (stack traces, debuggers), and the Compose
     * compiler's offsets of a composable (live edit). They change with every line added above.
     */
    private static boolean isSourcePositionAnnotation(String desc) {
        return "Lkotlin/jvm/internal/SourceDebugExtension;".equals(desc)
                || "Lkotlin/coroutines/jvm/internal/DebugMetadata;".equals(desc)
                || desc.startsWith("Landroidx/compose/runtime/internal/FunctionKeyMeta");
    }

    /**
     * The Compose runtime's calls whose last argument is text for tools, with the line and offset of every
     * call in the composable: the layout inspector's source information and the names of trace sections.
     */
    private static boolean isComposeSourceInformation(String owner, String name) {
        return owner.startsWith("androidx/compose/runtime/Composer")
                && ("sourceInformation".equals(name) || "sourceInformationMarkerStart".equals(name)
                        || "traceEventStart".equals(name));
    }

    private static AnnotationVisitor deterministicAnnotationVisitor(Scratch out) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String n, Object v) {
                String text = formatAnnotationValue(v);
                int mark = out.beginUTF();
                out.append("AV:");
                out.append(n);
                out.append("=");
                out.append(text);
                if (out.len - mark - 2 <= Scratch.MAX_UTF_LENGTH) {
                    out.endUTF(mark);
                    return;
                }
                out.len = mark;
                // Longer than writeUTF takes: a constant can be, and so can Kotlin's metadata
                out.writeUTF("AV:" + n);
                for (int at = 0; at < text.length(); at += 20_000) {
                    out.writeUTF(text.substring(at, Math.min(text.length(), at + 20_000)));
                }
            }

            @Override
            public void visitEnum(String n, String d, String v) {
                out.writeUTF("AE:" + n + ":" + d + "=" + v);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String n, String d) {
                out.writeUTF("AA:" + n + ":" + d);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(out)) {
                    @Override
                    public void visitEnd() {
                        out.writeUTF("AA_END");
                    }
                };
            }

            @Override
            public AnnotationVisitor visitArray(String n) {
                out.writeUTF("AARR:" + n);
                return new AnnotationVisitor(Opcodes.ASM9, deterministicAnnotationVisitor(out)) {
                    @Override
                    public void visitEnd() {
                        out.writeUTF("AARR_END");
                    }
                };
            }
        };
    }

    private static String formatAnnotationValue(Object v) {
        if (v == null) return "null";
        if (v instanceof byte[] a) return "B" + Arrays.toString(a);
        if (v instanceof boolean[] a) return "Z" + Arrays.toString(a);
        if (v instanceof short[] a) return "S" + Arrays.toString(a);
        if (v instanceof char[] a) return "C" + Arrays.toString(a);
        if (v instanceof int[] a) return "I" + Arrays.toString(a);
        if (v instanceof long[] a) return "J" + Arrays.toString(a);
        if (v instanceof float[] a) return "F" + Arrays.toString(a);
        if (v instanceof double[] a) return "D" + Arrays.toString(a);
        return String.valueOf(v);
    }

    public static boolean isTestAnnotation(String desc) {
        return "Lorg/junit/Test;".equals(desc)
                || "Lorg/junit/jupiter/api/Test;".equals(desc)
                || "Lorg/junit/jupiter/params/ParameterizedTest;".equals(desc)
                || "Lorg/junit/jupiter/api/RepeatedTest;".equals(desc)
                || "Lorg/junit/jupiter/api/TestFactory;".equals(desc)
                || "Lorg/junit/jupiter/api/TestTemplate;".equals(desc)
                || "Lkotlin/test/Test;".equals(desc);
    }

    public static String sha256Hex16(byte[] data) {
        return SCRATCH.get().hash(data);
    }
}
