package dev.axiom.hash;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.runner.AxiomRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Decides whether a resource that a test looked for and did not find can turn up only where a
 * selection sees it: in an entry of the test task's classpath, whose content is in {@code TASK:}.
 * The {@code RES:} atom adds the source files of the repository. Whatever is not certain, and every
 * lookup without a manifest, keeps the test unsealed.
 */
public final class AbsentResources {

    private final TaskEnvironments.ManifestContext context;
    private final Map<String, AxiomRunner.ModuleClasspath> rowsByTask = new HashMap<>();
    private final Map<String, Boolean> classpaths = new ConcurrentHashMap<>();
    private final Map<Path, Boolean> jars = new ConcurrentHashMap<>();

    public AbsentResources(TaskEnvironments.ManifestContext context, Map<String, AxiomRunner.ModuleClasspath> rows) {
        this.context = context;
        for (AxiomRunner.ModuleClasspath row : rows.values()) {
            if (row.moduleDir() == null) continue;
            String task = TaskEnvironments.dirAndTaskKey(row.moduleDir(), row.taskName());
            // Two rows for one task: it cannot be told which one ran
            if (rowsByTask.containsKey(task)) rowsByTask.put(task, null);
            else rowsByTask.put(task, row);
        }
    }

    /**
     * @param witnessFile the file with the lookup; the class path of its JVM is written next to it
     * @param digest names that class path
     * @param tasks the {@link TaskEnvironments#dirAndTaskKey} of every task that recorded the test
     */
    public boolean tracked(Path witnessFile, String digest, String name, Set<String> tasks) {
        if (tasks.isEmpty() || !isFileName(name)) return false;
        for (String task : tasks) {
            AxiomRunner.ModuleClasspath row = rowsByTask.get(task);
            if (row == null || !classpaths.computeIfAbsent(witnessFile + "\0" + digest + "\0" + task,
                    k -> sameClasspath(Path.of(witnessFile + AxiomProbes.CLASSPATH_SUFFIX + digest), row))) {
                return false;
            }
            // Written since: the baseline would take it for what the test saw
            for (String entry : row.rawEntries()) {
                TaskEnvironments.ManifestContext.EntryInfo info = context.entryInfo(entry);
                if (info != null && info.isDirectory() && Files.exists(info.realPath().resolve(name))) return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code name} can only be a file whose name and content are part of {@code TASK:}. That leaves
     * out directories (empty ones are not hashed), classes (a new one can be narrowed to the tests that use
     * it), Kotlin module files (never hashed) and names that a class loader may read as another path.
     */
    static boolean isFileName(String name) {
        if (name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) return false;
        for (String segment : name.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        }
        String file = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return file.indexOf('.') > 0 && !file.endsWith(".") && !file.endsWith(".class")
                && !file.endsWith(".kotlin_module") && !file.equals("manifest.mf");
    }

    /** Whether the JVM looked nowhere in the repository that is not an entry of {@code row}. */
    private boolean sameClasspath(Path listed, AxiomRunner.ModuleClasspath row) {
        Set<Path> known = new HashSet<>();
        for (String entry : row.rawEntries()) {
            TaskEnvironments.ManifestContext.EntryInfo info = context.entryInfo(entry);
            if (info == null) return false;
            // A checked-in directory may continue elsewhere through a link, which its hash does not follow
            if (info.isDirectory() && info.kind() == TaskEnvironments.EntryKind.REPO_FULL_CONTENT
                    && !("/" + info.relPath()).contains("/build/")) {
                return false;
            }
            known.add(info.realPath());
        }
        // Jars that are not there yet: their appearance changes TASK: too. Gradle leaves missing directories out
        for (String entry : row.missingEntries()) known.add(TaskEnvironments.realPath(Path.of(entry)));
        try {
            List<String> entries = Files.readAllLines(listed, StandardCharsets.UTF_8);
            if (entries.isEmpty()) return false;
            for (String entry : entries) {
                if (unlisted(TaskEnvironments.realPath(Path.of(AxiomProbes.decodeField(entry))), known)) return false;
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
        for (Path entry : known) {
            if (Files.isRegularFile(entry) && !jars.computeIfAbsent(entry, AbsentResources::namesNoOtherJar)
                    && namesUnlisted(entry, known)) {
                return false;
            }
        }
        return true;
    }

    /** In the repository, but not a downloaded library and not an entry of the task. */
    private boolean unlisted(Path entry, Set<Path> known) {
        return !known.contains(entry) && entry.startsWith(context.realRepo())
                && !TaskEnvironments.isWorkspaceGradleCache(context.realRepo().relativize(entry).toString());
    }

    private static boolean namesNoOtherJar(Path jar) {
        String classPath = classPathOf(jar);
        return classPath != null && classPath.isBlank();
    }

    /** Whether the {@code Class-Path} of a jar adds something to the class path that {@code TASK:} does not have. */
    private boolean namesUnlisted(Path jar, Set<Path> known) {
        String classPath = classPathOf(jar);
        if (classPath == null) return true;
        for (String url : classPath.trim().split("\\s+")) {
            try {
                if (unlisted(TaskEnvironments.realPath(Path.of(jar.toUri().resolve(url))), known)) return true;
            } catch (RuntimeException notAFile) {
                return true;
            }
        }
        return false;
    }

    /** The {@code Class-Path} attribute, empty without one; null if the jar cannot be read. */
    private static String classPathOf(Path jar) {
        try (JarFile file = new JarFile(jar.toFile(), false)) {
            Manifest manifest = file.getManifest();
            String value = manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            return value == null ? "" : value;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
