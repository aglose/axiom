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

    /** Repository source files by file name, built on first use (only when a witness needs it). */
    public static final class RepoIndex {
        private final Path repo;
        private Map<String, List<String>> byFileName;

        public RepoIndex(Path repo) {
            this.repo = realPath(repo);
        }

        Path repo() {
            return repo;
        }

        /** Repo-relative paths ({@code /}-separated, sorted) of source files whose path ends with {@code resourceName}. */
        synchronized List<String> sourcesNamed(String resourceName) {
            if (byFileName == null) {
                byFileName = scan(repo);
            }
            String name = resourceName.replace('\\', '/');
            String last = name.substring(name.lastIndexOf('/') + 1);
            List<String> out = new ArrayList<>();
            for (String rel : byFileName.getOrDefault(last, List.of())) {
                if (rel.equals(name) || rel.endsWith("/" + name)) out.add(rel);
            }
            Collections.sort(out);
            return out;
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
            case "CLASS":
                return Resolution.tracked("H:" + lookup.target().replace('.', '/'));
            case "FILE": {
                String rel = repoRelative(index.repo(), Path.of(lookup.target()));
                if (rel == null) return Resolution.untracked("FILE_OUTSIDE_REPO");
                if (hasUntrackedSegment(rel)) return Resolution.untracked("FILE_IN_BUILD_DIR");
                return Resolution.tracked(FILE_PREFIX + AxiomProbes.encodeField(rel));
            }
            case "RES": {
                String name = lookup.target();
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

    /**
     * Null if every place {@code name} was served from can be watched: a library outside the
     * repository (trusted like library code), or a copy of a source file in the repository.
     * Otherwise the reason it cannot, {@code noSourceReason} when it only exists as build output.
     */
    private static String untrackedResourceReason(String name, String urls, RepoIndex index, String noSourceReason) {
        List<String> sources = null;
        for (String url : urls.split(" ")) {
            if (url.isBlank()) continue;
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
        Map<String, String> out = new TreeMap<>();
        RepoIndex index = new RepoIndex(repoRoot);
        Map<String, List<Path>> serviceFilesByName = null;
        for (String key : atomKeys) {
            if (key.startsWith(FILE_PREFIX)) {
                out.put(key, hashFile(index.repo().resolve(AxiomProbes.decodeField(key.substring(FILE_PREFIX.length())))));
            } else if (key.startsWith(RES_PREFIX)) {
                List<String> sources = index.sourcesNamed(AxiomProbes.decodeField(key.substring(RES_PREFIX.length())));
                if (sources.isEmpty()) {
                    out.put(key, ABSENT);
                    continue;
                }
                StringBuilder digest = new StringBuilder();
                for (String rel : sources) {
                    digest.append(rel).append('=').append(hashFile(index.repo().resolve(rel))).append('\n');
                }
                out.put(key, sha256Hex16(digest.toString().getBytes(StandardCharsets.UTF_8)));
            } else if (key.startsWith(SVC_PREFIX)) {
                if (serviceFilesByName == null) {
                    serviceFilesByName = new HashMap<>();
                    for (Path f : stats.serviceFiles()) {
                        serviceFilesByName.computeIfAbsent(f.getFileName().toString(), k -> new ArrayList<>()).add(f);
                    }
                }
                String service = AxiomProbes.decodeField(key.substring(SVC_PREFIX.length()));
                java.util.TreeSet<String> providers = new java.util.TreeSet<>();
                for (Path f : serviceFilesByName.getOrDefault(service, List.of())) {
                    for (String provider : providersIn(f)) {
                        if (stats.atoms().containsKey("H:" + provider.replace('.', '/'))) providers.add(provider);
                    }
                }
                out.put(key, providers.isEmpty()
                        ? ABSENT
                        : sha256Hex16(String.join("\n", providers).getBytes(StandardCharsets.UTF_8)));
            }
        }
        return out;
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
