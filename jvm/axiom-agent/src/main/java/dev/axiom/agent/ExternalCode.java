package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.io.File;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tells classes of downloaded artifacts (jars in Gradle's caches or the local Maven repository)
 * from everything else.
 *
 * <p>No atom of the golden store is ever computed from such a class: {@code axiom snapshot} hashes
 * the repository's classes, and the content of each external jar on a test task's classpath into
 * that task's {@code TASK:} atom, which selects every test of the task when it changes. Recording
 * which library methods a test ran therefore selects nothing, and instrumenting them is most of
 * what a capture of Compose or Robolectric tests costs.
 *
 * <p>Whatever cannot be shown to come from one of these directories is {@link Origin#UNKNOWN} and
 * is instrumented in full.
 */
final class ExternalCode {

    enum Origin {
        /** Possibly the repository's own code. */
        UNKNOWN,
        /** A library jar. */
        LIBRARY,
        /** Robolectric's {@code android-all} jar: the Android framework. */
        ANDROID_FRAMEWORK
    }

    private final List<String> roots;
    private final ConcurrentHashMap<String, Origin> byJar = new ConcurrentHashMap<>();

    private ExternalCode(List<String> roots) {
        this.roots = roots;
    }

    /**
     * @param rootsB64 Base64URL of the cache directories, one per line (the {@code extB64} agent
     *     option); null or unusable: every class is instrumented in full, as without the option
     */
    static ExternalCode of(String rootsB64) {
        if (rootsB64 == null || rootsB64.isBlank()) return null;
        try {
            List<String> roots = new ArrayList<>();
            for (String line : new String(Base64.getUrlDecoder().decode(rootsB64), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || !Path.of(line).isAbsolute()) continue;
                addRoot(roots, Path.of(line).normalize());
                try {
                    addRoot(roots, Path.of(line).toRealPath());
                } catch (java.io.IOException notThere) {
                    // nothing is loaded from it either
                }
            }
            return roots.isEmpty() ? null : new ExternalCode(roots);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void addRoot(List<String> roots, Path root) {
        String dir = root.toString().replace(File.separatorChar, '/') + "/";
        // A cache below a build directory: its jars could be taken for the repository's build outputs
        if (root.getNameCount() > 0 && !dir.contains("/build/") && !roots.contains(dir)) roots.add(dir);
    }

    Origin originOf(ClassLoader loader, String className, ProtectionDomain domain) {
        try {
            String location = null;
            CodeSource source = domain == null ? null : domain.getCodeSource();
            if (source != null && source.getLocation() != null) {
                location = source.getLocation().toString();
            } else if (isRobolectricSandbox(loader)) {
                // It defines classes without a code source, from the bytes of this resource
                URL url = loader.getResource(className + ".class");
                if (url != null) location = url.toString();
            }
            return location == null ? Origin.UNKNOWN : originOf(location);
        } catch (RuntimeException e) {
            return Origin.UNKNOWN;
        }
    }

    /** Robolectric's own sandbox loader, or a loader of Robolectric's that extends it ({@code SdkSandboxClassLoader}). */
    private static boolean isRobolectricSandbox(ClassLoader loader) {
        if (loader == null) return false;
        for (Class<?> c = loader.getClass(); c != null; c = c.getSuperclass()) {
            String name = c.getName();
            if (!name.startsWith("org.robolectric.")) return false;
            if ("org.robolectric.internal.bytecode.SandboxClassLoader".equals(name)) return true;
        }
        return false;
    }

    /** @param location {@code file:/x/a.jar} or {@code jar:file:/x/a.jar!/com/foo/Bar.class} */
    Origin originOf(String location) {
        String jar = location;
        if (jar.startsWith("jar:")) {
            int bang = jar.indexOf("!/");
            if (bang < 0) return Origin.UNKNOWN;
            jar = jar.substring(4, bang);
        }
        if (!jar.startsWith("file:") || !jar.endsWith(".jar")) return Origin.UNKNOWN;
        return byJar.computeIfAbsent(jar, this::classify);
    }

    private Origin classify(String jarUrl) {
        String path = Path.of(URI.create(jarUrl)).normalize().toString().replace(File.separatorChar, '/');
        for (String root : roots) {
            if (!path.startsWith(root)) continue;
            if (path.contains("/org/robolectric/android-all")) return Origin.ANDROID_FRAMEWORK;
            // What a transform left in the cache can be made from a build output of the repository, and a
            // manifest row reused from an earlier build still names the old copy: the snapshot looks into
            // these jars. A download or an artifact in Maven local keeps its path, and TASK: its content
            if (!path.contains("/modules-2/files-") && !path.contains("/.m2/repository/")) AxiomProbes.externalJar(path);
            return Origin.LIBRARY;
        }
        return Origin.UNKNOWN;
    }
}
