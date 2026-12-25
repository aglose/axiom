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
 *       directory. Files elsewhere (the machine, generated outputs) cannot be re-hashed before
 *       the build runs, so the test stays unsealed.</li>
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
    private static final String SERVICE_DIR = "META-INF/services/";
    private static final String ABSENT = "absent";

    private DynamicAtoms() {}

    public static boolean isDynamic(String atomKey) {
        return atomKey.startsWith(FILE_PREFIX) || atomKey.startsWith(RES_PREFIX) || atomKey.startsWith(SVC_PREFIX);
    }

    /** The {@code FILE:} / {@code RES:} / {@code SVC:} keys among those of {@code atoms}. */
    public static List<String> dynamicKeys(Map<String, String> atoms) {
        if (atoms instanceof java.util.SortedMap && ((java.util.SortedMap<String, String>) atoms).comparator() == null) {
            List<String> keys = new ArrayList<>();
            for (String prefix : new String[] {FILE_PREFIX, RES_PREFIX, SVC_PREFIX}) {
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
                        return !dir.equals(repo) && isUntrackedDirName(n)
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
                String rel = repoRelative(index.repo(), Path.of(lookup.target()));
                if (rel == null) {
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
                if (lookup.urls().startsWith(AxiomProbes.SERVED_DIGEST)
                        && !sameContent(lookup.urls().substring(AxiomProbes.SERVED_DIGEST.length()),
                                hashFile(Path.of(lookup.target())))) {
                    return Resolution.untracked("FILE_CHANGED_DURING_CAPTURE");
                }
                if (hasUntrackedSegment(rel)) return Resolution.untracked("FILE_IN_BUILD_DIR");
                return Resolution.tracked(FILE_PREFIX + AxiomProbes.encodeField(rel));
            }
            case "RES": {
                String name = lookup.target();
                // Not found (the framework's optional data): a source file that appears is seen here, a
                // generated one or one in a new jar only through TASK:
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
            return hashFile(index.repo().resolve(AxiomProbes.decodeField(key.substring(FILE_PREFIX.length()))));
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

    /** {@code /}-separated path of {@code file} relative to {@code repo}, or null if it is outside. */
    private static String repoRelative(Path repo, Path file) {
        Path real = realPath(file);
        if (!real.startsWith(repo) || real.equals(repo)) return null;
        return repo.relativize(real).toString().replace('\\', '/');
    }

    private static boolean hasUntrackedSegment(String rel) {
        for (String segment : rel.split("/")) {
            if (isUntrackedDirName(segment)) return true;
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
