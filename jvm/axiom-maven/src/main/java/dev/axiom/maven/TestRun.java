package dev.axiom.maven;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.apache.maven.toolchain.ToolchainManager;

/**
 * One Surefire or Failsafe execution of one module: a "test task" to {@code axiom}, with a row of its own in
 * the manifest.
 *
 * @param name for example {@code test@default-test} or {@code integration-test@default}
 * @param unsupported why Axiom cannot select its tests, or null
 */
record TestRun(String module, String name, Path testClasses, List<String> includes, List<String> excludes,
        String unsupported) {

    private static final Set<String> ENGINES = Set.of(
            "org.junit.jupiter.engine.JupiterTestEngine", "org.junit.vintage.engine.VintageTestEngine",
            "com.tngtech.archunit.junit.internal.ArchUnitTestEngine", "com.tngtech.archunit.junit.ArchUnitTestEngine");
    private static final String ENGINE_SERVICE = "META-INF/services/org.junit.platform.engine.TestEngine";
    private static final Map<Path, List<String>> ENGINES_OF_JAR = new ConcurrentHashMap<>();

    String path() {
        return module + ":" + name;
    }

    static boolean isTestGoal(MojoExecution execution) {
        return "org.apache.maven.plugins".equals(execution.getGroupId())
                && ("maven-surefire-plugin".equals(execution.getArtifactId()) && "test".equals(execution.getGoal())
                    || "maven-failsafe-plugin".equals(execution.getArtifactId()) && "integration-test".equals(execution.getGoal()));
    }

    static String nameOf(MojoExecution execution) {
        return execution.getGoal() + "@" + execution.getExecutionId();
    }

    static TestRun of(String module, MojoExecution execution, Params params, List<Path> classpath) {
        Path testClasses = params.file("testClassesDirectory").toPath();
        List<String> includes = patterns(params, "includes", "includesFile");
        if (includes.isEmpty()) includes = Arrays.asList((String[]) params.call("getDefaultIncludes"));
        List<String> excludes = patterns(params, "excludes", "excludesFile");
        if (excludes.isEmpty()) excludes = List.of("**/*$*"); // Surefire's own default
        String reason = null;
        var all = new ArrayList<>(includes);
        all.addAll(excludes);
        if (all.stream().anyMatch(p -> p.contains("%") || p.contains("!") || p.contains("#"))) {
            reason = "has include or exclude patterns with %, ! or #";
        } else if (!params.strings("dependenciesToScan").isEmpty()) {
            reason = "runs tests from dependencies (dependenciesToScan)";
        } else if (!params.strings("suiteXmlFiles").isEmpty()) {
            reason = "runs TestNG suite files";
        }
        if (reason == null) reason = unsupportedFramework(classpath, testClasses);
        var run = new TestRun(module, nameOf(execution), testClasses, classFiles(includes), classFiles(excludes), reason);
        if (reason == null) reason = run.testsOutsideThePatterns();
        return reason == null ? run : new TestRun(module, run.name, testClasses, run.includes, run.excludes, reason);
    }

    private static List<String> patterns(Params params, String list, String file) {
        var patterns = new ArrayList<>(params.strings(list));
        if (params.find(file) instanceof File f) {
            try {
                for (String line : Files.readAllLines(f.toPath())) {
                    if (!line.isBlank() && !line.trim().startsWith("#")) patterns.add(line.trim());
                }
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read " + f + ", the " + file + " of the tests", e);
            }
        }
        return patterns;
    }

    /** Surefire's patterns name source files or classes: turns them into patterns for class files, as Surefire does. */
    private static List<String> classFiles(List<String> patterns) {
        return patterns.stream().map(p -> {
            String s = p.endsWith(".java") ? p.substring(0, p.length() - 5) + ".class" : p;
            if (s.endsWith(".class")) s = s.substring(0, s.length() - 6).replace('.', '/') + ".class";
            else if (s.endsWith(".*")) s = s.contains("/") ? s : s.substring(0, s.length() - 2).replace('.', '/') + ".*";
            else s = (s.contains("/") ? s : s.replace('.', '/')) + ".class";
            return s.startsWith("**/") ? s : "**/" + s;
        }).toList();
    }

    private static String unsupportedFramework(List<Path> classpath, Path testClasses) {
        boolean junit = false;
        var others = new HashSet<String>();
        for (Path entry : classpath) {
            String jar = entry.getFileName().toString();
            if (jar.startsWith("testng-")) return "uses TestNG";
            junit |= jar.startsWith("junit-4") || jar.startsWith("junit-dep-4") || jar.startsWith("junit-jupiter-api-")
                    || jar.startsWith("junit-platform-engine-");
            for (String engine : enginesOf(entry)) {
                if (!ENGINES.contains(engine)) others.add(engine);
            }
        }
        if (!junit) return "has neither JUnit 4 nor the JUnit Platform on its class path";
        // The suite engine does nothing without a suite, and a suite chooses its tests itself
        if (others.remove("org.junit.platform.suite.engine.SuiteTestEngine") && others.isEmpty() && hasSuite(testClasses)) {
            return "has JUnit Platform @Suite classes";
        }
        return others.isEmpty() ? null : "uses the test engines " + others;
    }

    private static boolean hasSuite(Path testClasses) {
        if (!Files.isDirectory(testClasses)) return false;
        try (var files = Files.walk(testClasses)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                if (Files.readString(file, StandardCharsets.ISO_8859_1).contains("org/junit/platform/suite/api/")) return true;
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * How this execution can run tests of a class that its patterns leave out, or null. A selection of such a class
     * would run nothing. What this does not see, a capture refuses when it happens.
     */
    private String testsOutsideThePatterns() {
        if (!Files.isDirectory(testClasses)) return null;
        var withNested = new HashSet<String>();
        var superclasses = new HashSet<String>();
        try (var files = Files.walk(testClasses)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                String path = testClasses.relativize(file).toString().replace(File.separatorChar, '/');
                String name = path.substring(0, path.length() - ".class".length());
                byte[] bytes = Files.readAllBytes(file);
                String text = new String(bytes, StandardCharsets.ISO_8859_1);
                if (text.contains("org/junit/runners/Suite$SuiteClasses") && has(name.replace('/', '.'))) return "has JUnit 4 suites (@SuiteClasses)";
                if (name.contains("$") && text.contains("Lorg/junit/jupiter/api/Nested;")) withNested.add(name.substring(0, name.lastIndexOf('$')));
                superclasses.add(superclass(bytes));
            }
        } catch (IOException | RuntimeException e) {
            return "has test classes that Axiomatic cannot read (" + e + ")";
        }
        withNested.retainAll(superclasses);
        return withNested.isEmpty() ? null : "has test classes that inherit the @Nested classes of " + withNested;
    }

    /** The superclass that a class file names, with slashes. */
    private static String superclass(byte[] classFile) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(classFile));
        in.readLong(); // magic number and version
        var constants = new Object[in.readUnsignedShort()];
        for (int i = 1; i < constants.length; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> constants[i] = in.readUTF();
                case 7 -> constants[i] = in.readUnsignedShort();
                case 8, 16, 19, 20 -> in.readUnsignedShort();
                case 15 -> in.skipBytes(3);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++; // takes two places
                }
                default -> throw new IOException("constant " + tag);
            }
        }
        in.readInt(); // access flags and the class itself
        int superclass = in.readUnsignedShort();
        return superclass == 0 ? "" : (String) constants[(Integer) constants[superclass]];
    }

    private static List<String> enginesOf(Path entry) {
        if (Files.isDirectory(entry)) {
            Path service = entry.resolve(ENGINE_SERVICE);
            try {
                return Files.isRegularFile(service) ? names(Files.readString(service)) : List.of();
            } catch (IOException e) {
                return List.of("in " + service);
            }
        }
        if (!Files.isRegularFile(entry)) return List.of();
        return ENGINES_OF_JAR.computeIfAbsent(entry, jar -> {
            try (var zip = new ZipFile(jar.toFile())) {
                var service = zip.getEntry(ENGINE_SERVICE);
                return service == null ? List.of() : names(new String(zip.getInputStream(service).readAllBytes(), StandardCharsets.UTF_8));
            } catch (ZipException notAnArchive) {
                return List.of(); // the JVM ignores it too
            } catch (IOException e) {
                return List.of("in " + jar);
            }
        });
    }

    private static List<String> names(String service) {
        return service.lines().map(l -> l.replaceFirst("#.*", "").trim()).filter(l -> !l.isEmpty()).toList();
    }

    /** Whether this execution runs {@code className}, which may be a nested class. */
    boolean has(String className) {
        int dollar = className.indexOf('$');
        String outer = (dollar > 0 ? className.substring(0, dollar) : className).replace('.', '/') + ".class";
        return Files.isRegularFile(testClasses.resolve(outer)) && includes.stream().anyMatch(p -> matches(p, outer))
                && excludes.stream().noneMatch(p -> matches(p, outer));
    }

    /** Ant's pattern match, which Surefire uses: ** is any number of directories, * and ? stay within a name. */
    private static boolean matches(String pattern, String path) {
        var regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (pattern.startsWith("**/", i) && (i == 0 || pattern.charAt(i - 1) == '/')) {
                regex.append("(?:[^/]+/)*");
                i += 2;
            } else {
                regex.append(c == '*' ? "[^/]*" : c == '?' ? "[^/]" : Pattern.quote(String.valueOf(c)));
            }
        }
        return path.matches(regex.toString());
    }

    /**
     * The row of this execution in the manifest, in the columns of {@code axiom-export.init.gradle.kts}. It holds
     * whatever decides how the tests run, so that a change to it selects them: also what no column has a
     * place for, as digests under names of their own among the system properties.
     */
    String manifestRow(MavenProject project, MavenSession session, ToolchainManager toolchains, MojoExecution execution,
            Params params, List<Path> classpath, Map<String, String> digests) throws IOException {
        var properties = new TreeMap<String, String>();
        for (String name : List.of("systemProperties", "systemPropertyVariables")) {
            if (params.find(name) instanceof Map<?, ?> map) map.forEach((k, v) -> properties.put(String.valueOf(k), v == null ? "" : v.toString()));
        }
        if (params.find("systemPropertiesFile") instanceof File file) properties.put("maven.systemPropertiesFile", Digest.ofFile(file.toPath()));
        var environment = new StringBuilder(params.strings("excludedEnvironmentVariables").toString());
        // As a digest only: it can hold secrets
        if (params.find("environmentVariables") instanceof Map<?, ?> map) new TreeMap<>(map).forEach((k, v) -> environment.append('\n').append(k).append('=').append(v));
        properties.put("maven.environment", Digest.of(environment.toString()));
        properties.putAll(digests);

        var launch = new ArrayList<String>();
        Object workingDir = params.find("workingDirectory");
        launch.add("workingDir=" + (workingDir == null ? project.getBasedir() : workingDir));
        launch.add("javaExecutable=" + javaExecutable(session, toolchains, params));
        launch.add("testClassesDir=" + testClasses);
        launch.add("testFramework=" + execution.getArtifactId() + " " + execution.getVersion());
        for (String p : includes) launch.add("include=" + p);
        for (String p : excludes) launch.add("exclude=" + p);
        for (String arg : words(resolve(params.text("argLine"), project))) {
            // Coverage and Axiom's own agent are no part of a plain run
            if (arg.startsWith("-javaagent:") && (arg.contains("jacoco") || arg.contains("axiom-agent"))) continue;
            launch.add("jvmArg=" + arg);
        }
        return String.join("\t", module, name, project.getBasedir().getAbsolutePath(),
                String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()),
                base64(properties.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue().replace("\n", "\\n")).toList()),
                "", base64(launch));
    }

    private static String base64(List<String> lines) {
        return Base64.getEncoder().encodeToString(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    private static String javaExecutable(MavenSession session, ToolchainManager toolchains, Params params) {
        String jvm = params.text("jvm");
        if (!jvm.isEmpty()) return jvm;
        var toolchain = params.find("jdkToolchain") instanceof Map<?, ?> wanted
                ? toolchains.getToolchains(session, "jdk", strings(wanted)).stream().findFirst().orElse(null)
                : toolchains.getToolchainFromBuildContext("jdk", session);
        String java = toolchain == null ? null : toolchain.findTool("java");
        return java != null ? java : Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static Map<String, String> strings(Map<?, ?> map) {
        var out = new TreeMap<String, String>();
        map.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        return out;
    }

    private static final Pattern LATE_PROPERTY = Pattern.compile("@\\{([^}]+)}");

    /** {@code argLine} with the properties Surefire puts in only when the tests start: {@code @{argLine}}. */
    static String resolve(String argLine, MavenProject project) {
        return LATE_PROPERTY.matcher(argLine.replaceAll("\\s", " ")).replaceAll(
                m -> Matcher.quoteReplacement(project.getProperties().getProperty(m.group(1), "")));
    }

    static List<String> words(String line) {
        var words = new ArrayList<String>();
        Matcher m = Pattern.compile("(?:[^\\s\"']|\"[^\"]*\"|'[^']*')+").matcher(line);
        while (m.find()) words.add(m.group().replaceAll("[\"']", ""));
        return words;
    }
}
