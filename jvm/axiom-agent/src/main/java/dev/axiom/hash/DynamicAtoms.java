package dev.axiom.hash;

import dev.axiom.boot.AxiomProbes;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Atoms for things a test looked up at run time rather than executed: a file it read
 * ({@code FILE:<repo path>}), a classpath resource it opened ({@code RES:<resource name>}) and
 * a service it loaded ({@code SVC:<service class>}).
 *
 * <p>Unlike {@code M:}/{@code H:} atoms these cannot be found by scanning class files; which ones
 * exist is known only from the witnesses. {@link #resolve} decides at {@code axiom snapshot} time
 * whether a recorded lookup can be tracked at all, and {@link #compute} hashes the tracked ones,
 * for the golden store at snapshot time and again from the working tree at select time.
 *
 * <h2>What makes a lookup trackable</h2>
 * <ul>
 *   <li><b>{@code CLASS}</b> ({@code Class.forName}): always. It becomes the class's own
 *       {@code H:} atom, which changes when the class is added, removed or reshaped. Classes
 *       outside the repository have no atom and are trusted like any other library code.</li>
 *   <li><b>{@code FILE}</b>: a path inside the repository and outside every {@code build}
 *       directory and Maven's {@code target}. Files elsewhere (the machine, generated outputs) cannot be re-hashed before
 *       the build runs, so the test stays unsealed.</li>
 *   <li><b>{@code STAT}</b> ({@code length}, a copy): as {@code FILE} inside the repository.
 *       <b>{@code TYPE}</b> ({@code exists}, {@code isDirectory}): what is there. Elsewhere, and for a build output that was not there, it is no dependency.</li>
 *   <li><b>{@code DIR}</b>, <b>{@code TREE}</b> (listings): the names in a directory of the
 *       repository, or in all directories below it. Like a file, it is read again at select time.</li>
 *   <li><b>{@code RES}</b>: the resource came from a jar outside the repository (trusted like
 *       library code), or its bytes are identical to a source file in the repository whose path
 *       ends with the resource name. A resource that only exists as build output (generated, or
 *       rewritten by resource filtering) has no source to watch, so the test stays unsealed.</li>
 *   <li><b>{@code SVC}</b> ({@code ServiceLoader.load}): every {@code META-INF/services/<service>}
 *       file the loader saw is trackable as a resource (above). Seeing none is trackable too.
 *       The test then depends on two atoms: the {@code RES:} atom of the service file, which
 *       catches every edit to a hand-written registration, and {@code SVC:<service>}, which
 *       catches a registration that appears anywhere else, including one written by an
 *       annotation processor. A registration file that was generated when the test ran (no
 *       source file to watch) keeps the test unsealed.</li>
 * </ul>
 *
 * <p>{@code SVC:<service>} is the set of provider classes that any
 * {@code META-INF/services/<service>} file in the repository names, in source directories and
 * build outputs alike, restricted to classes that are compiled in the repository. Being a set, it
 * does not change when the build copies a file around (processed resources, merged resources),
 * and library providers that a merge step pulls into a build directory do not count.
 *
 * <p>A {@code RES:} atom hashes <em>every</em> source file in the repository whose path ends with
 * the resource name, not just the one that was read. That also catches a new file that would
 * shadow it on the classpath; the cost is an occasional extra run when two modules share a
 * resource name.
 */
public final class DynamicAtoms {

    public static final String FILE_PREFIX = "FILE:";
    public static final String RES_PREFIX = "RES:";
    public static final String SVC_PREFIX = "SVC:";
    /** Whether a path is a file, a directory or a link. */
    public static final String TYPE_PREFIX = "TYPE:";
    /** Names in a directory, and names in all directories below it. */
    public static final String DIR_PREFIX = "DIR:";
    public static final String TREE_PREFIX = "TREE:";
    private static final List<String> PREFIXES =
            List.of(FILE_PREFIX, RES_PREFIX, SVC_PREFIX, TYPE_PREFIX, DIR_PREFIX, TREE_PREFIX);
    /** A larger tree is not listed again on every selection: the test stays unsealed. */
    /**
     * Of a test that listed build outputs. Its value never changes: what is there depends on what was built. But such a
     * test can see a class that nothing names, so a new or removed class of its task may not be narrowed away for it.
     */
    static final String OUTPUT_LISTING = DIR_PREFIX + "build";
    static final int MAX_TREE_ENTRIES = 10_000;
    private static final String UNLISTED = "unlisted";
    private static final String SERVICE_DIR = "META-INF/services/";
    private static final String ABSENT = "absent";

    private DynamicAtoms() {}

    public static boolean isDynamic(String atomKey) {
        for (String prefix : PREFIXES) {
            if (atomKey.startsWith(prefix)) return true;
        }
        return false;
    }

    /** The keys of {@link #isDynamic} atoms among those of {@code atoms}. */
    public static List<String> dynamicKeys(Map<String, String> atoms) {
        if (atoms instanceof java.util.SortedMap && ((java.util.SortedMap<String, String>) atoms).comparator() == null) {
            List<String> keys = new ArrayList<>();
            for (String prefix : PREFIXES) {
                keys.addAll(AscendingMaps.keysWithPrefix(atoms, prefix));
            }
            return keys;
        }
        List<String> keys = new ArrayList<>();
        for (String key : atoms.keySet()) {
            if (isDynamic(key)) keys.add(key);
        }
        return keys;
    }

    /** Outcome of resolving one recorded lookup: the atoms to depend on, or why it cannot be tracked. */
    public record Resolution(List<String> atoms, String unsealedReason) {
        static Resolution tracked(String... atoms) {
            return new Resolution(Arrays.asList(atoms), null);
        }

        static Resolution untracked(String reason) {
            return new Resolution(List.of(), reason);
        }
    }

    /** A lookup as written by {@code AxiomProbes}: {@code kind|target|urls|site}. */
    public record Lookup(String kind, String target, String urls, String site) {
        public static Lookup parse(String raw) {
            String[] p = raw.split("\\|", -1);
            if (p.length < 4) return null;
            return new Lookup(p[0], AxiomProbes.decodeField(p[1]), AxiomProbes.decodeField(p[2]), AxiomProbes.decodeField(p[3]));
        }
    }

    /**
     * What a walk of {@code root} that skips tool state directories found outside {@code build}
     * directories: the files {@link RepoIndex} would find by walking {@code root} itself, in no
     * particular order.
     */
    public record SourceFiles(Path root, List<Path> files) {}

    /** Repository source files by file name, built on first use (only when a witness needs it). */
    public static final class RepoIndex {
        private final Path repo;
        private final SourceFiles walked;
        private final boolean classpathTracked;
        private volatile Map<String, List<String>> byFileName;

        public RepoIndex(Path repo) {
            this(repo, null, false);
        }

        public RepoIndex(Path repo, AxiomCanonicalHasher.HashStats stats) {
            this(repo, stats, false);
        }

        /**
         * @param stats the hash of the same tree, or null; when it has the source files of
         *     {@code repo}, they are used instead of walking the repository again
         * @param classpathTracked whether {@code TASK:} atoms hold the content of the jars and resource
         *     directories the tests ran with, that is, whether there is a manifest
         */
        public RepoIndex(Path repo, AxiomCanonicalHasher.HashStats stats, boolean classpathTracked) {
            this.classpathTracked = classpathTracked;
            this.repo = realPath(repo);
            SourceFiles known = stats != null ? stats.sourceFiles() : null;
            this.walked = known != null && known.root().equals(repo) ? known : null;
        }

        Path repo() {
            return repo;
        }

        /** Repo-relative paths ({@code /}-separated, sorted) of source files whose path ends with {@code resourceName}. */
        List<String> sourcesNamed(String resourceName) {
            Map<String, List<String>> byName = byFileName;
            if (byName == null) {
                synchronized (this) {
                    if (byFileName == null) {
                        byFileName = walked != null ? index(walked) : scan(repo);
                    }
                    byName = byFileName;
                }
            }
            String name = resourceName.replace('\\', '/');
            String last = name.substring(name.lastIndexOf('/') + 1);
            List<String> out = new ArrayList<>();
            for (String rel : byName.getOrDefault(last, List.of())) {
                if (rel.equals(name) || rel.endsWith("/" + name)) out.add(rel);
            }
            Collections.sort(out);
            return out;
        }

        /** Source files below a directory {@code dir} (ends with {@code /}) anywhere in the repository, sorted. */
        List<String> sourcesUnder(String dir) {
            sourcesNamed(dir); // fills byFileName
            List<String> out = new ArrayList<>();
            for (List<String> files : byFileName.values()) {
                for (String rel : files) {
                    if (rel.startsWith(dir) || rel.contains("/" + dir)) out.add(rel);
                }
            }
            Collections.sort(out);
            return out;
        }

        private static Map<String, List<String>> index(SourceFiles walked) {
            // A file of the walk is the root plus names: what relativize gives is the rest of its string
            String root = walked.root().toString();
            String prefix = root.endsWith(java.io.File.separator) ? root : root + java.io.File.separator;
            // The lists come out in no particular order; sourcesNamed sorts what it returns
            return walked.files().parallelStream().collect(java.util.stream.Collectors.groupingByConcurrent(
                    file -> file.getFileName().toString(),
                    java.util.stream.Collectors.mapping(
                            file -> {
                                String path = file.toString();
                                String rel = !root.isEmpty() && path.startsWith(prefix)
                                        ? path.substring(prefix.length())
                                        : walked.root().relativize(file).toString();
                                return rel.replace('\\', '/');
                            },
                            java.util.stream.Collectors.toList())));
        }

        private static Map<String, List<String>> scan(Path repo) {
            Map<String, List<String>> map = new HashMap<>();
            try {
                Files.walkFileTree(repo, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        String n = dir.getFileName() != null ? dir.getFileName().toString() : "";
                        return !dir.equals(repo) && (isUntrackedDirName(n) || AxiomCanonicalHasher.isMavenOutputDir(repo, dir))
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        String rel = repo.relativize(file).toString().replace('\\', '/');
                        map.computeIfAbsent(file.getFileName().toString(), k -> new ArrayList<>()).add(rel);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
            }
            return map;
        }
    }

    /** Build outputs and tool state: never a source of truth, and not there before the build runs. */
    private static boolean isUntrackedDirName(String name) {
        return name.equals("build") || name.equals(".git") || name.equals(".gradle") || name.equals(".idea")
                || name.equals(".kotlin") || name.equals("node_modules");
    }

    /** Decides whether {@code lookup} can be tracked and, if so, through which atoms. */
    public static Resolution resolve(Lookup lookup, RepoIndex index) {
        switch (lookup.kind()) {
            case "CLASS": {
                String internalName = normalizeClassLookupInternalName(lookup.target());
                if (internalName == null) return Resolution.tracked();
                return Resolution.tracked("H:" + internalName);
            }
            case "FILE": {
                String rel = trackedPath(index.repo(), Path.of(lookup.target()));
                if (rel == null) {
                    if (lookup.urls().equals(AxiomProbes.LOOKUP_TEMPORARY)) return Resolution.tracked(); // scratch
                    // An absolute path: valueOf reads it from the machine that asks. The digest is of what
                    // the test saw, and its absence or another content here leaves the read untracked
                    if (AxiomProbes.isMachineDescription(lookup.target())
                            && lookup.urls().startsWith(AxiomProbes.SERVED_DIGEST)
                            && sameContent(lookup.urls().substring(AxiomProbes.SERVED_DIGEST.length()),
                                    hashFile(Path.of(lookup.target())))) {
                        return Resolution.tracked(FILE_PREFIX + AxiomProbes.encodeField(lookup.target()));
                    }
                    return Resolution.untracked("FILE_OUTSIDE_REPO");
                }
                if (rel.isEmpty()) return Resolution.untracked("FILE_IN_BUILD_DIR");
                return Resolution.tracked(FILE_PREFIX + AxiomProbes.encodeField(rel));
            }
            case "STAT", "TYPE", "MODE", "DIR", "TREE": {
                List<String> about = Arrays.asList(lookup.urls().split(" "));
                boolean own = about.contains(AxiomProbes.LOOKUP_OWN);
                String rel = trackedPath(index.repo(), Path.of(lookup.target()));
                if (rel == null) return Resolution.tracked(); // the machine's, or a scratch file
                boolean listing = lookup.kind().equals("DIR") || lookup.kind().equals("TREE");
                if (rel.isEmpty()) {
                    // Mostly a test preparing its own output ("not there yet"). A build output that was there
                    // is one the test may have used, and a list of them says which classes there are
                    if (!own && listing && !about.contains(AxiomProbes.LOOKUP_TEMPORARY)) {
                        return Resolution.tracked(OUTPUT_LISTING);
                    }
                    if (!own || !listing && !about.contains(AxiomProbes.LOOKUP_PRESENT)) return Resolution.tracked();
                    return Resolution.untracked(listing ? "DIRECTORY_IN_BUILD_DIR" : "FILE_IN_BUILD_DIR");
                }
                if (own && lookup.kind().equals("MODE")) return Resolution.untracked("FILESYSTEM_METADATA");
                if (lookup.kind().equals("STAT") || lookup.kind().equals("MODE")) {
                    return Resolution.tracked(FILE_PREFIX + AxiomProbes.encodeField(rel));
                }
                String key = lookup.kind() + ":" + AxiomProbes.encodeField(rel);
                boolean[] passedOutputs = {false};
                if (listing && hashDirectory(index.repo(), key, passedOutputs).equals(UNLISTED)) {
                    return own ? Resolution.untracked("DIRECTORY_NOT_TRACKED") : Resolution.tracked();
                }
                // The test saw the outputs below the directory, the atom leaves them out
                return passedOutputs[0] && lookup.kind().equals("TREE")
                        ? Resolution.tracked(key, OUTPUT_LISTING) : Resolution.tracked(key);
            }
            case "RES": {
                String name = lookup.target();
                // Not found (AbsentResources has checked where, or it is the framework's optional data): a source
                // file that appears is seen here, a generated one or one in a new jar only through TASK:
                if (lookup.urls().isBlank() && !index.classpathTracked) {
                    return Resolution.untracked("CLASSPATH_RESOURCE_LOOKUP");
                }
                String reason = untrackedResourceReason(name, lookup.urls(), index, "RESOURCE_HAS_NO_SOURCE_FILE");
                if (reason != null) return Resolution.untracked(reason);
                return Resolution.tracked(RES_PREFIX + AxiomProbes.encodeField(name));
            }
            case "SVC": {
                String name = SERVICE_DIR + lookup.target();
                String reason = untrackedResourceReason(name, lookup.urls(), index, "SERVICE_FILE_GENERATED");
                if (reason != null) return Resolution.untracked(reason);
                return Resolution.tracked(
                        RES_PREFIX + AxiomProbes.encodeField(name),
                        SVC_PREFIX + AxiomProbes.encodeField(lookup.target()));
            }
            default:
                return Resolution.untracked("UNKNOWN_LOOKUP_" + lookup.kind());
        }
    }

    /** @param seen the SHA-256 a test JVM recorded, or {@code absent}; {@code here} the result of {@link #hashFile} */
    private static boolean sameContent(String seen, String here) {
        return seen.equals("absent") ? here.equals(ABSENT) : seen.length() == 64 && seen.startsWith(here);
    }

    /**
     * Normalizes a {@code Class.forName} / {@code ClassLoader.loadClass} target name into a JVM
     * internal class name, unwrapping object-array descriptors ({@code "[Ldemo.CoreKt;"} ->
     * {@code "demo/CoreKt"}). Returns {@code null} for primitive array descriptors ({@code "[I"})
     * which cannot refer to repository classes.
     */
    static String normalizeClassLookupInternalName(String target) {
        if (target == null || target.isEmpty()) return null;
        String s = target;
        if (s.charAt(0) == '[') {
            int i = 0;
            while (i < s.length() && s.charAt(i) == '[') i++;
            if (i >= s.length()) return null;
            if (s.charAt(i) == 'L' && s.endsWith(";") && s.length() > i + 2) {
                s = s.substring(i + 1, s.length() - 1);
            } else {
                // Primitive array descriptor (e.g. "[I", "[[B")
                return null;
            }
        }
        return s.replace('.', '/');
    }

    /**
     * Null if every place {@code name} was served from can be watched: a library outside the
     * repository (trusted like library code), or a copy of a source file in the repository.
     * Otherwise the reason it cannot, {@code noSourceReason} when it only exists as build output.
     */
    private static String untrackedResourceReason(String name, String urls, RepoIndex index, String noSourceReason) {
        List<String> sources = null;
        for (String url : urls.split(" ")) {
            if (url.isBlank()) continue;
            int digestAt = url.indexOf(AxiomProbes.SERVED_DIGEST);
            if (digestAt >= 0) {
                // Packaged in an app: it cannot be told which library or module it came from, so only
                // a source file with the same content makes it trackable
                String digest = url.substring(digestAt + AxiomProbes.SERVED_DIGEST.length());
                if (sources == null) sources = index.sourcesNamed(name);
                boolean same = false;
                for (String source : sources) {
                    // hashFile keeps the first half of the digest
                    if (digest.length() == 64 && digest.startsWith(hashFile(index.repo().resolve(source)))) {
                        same = true;
                        break;
                    }
                }
                if (!same) return noSourceReason;
                continue;
            }
            Path container = containerOf(url);
            if (container == null) return "RESOURCE_URL_UNSUPPORTED";
            String rel = repoRelative(index.repo(), container);
            if (rel == null || isDependencyCache(rel)) continue; // library jar, JDK: trusted
            byte[] served = readUrl(url);
            if (served == null) return "RESOURCE_UNREADABLE";
            if (sources == null) sources = index.sourcesNamed(name);
            boolean hasSource = false;
            for (String source : sources) {
                try {
                    if (Arrays.equals(served, Files.readAllBytes(index.repo().resolve(source)))) {
                        hasSource = true;
                        break;
                    }
                } catch (IOException ignored) {
                }
            }
            if (!hasSource) return noSourceReason;
        }
        return null;
    }

    /** A Gradle user home kept inside the workspace (common on CI): downloaded libraries, not project files. */
    private static boolean isDependencyCache(String rel) {
        for (String segment : rel.split("/")) {
            if (segment.equals(".gradle")) return true;
        }
        return false;
    }

    /**
     * Current value of each given {@code FILE:} / {@code RES:} / {@code SVC:} atom, from the
     * working tree. {@code stats} is the hash of the same tree: it supplies the service files
     * found on that walk and tells which classes are compiled in the repository.
     */
    public static Map<String, String> compute(
            Path repoRoot, Collection<String> atomKeys, AxiomCanonicalHasher.HashStats stats) {
        return compute(new RepoIndex(repoRoot, stats), atomKeys, stats);
    }

    /** As {@link #compute(Path, Collection, AxiomCanonicalHasher.HashStats)}, with an index that already exists. */
    public static Map<String, String> compute(
            RepoIndex index, Collection<String> atomKeys, AxiomCanonicalHasher.HashStats stats) {
        List<String> keys = new ArrayList<>(atomKeys);
        Map<String, List<Path>> serviceFilesByName = new HashMap<>();
        for (String key : keys) {
            if (key.startsWith(SVC_PREFIX)) {
                for (Path f : stats.serviceFiles()) {
                    serviceFilesByName.computeIfAbsent(f.getFileName().toString(), k -> new ArrayList<>()).add(f);
                }
                break;
            }
        }
        // The value of an atom depends on the working tree and on nothing else: all in parallel
        List<String> values = keys.parallelStream()
                .map(key -> valueOf(key, index, stats, serviceFilesByName))
                .collect(java.util.stream.Collectors.toList());
        Map<String, String> out = new TreeMap<>();
        for (int i = 0; i < keys.size(); i++) {
            if (values.get(i) != null) out.put(keys.get(i), values.get(i));
        }
        return out;
    }

    /** The current value of one {@code FILE:} / {@code RES:} / {@code SVC:} atom; null for any other key. */
    private static String valueOf(
            String key, RepoIndex index, AxiomCanonicalHasher.HashStats stats, Map<String, List<Path>> serviceFilesByName) {
        if (key.startsWith(FILE_PREFIX)) {
            Path file = index.repo().resolve(AxiomProbes.decodeField(key.substring(FILE_PREFIX.length())));
            String content = hashFile(file);
            // A link that points elsewhere now, or a file that became a link to the same content
            return file.startsWith(index.repo()) ? withLinkTarget(file, content) : content;
        } else if (key.startsWith(TYPE_PREFIX)) {
            Path file = index.repo().resolve(AxiomProbes.decodeField(key.substring(TYPE_PREFIX.length())));
            return withLinkTarget(file, Files.isDirectory(file) ? "dir" : Files.exists(file) ? "file" : ABSENT);
        } else if (key.startsWith(DIR_PREFIX) || key.startsWith(TREE_PREFIX)) {
            return hashDirectory(index.repo(), key, new boolean[1]);
        } else if (key.startsWith(RES_PREFIX)) {
            String name = AxiomProbes.decodeField(key.substring(RES_PREFIX.length()));
            // The framework also lists directories of its data: any file of the repository in its package counts
            List<String> sources = name.startsWith(AxiomProbes.FRAMEWORK_RESOURCES)
                    ? index.sourcesUnder(AxiomProbes.FRAMEWORK_RESOURCES) : index.sourcesNamed(name);
            if (sources.isEmpty()) {
                return ABSENT;
            }
            StringBuilder digest = new StringBuilder();
            for (String rel : sources) {
                digest.append(rel).append('=').append(hashFile(index.repo().resolve(rel))).append('\n');
            }
            return sha256Hex16(digest.toString().getBytes(StandardCharsets.UTF_8));
        } else if (key.startsWith(SVC_PREFIX)) {
            String service = AxiomProbes.decodeField(key.substring(SVC_PREFIX.length()));
            java.util.TreeSet<String> providers = new java.util.TreeSet<>();
            for (Path f : serviceFilesByName.getOrDefault(service, List.of())) {
                for (String provider : providersIn(f)) {
                    if (stats.atoms().containsKey("H:" + provider.replace('.', '/'))) providers.add(provider);
                }
            }
            return providers.isEmpty()
                    ? ABSENT
                    : sha256Hex16(String.join("\n", providers).getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }

    /** Provider class names in a {@code META-INF/services} file: one per line, {@code #} starts a comment. */
    private static List<String> providersIn(Path serviceFile) {
        List<String> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(serviceFile, StandardCharsets.UTF_8)) {
                int hash = line.indexOf('#');
                String name = (hash < 0 ? line : line.substring(0, hash)).trim();
                if (!name.isEmpty()) out.add(name);
            }
        } catch (IOException | RuntimeException ignored) {
            // unreadable or not text: names no providers
        }
        return out;
    }

    private static String hashFile(Path file) {
        try {
            if (Files.isDirectory(file)) return "dir";
            if (!Files.isRegularFile(file)) return ABSENT;
            return sha256Hex16(Files.readAllBytes(file));
        } catch (IOException e) {
            return ABSENT;
        }
    }

    private static String withLinkTarget(Path file, String content) {
        if (!Files.isSymbolicLink(file)) return content;
        try {
            return content + "@" + sha256Hex16(Files.readSymbolicLink(file).toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return ABSENT;
        }
    }

    /**
     * The value of a {@code DIR:} or {@code TREE:} atom. Build outputs, tool state and
     * the Finder's files are left out: a fresh checkout does not have them.
     */
    private static String hashDirectory(Path repo, String key, boolean[] passedOutputs) {
        if (key.equals(OUTPUT_LISTING)) return "outputs";
        int colon = key.indexOf(':');
        Path dir = repo.resolve(AxiomProbes.decodeField(key.substring(colon + 1)));
        if (!Files.isDirectory(dir)) return hashFile(dir).equals(ABSENT) ? ABSENT : "file";
        List<String> entries = new ArrayList<>();
        boolean recursive = !key.startsWith(DIR_PREFIX);
        try {
            if (!list(repo, dir, dir, recursive, entries, passedOutputs)) return UNLISTED;
        } catch (IOException | RuntimeException e) {
            return UNLISTED;
        }
        Collections.sort(entries);
        return sha256Hex16(String.join("\n", entries).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * False when the tree is too large, or continues elsewhere through a link.
     *
     * @param passedOutputs set when a directory of build outputs was left out
     */
    private static boolean list(Path repo, Path root, Path dir, boolean recursive, List<String> out, boolean[] passedOutputs)
            throws IOException {
        try (var children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (name.equals(".DS_Store")) continue;
                BasicFileAttributes attrs = Files.readAttributes(child, BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                boolean directory = attrs.isDirectory() || attrs.isSymbolicLink() && Files.isDirectory(child);
                if (directory && (isUntrackedDirName(name) || AxiomCanonicalHasher.isMavenOutputDir(repo, child))) {
                    passedOutputs[0] |= name.equals("build") || !isUntrackedDirName(name);
                    continue;
                }
                if (recursive && directory && attrs.isSymbolicLink()) return false;
                if (out.size() >= MAX_TREE_ENTRIES) return false;
                out.add(AxiomProbes.encodeField(root.relativize(child).toString().replace('\\', '/'))
                        + (directory ? "/" : "") + (attrs.isSymbolicLink() ? "@" : ""));
                if (recursive && directory && !list(repo, root, child, true, out, passedOutputs)) return false;
            }
        }
        return true;
    }

    /**
     * {@code /}-separated path of {@code file} below {@code repo}, by the name the test used: a link on
     * the way may point elsewhere later. {@code "."} for the repository itself, empty for build outputs
     * and tool state, null outside the repository.
     */
    private static String trackedPath(Path repo, Path file) {
        Path abs = file.toAbsolutePath().normalize();
        Path real = realPath(abs);
        if (!real.startsWith(repo)) return null;
        String target = repo.relativize(real).toString().replace('\\', '/');
        if (hasUntrackedSegment(repo, target)) return "";
        String rel = target;
        if (!abs.equals(real)) {
            for (Path dir = abs; dir != null; dir = dir.getParent()) {
                try {
                    if (Files.exists(dir) && dir.toRealPath().equals(repo)) {
                        rel = dir.relativize(abs).toString().replace('\\', '/');
                    }
                } catch (IOException unreadable) {
                    break;
                }
            }
            if (hasUntrackedSegment(repo, rel)) return "";
        }
        return rel.isEmpty() ? "." : rel;
    }

    /** {@code /}-separated path of {@code file} relative to {@code repo}, or null if it is outside. */
    private static String repoRelative(Path repo, Path file) {
        Path real = realPath(file);
        if (!real.startsWith(repo) || real.equals(repo)) return null;
        return repo.relativize(real).toString().replace('\\', '/');
    }

    private static boolean hasUntrackedSegment(Path repo, String rel) {
        Path dir = repo;
        for (String segment : rel.split("/")) {
            dir = dir.resolve(segment);
            if (isUntrackedDirName(segment) || AxiomCanonicalHasher.isMavenOutputDir(repo, dir)) return true;
        }
        return false;
    }

    /** Resolves symlinks for the part of the path that exists ({@code /tmp} vs {@code /private/tmp}). */
    private static Path realPath(Path p) {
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

    /** The directory entry or jar file a {@code file:} / {@code jar:file:} URL points into; null for other schemes. */
    private static Path containerOf(String url) {
        try {
            String u = url;
            if (u.startsWith("jar:")) {
                int bang = u.indexOf("!/");
                u = u.substring(4, bang < 0 ? u.length() : bang);
            }
            if (!u.startsWith("file:")) return null;
            return Path.of(URI.create(u));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static byte[] readUrl(String url) {
        try (InputStream in = URI.create(url).toURL().openStream()) {
            return in.readAllBytes();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String sha256Hex16(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xF, 16)).append(Character.forDigit(d[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
