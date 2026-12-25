package dev.axiom.hash;

import dev.axiom.boot.AxiomProbes;
import dev.axiom.runner.AxiomRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Decides whether a resource that a test looked for and did not find can turn up only where a
 * selection sees it: in an entry of the test task's classpath, whose content is in {@code TASK:}.
 * The {@code RES:} atom adds the source files of the repository. Whatever is not certain, and every
 * lookup without a manifest, keeps the test unsealed.
 */
public final class AbsentResources {

    private final TaskEnvironments.ManifestContext context;
    private final Map<String, AxiomRunner.ModuleClasspath> rowsByTask = new HashMap<>();
    // Many tests ask the same, for example all that use a class whose initialiser looks for the resource
    private final Map<Jvm, Boolean> classpaths = new ConcurrentHashMap<>();
    private final Map<Name, Boolean> written = new ConcurrentHashMap<>();
    private final Map<String, Places> places = new ConcurrentHashMap<>();
    private final Map<Path, Boolean> withoutLinks = new ConcurrentHashMap<>();
    private final Map<Path, Optional<Jar>> jars = new ConcurrentHashMap<>();

    /** A JVM of a task, by what {@link #tracked} is given. */
    private record Jvm(Path witnessFile, String digest, String task) {}

    private record Name(String task, String name) {}

    /** Where a build can have written a resource of a task since its tests ran. */
    private record Places(List<Path> dirs, List<Jar> jars) {}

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
     * @param witnessFile the file with the lookup; how its JVM was started is written next to it
     * @param digest names that JVM's class path and options
     * @param tasks the {@link TaskEnvironments#dirAndTaskKey} of every task that recorded the test
     */
    public boolean tracked(Path witnessFile, String digest, String name, Set<String> tasks) {
        if (tasks.isEmpty() || !isFileName(name)) return false;
        for (String task : tasks) {
            AxiomRunner.ModuleClasspath row = rowsByTask.get(task);
            if (row == null || !classpaths.computeIfAbsent(new Jvm(witnessFile, digest, task),
                    k -> sameClasspath(Path.of(witnessFile + AxiomProbes.CLASSPATH_SUFFIX + digest), row))) {
                return false;
            }
            // Written since: the baseline would take it for what the test saw
            if (written.computeIfAbsent(new Name(task, name), k -> isInBuildOutput(task, row, name))) return false;
        }
        return true;
    }

    private boolean isInBuildOutput(String task, AxiomRunner.ModuleClasspath row, String name) {
        Places places = this.places.computeIfAbsent(task, k -> placesOf(row));
        for (Path dir : places.dirs()) {
            if (Files.exists(dir.resolve(name))) return true;
        }
        for (Jar jar : places.jars()) {
            if (jar.files().contains(name)) return true;
        }
        return false;
    }

    private Places placesOf(AxiomRunner.ModuleClasspath row) {
        List<Path> dirs = new ArrayList<>();
        List<Jar> files = new ArrayList<>();
        for (String entry : row.rawEntries()) {
            TaskEnvironments.ManifestContext.EntryInfo info = context.entryInfo(entry);
            if (info == null || isInGradleStore(info.realPath())) continue;
            if (info.isDirectory()) dirs.add(info.realPath());
            Jar jar = info.isRegularFile() ? jar(info.realPath()) : null;
            if (jar != null && !jar.files().isEmpty()) files.add(jar);
        }
        return new Places(dirs, files);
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

    /**
     * Whether the JVM looked in the entries of {@code row} and nowhere else, so that {@code TASK:} covers
     * every place. Only what is understood passes.
     */
    private boolean sameClasspath(Path started, AxiomRunner.ModuleClasspath row) {
        List<String> lines;
        try {
            lines = Files.readAllLines(started, StandardCharsets.UTF_8).stream().map(AxiomProbes::decodeField).toList();
        } catch (IOException | RuntimeException e) {
            return false;
        }
        int options = lines.indexOf(AxiomProbes.JVM_OPTIONS);
        if (options <= 0) return false;
        try {
            Set<Path> searched = new HashSet<>();
            for (String entry : lines.subList(0, options)) searched.add(TaskEnvironments.realPath(Path.of(entry)));
            Set<Path> known = new HashSet<>();
            for (String entry : row.rawEntries()) {
                TaskEnvironments.ManifestContext.EntryInfo info = context.entryInfo(entry);
                // One that the JVM did not have was made or added since: the baseline would take it for what the test saw
                if (info == null || !searched.contains(info.realPath())) return false;
                if (info.isDirectory() && (isCheckedIn(info)
                        || !withoutLinks.computeIfAbsent(info.realPath(), AbsentResources::hasNoLinkedDirectory))) {
                    return false;
                }
                known.add(info.realPath());
            }
            // Jars that are not there yet: their appearance changes TASK: too. Gradle leaves missing directories out
            for (String entry : row.missingEntries()) known.add(TaskEnvironments.realPath(Path.of(entry)));
            for (Path entry : searched) {
                if (!known.contains(entry) && !isGradles(entry, known)) return false;
                if (Files.isRegularFile(entry) && namesUnlisted(entry, known)) return false;
            }
            Set<Path> taskAgents = new HashSet<>();
            for (String arg : row.expandedJvmArgs()) {
                if (arg.startsWith(AxiomProbes.JAVA_AGENT)) taskAgents.add(agentJar(arg, row.workingDir()));
            }
            for (String option : lines.subList(options + 1, lines.size())) {
                boolean understood = option.startsWith(AxiomProbes.JAVA_AGENT)
                        ? isKnownAgent(option, taskAgents) && !namesUnlisted(agentJar(option, null), known)
                        : isHarmless(option);
                if (!understood) return false;
            }
            return true;
        } catch (RuntimeException notAPath) {
            return false;
        }
    }

    /** A directory of sources: ordinary builds have none on the class path, so none is trusted. */
    private static boolean isCheckedIn(TaskEnvironments.ManifestContext.EntryInfo info) {
        return info.kind() == TaskEnvironments.EntryKind.REPO_FULL_CONTENT && !("/" + info.relPath()).contains("/build/");
    }

    /** The class loader follows a link to a directory, the hash of the directory does not. */
    private static boolean hasNoLinkedDirectory(Path dir) {
        try (Stream<Path> files = Files.find(dir, Integer.MAX_VALUE,
                (p, attributes) -> attributes.isSymbolicLink() && !Files.isRegularFile(p))) {
            return files.findAny().isEmpty();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * What Gradle itself puts on the class path: the jar of its worker, and for a build without a JUnit Platform
     * launcher the jars that belong to the one it lends. The manifest only has that launcher.
     */
    private static boolean isGradles(Path entry, Set<Path> known) {
        if (GRADLE_WORKER.matcher(slashes(entry)).find()) return true;
        Matcher lent = LENT_BY_GRADLE.matcher(slashes(entry));
        return lent.find() && known.contains(entry.resolveSibling("junit-platform-launcher-" + lent.group(1)));
    }

    private static final Pattern LENT_BY_GRADLE = Pattern.compile("/lib/plugins/junit-platform-(?:commons|engine)-([0-9][^/]*\\.jar)$");

    private static final Pattern GRADLE_WORKER = Pattern.compile("/caches/[^/]+/workerMain/gradle-worker\\.jar$");

    /** Gradle's store of downloads and its transforms of them: each file has a directory of its own, named by a hash. */
    private static boolean isInGradleStore(Path entry) {
        return GRADLE_STORE.matcher(slashes(entry)).find();
    }

    private static final Pattern GRADLE_STORE =
            Pattern.compile("/modules-2/files-2\\.1/|/caches/([^/]+/transforms|transforms-[0-9]+/files-2\\.1)/[0-9a-f]{32}/");

    private static String slashes(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static Path agentJar(String option, Path workingDir) {
        String jar = option.substring(AxiomProbes.JAVA_AGENT.length());
        int eq = jar.indexOf('=');
        Path path = Path.of(eq < 0 ? jar : jar.substring(0, eq));
        return TaskEnvironments.realPath(workingDir == null ? path : workingDir.resolve(path));
    }

    /**
     * The jar of an agent is on the class path too, and an agent can add more. Known not to are Axiom's, JaCoCo's,
     * and a downloaded one without options, such as Mockito's, whose jar is in {@code TASK:} because the task names it.
     */
    private boolean isKnownAgent(String option, Set<Path> taskAgents) {
        Path file = agentJar(option, null);
        Jar jar = jar(file);
        if (jar == null || !jar.bootClassPath().isBlank()) return false;
        return jar.agent().equals("dev.axiom.agent.AxiomAgent") || jar.agent().startsWith("org.jacoco.agent.rt.")
                || option.indexOf('=') < 0 && taskAgents.contains(file) && isInGradleStore(file);
    }

    /** Whether a JVM option certainly adds no place to look for resources. */
    static boolean isHarmless(String option) {
        if (option.startsWith("-D")) {
            return UNSAFE_PROPERTIES.stream().noneMatch(option.substring(2)::startsWith);
        }
        return HARMLESS_OPTIONS.matcher(option).matches();
    }

    private static final List<String> UNSAFE_PROPERTIES =
            List.of("jdk.module.", "jdk.boot.", "sun.boot.", "java.home", "java.system.class.loader");
    // The JVM replaces a -XX:VMOptionsFile by the options in it, and -XX:Flags only holds other -XX options
    private static final Pattern HARMLESS_OPTIONS = Pattern.compile("-XX:(?!VMOptionsFile).*"
            + "|-X(m[snx]|ss)[0-9].*|-X(int|comp|mixed|batch|rs|debug|future|noverify|noclassgc|diag|internalversion)"
            + "|-X(log|check|verify|share)(:.*)?|-Xrunjdwp:.*|-agentlib:jdwp=?"
            + "|-(ea|da|enableassertions|disableassertions)(:.*)?|-(esa|dsa|enablesystemassertions|disablesystemassertions)"
            + "|-(server|client|showversion)|-verbose(:.*)?"
            + "|--(add-opens|add-exports|add-reads|add-modules|limit-modules|enable-native-access|illegal-native-access"
            + "|illegal-access|illegal-final-field-mutation|enable-final-field-mutation|sun-misc-unsafe-memory-access"
            + "|finalization)=.*|--enable-preview");

    /** Whether the {@code Class-Path} of a jar adds something to the class path that {@code TASK:} does not have. */
    private boolean namesUnlisted(Path file, Set<Path> known) {
        Jar jar = jar(file);
        if (jar == null) return true;
        if (jar.classPath().isBlank()) return false;
        for (String url : jar.classPath().trim().split("\\s+")) {
            try {
                Path named = TaskEnvironments.realPath(Path.of(file.toUri().resolve(url)));
                if (!known.contains(named) && !isInGradleStore(named)) return true;
            } catch (RuntimeException notAFile) {
                return true;
            }
        }
        return false;
    }

    /**
     * What matters of a jar; missing attributes are empty.
     *
     * @param files the names that are no classes, without the directories for newer JDKs; none for a download,
     *     which does not change
     */
    private record Jar(String classPath, String bootClassPath, String agent, Set<String> files) {}

    /** Null if it cannot be read. */
    private Jar jar(Path path) {
        return jars.computeIfAbsent(path, p -> {
            try (JarFile file = new JarFile(p.toFile(), false)) {
                Manifest manifest = file.getManifest();
                Attributes main = manifest == null ? new Attributes() : manifest.getMainAttributes();
                return Optional.of(new Jar(attribute(main, "Class-Path"), attribute(main, "Boot-Class-Path"),
                        attribute(main, "Premain-Class"), isInGradleStore(p) ? Set.of() : file.stream()
                                .map(e -> NEWER_JDKS.matcher(e.getName()).replaceFirst(""))
                                .filter(name -> !name.endsWith(".class") && !name.endsWith("/"))
                                .collect(Collectors.toSet())));
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    private static final Pattern NEWER_JDKS = Pattern.compile("^META-INF/versions/[0-9]+/");

    private static String attribute(Attributes attributes, String name) {
        String value = attributes.getValue(name);
        return value == null ? "" : value;
    }
}
