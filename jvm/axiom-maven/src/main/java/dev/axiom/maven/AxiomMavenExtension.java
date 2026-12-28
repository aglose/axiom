package dev.axiom.maven;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.MojoExecutionListener;
import org.apache.maven.execution.ProjectExecutionEvent;
import org.apache.maven.execution.ProjectExecutionListener;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.LifecycleExecutor;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;
import org.apache.maven.plugin.BuildPluginManager;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.Mojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.apache.maven.toolchain.ToolchainManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Axiom for Maven, loaded with {@code -Dmaven.ext.class.path} and without a change to any {@code pom.xml}. It
 * does what the init scripts under {@code gradle/} do, for the Surefire and Failsafe executions of a build:
 *
 * <ul>
 *   <li>{@code -Daxiom.out=DIR} records every test. Beside each witness file it writes what Maven itself
 *       reported, so that {@code axiom snapshot} refuses a capture with a hole in it.</li>
 *   <li>{@code -Daxiom.manifest=FILE} writes how each execution runs its tests.</li>
 *   <li>{@code -Daxiom.selected.file=FILE} runs only the tests in FILE.</li>
 * </ul>
 *
 * Without any of these it does nothing. The goals are changed after Maven has configured them, so a
 * parameter can come from a {@code pom.xml}, a profile, a property or another plugin.
 */
@Named("axiom")
@Singleton
public final class AxiomMavenExtension extends AbstractMavenLifecycleParticipant
        implements MojoExecutionListener, ProjectExecutionListener {

    private static final Logger LOG = LoggerFactory.getLogger("axiom");
    /** Up to here the test classes are not finished, and from here on a goal may run them. */
    private static final Set<String> BEFORE_TESTS = Set.of("pre-clean", "clean", "post-clean", "validate", "initialize", "generate-sources", "process-sources",
            "generate-resources", "process-resources", "compile", "process-classes", "generate-test-sources",
            "process-test-sources", "generate-test-resources", "process-test-resources", "test-compile");
    /** Options that say where or whether to run tests, not how. */
    private static final Set<String> UNRELATED_OPTIONS = Set.of("maven.ext.class.path", "maven.repo.local", "maven.test.skip",
            "maven.test.skip.exec", "maven.test.failure.ignore", "skipTests", "skipITs", "test", "it.test");

    private static final List<String> TIMEOUTS = List.of("forkedProcessTimeoutInSeconds", "parallelTestsTimeoutInSeconds",
            "parallelTestsTimeoutForcedInSeconds");

    /** The executions of one module, known once its test classes are compiled. */
    private static final class Module {
        final Map<String, TestRun> runs = new LinkedHashMap<>();
        /** The goal that runs now, or that failed. */
        volatile MojoExecution last;
    }

    /** One execution that is running now. */
    private record Running(TestRun run, Reports reports, Path witness, List<Selection.Line> selected, String suffix) {}

    private final LifecycleExecutor lifecycle;
    private final BuildPluginManager plugins;
    private final MavenPluginManager mojos;
    private final ProjectDependenciesResolver dependencies;
    private final ToolchainManager toolchains;

    private Path out;
    private Path manifest;
    private Selection selection;
    private boolean isolated;
    private String agent;
    private Path root;
    private final Map<String, String> models = new HashMap<>();
    private String optionsDigest;
    private final Map<MavenProject, Module> modules = new ConcurrentHashMap<>();
    private final Map<MojoExecution, Running> running = new ConcurrentHashMap<>();
    private final Set<String> owners = ConcurrentHashMap.newKeySet();

    @Inject
    AxiomMavenExtension(LifecycleExecutor lifecycle, BuildPluginManager plugins, MavenPluginManager mojos,
            ProjectDependenciesResolver dependencies, ToolchainManager toolchains) {
        this.lifecycle = lifecycle;
        this.plugins = plugins;
        this.mojos = mojos;
        this.dependencies = dependencies;
        this.toolchains = toolchains;
    }

    private static String option(MavenSession session, String name, String variable) {
        String value = session.getUserProperties().getProperty(name, session.getSystemProperties().getProperty(name));
        if (value == null && variable != null) value = System.getenv(variable);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Path path(MavenSession session, String name, String variable) {
        String value = option(session, name, variable);
        return value == null ? null : Path.of(session.getExecutionRootDirectory()).resolve(value).toAbsolutePath().normalize();
    }

    private boolean inactive() {
        return out == null && manifest == null && selection == null;
    }

    // ---- Start and end of the build ---------------------------------------------------------

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        try {
            // The Maven daemon keeps this object from build to build
            for (Map<?, ?> kept : List.of(models, modules, running)) kept.clear();
            owners.clear();
            selection = null;
            out = path(session, "axiom.out", "AXIOM_OUT");
            manifest = path(session, "axiom.manifest", "AXIOM_MANIFEST");
            Path selected = path(session, "axiom.selected.file", "AXIOM_SELECTED_FILE");
            if (inactive() && selected == null) return;
            if (out != null && selected != null) {
                throw new IOException("axiom.out and axiom.selected.file exclude each other: a capture needs every test");
            }
            root = session.getRequest().getMultiModuleProjectDirectory() != null
                    ? session.getRequest().getMultiModuleProjectDirectory().toPath() : Path.of(session.getExecutionRootDirectory());
            if (selected != null) {
                selection = Selection.read(selected);
                if (selection.problem() != null) LOG.warn("[axiom] Running every test: {}.", selection.problem());
            }
            if (manifest != null || out != null) {
                // Before any plugin changes a model. The model has what the parents, profiles and properties decide.
                for (MavenProject project : session.getProjects()) models.put(id(project), modelDigest(project));
                var options = new TreeMap<String, String>();
                session.getUserProperties().forEach((k, v) -> {
                    String key = k.toString();
                    if (!key.startsWith("axiom.") && !UNRELATED_OPTIONS.contains(key)) options.put(key, withoutPaths(v.toString()));
                });
                optionsDigest = Digest.of(options.toString());
            }
            if (manifest != null) {
                Files.createDirectories(manifest.getParent());
                Files.writeString(manifest, "");
            }
            if (out != null) prepareCapture(session);
        } catch (IOException e) {
            throw new MavenExecutionException("[axiom] " + e.getMessage(), e);
        }
    }

    private void prepareCapture(MavenSession session) throws IOException {
        Files.createDirectories(out);
        try (var files = Files.list(out)) {
            if (files.findAny().isPresent()) {
                throw new IOException("The capture directory " + out + " is not empty. Delete it, or choose another one");
            }
        }
        String isolation = option(session, "axiom.isolation", "AXIOM_ISOLATION");
        if (isolation != null && !isolation.equals("class") && !isolation.equals("jvm")) {
            throw new IOException("axiom.isolation must be class or jvm, not " + isolation);
        }
        isolated = !"jvm".equals(isolation);
        String home = option(session, "axiom.home", "AXIOM_HOME");
        agent = "-javaagent:" + jar(home, "axiom-agent-all.jar", "axiom-agent") + "=boot=" + jar(home, "axiom-boot.jar", "axiom-boot")
                + ",isolation=" + (isolated ? "class" : "jvm");
        // Library code needs no recording when the manifest tracks each library as a whole
        if (isolated && manifest != null) {
            agent += ",extB64=" + base64(session.getLocalRepository().getBasedir());
        }
        // Until a module is through, the capture counts as incomplete, however the build ends
        for (MavenProject project : session.getProjects()) {
            if (!"pom".equals(project.getPackaging())) {
                Files.writeString(pending(project), expectation("EXPECTED", project, "unfinished"));
            }
        }
    }

    /** A jar of the same installation as this one, or of the given one. */
    private static Path jar(String home, String name, String module) throws IOException {
        var places = new ArrayList<Path>();
        if (home != null) {
            places.add(Path.of(home, "libexec", name));
            places.add(Path.of(home, "jvm", module, "build", "libs", name));
        } else {
            try {
                Path own = Path.of(AxiomMavenExtension.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                places.add(own.resolveSibling(name));
                places.add(own.resolve("../../../..").normalize().resolve(Path.of(module, "build", "libs", name)));
            } catch (java.net.URISyntaxException e) {
                throw new IOException(e);
            }
        }
        for (Path place : places) if (Files.isRegularFile(place)) return place;
        throw new IOException("Cannot find " + name + " in " + places + ". Set AXIOM_HOME to the Axiomatic installation");
    }

    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        // After a failure the build may have left modules out, and it does not pass anyway
        if (selection == null || session.getResult().hasExceptions()) return;
        var missing = new TreeSet<String>();
        for (Selection.Line line : selection.lines()) if (!owners.contains(line.owner())) missing.add(line.owner());
        if (missing.isEmpty()) return;
        String message = "[axiom] The selection has tests for " + missing + ", which ran no tests in this build. Run them in"
                + " another job, or run a later phase such as verify.";
        if ("true".equals(option(session, "axiom.filter.requireAll", null))) {
            throw new MavenExecutionException(message, session.getRequest().getPom());
        }
        LOG.warn(message);
    }

    // ---- One module -------------------------------------------------------------------------

    @Override
    public void beforeProjectExecution(ProjectExecutionEvent event) {}

    @Override
    public void beforeProjectLifecycleExecution(ProjectExecutionEvent event) {}

    @Override
    public void afterProjectExecutionSuccess(ProjectExecutionEvent event) throws LifecycleExecutionException {
        if (inactive()) return;
        try {
            module(event.getSession(), event.getProject()); // a build that ends at test-compile runs no later goal
            if (out != null) Files.deleteIfExists(pending(event.getProject()));
        } catch (Exception e) {
            throw new LifecycleExecutionException("[axiom] " + e.getMessage(), e);
        }
    }

    /**
     * With {@code -fn} a baseline can have failed tests: the capture is whole if every test ran and only the
     * verdict stopped the module. Maven tells nobody else about such a failure: afterExecutionFailure is not called.
     */
    @Override
    public void afterProjectExecutionFailure(ProjectExecutionEvent event) {
        Module module = modules.get(event.getProject());
        if (out == null || module == null || module.last == null) return;
        Running failed = running.remove(module.last);
        Throwable cause = event.getCause();
        while (cause != null && !(cause instanceof MojoFailureException)) cause = cause.getCause();
        // A crash has a cause, and a timeout says so
        if (cause == null || cause.getCause() != null || String.valueOf(cause.getMessage()).contains("timeout")) return;
        boolean verdict = "maven-failsafe-plugin".equals(module.last.getArtifactId()) && "verify".equals(module.last.getGoal());
        if (failed == null && !verdict) return;
        try {
            if (failed != null) writeResults(event.getProject(), failed, failed.reports.read(failed.suffix));
            Files.deleteIfExists(pending(event.getProject()));
        } catch (IOException e) {
            LOG.error("[axiom] {}. This capture cannot be used.", e.getMessage());
        }
    }

    /** The test executions that {@code mvn verify} has in this module, whatever this build runs of them. */
    private Module module(MavenSession session, MavenProject project) throws Exception {
        Module known = modules.get(project);
        if (known != null) return known;
        Module module = new Module();
        if (!"pom".equals(project.getPackaging())) {
            List<Dependency> resolved = null;
            for (MojoExecution execution : lifecycle.calculateExecutionPlan(session, "verify").getMojoExecutions()) {
                if (!TestRun.isTestGoal(execution)) continue;
                plugins.getPluginRealm(session, execution.getMojoDescriptor().getPluginDescriptor());
                Mojo mojo = mojos.getConfiguredMojo(Mojo.class, session, execution);
                try {
                    Params params = new Params(mojo);
                    if (resolved == null) resolved = dependencies(session, project);
                    addRun(session, project, module, execution, params, resolved);
                } finally {
                    mojos.releaseMojo(mojo, execution);
                }
            }
        }
        modules.put(project, module);
        return module;
    }

    private void addRun(MavenSession session, MavenProject project, Module module, MojoExecution execution, Params params,
            List<Dependency> resolved) throws IOException {
        List<Path> classpath = classpath(project, params, resolved);
        TestRun run;
        try {
            run = TestRun.of(id(project), execution, params, classpath);
        } catch (Params.MissingParameter e) {
            run = new TestRun(id(project), TestRun.nameOf(execution), null, List.of(), List.of(),
                    e.getMessage() + ": use version 3 of the plugin");
        }
        module.runs.put(run.name(), run);
        if (run.unsupported() != null) {
            LOG.warn("[axiom] {} {}, which Axiomatic does not support. All of its tests run every time.", run.path(), run.unsupported());
        } else if (manifest != null && Files.isDirectory(run.testClasses())) {
            boolean repackaged = resolved.stream().anyMatch(d -> d.repackaged);
            writeRow(run.manifestRow(project, session, toolchains, execution, params, classpath, digests(project, resolved, repackaged)));
        }
    }

    private synchronized void writeRow(String row) throws IOException {
        Files.writeString(manifest, row + "\n", StandardOpenOption.APPEND, StandardOpenOption.CREATE);
    }

    /**
     * One entry of a module's test class path.
     *
     * @param path for a module of this build its classes directory, whichever phase the build runs: from
     *     {@code package} on Maven passes the jar, before that the directory
     * @param module the module of this build it comes from, or null
     * @param repackaged its jar holds other files than the directory: only the jar tells what the tests see
     */
    private record Dependency(Path path, String module, boolean repackaged) {}

    private List<Dependency> dependencies(MavenSession session, MavenProject project) throws Exception {
        Map<String, MavenProject> siblings = new HashMap<>();
        for (MavenProject p : session.getProjects()) siblings.put(id(p), p);
        var all = new ArrayList<Dependency>();
        // Not project.getArtifacts(): that has only the scopes which the goal before this moment asked for
        var request = new DefaultDependencyResolutionRequest(project, session.getRepositorySession());
        for (var dependency : dependencies.resolve(request).getDependencies()) {
            var artifact = dependency.getArtifact();
            if (artifact.getFile() == null) continue;
            Path file = artifact.getFile().toPath().toAbsolutePath().normalize();
            MavenProject sibling = siblings.get(artifact.getGroupId() + ":" + artifact.getArtifactId());
            if (sibling == null) {
                all.add(new Dependency(file, null, false));
                continue;
            }
            Path classes = switch (artifact.getClassifier()) {
                case "" -> Path.of(sibling.getBuild().getOutputDirectory());
                case "tests" -> Path.of(sibling.getBuild().getTestOutputDirectory());
                default -> null;
            };
            boolean built = file.startsWith(Path.of(sibling.getBuild().getDirectory()).toAbsolutePath().normalize());
            if (classes == null || !built) all.add(new Dependency(file, id(sibling), false));
            else all.add(new Dependency(classes, id(sibling), Files.isRegularFile(file) && !holdsOnly(file, classes)));
        }
        return all;
    }

    private static List<Path> classpath(MavenProject project, Params params, List<Dependency> dependencies) {
        var entries = new ArrayList<Path>();
        entries.add(params.file("testClassesDirectory").toPath());
        entries.add(params.find("classesDirectory") instanceof File f ? f.toPath() : Path.of(project.getBuild().getOutputDirectory()));
        for (Dependency d : dependencies) entries.add(d.path);
        for (String extra : params.strings("additionalClasspathElements")) {
            for (String e : extra.split(",")) entries.add(project.getBasedir().toPath().resolve(e.trim()));
        }
        return entries;
    }

    /** Whether each file in {@code jar} is the same in {@code classes}, so that a change to the jar is one to them. */
    static boolean holdsOnly(Path jar, Path classes) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                String name = entry.getName();
                if (entry.isDirectory() || name.equals("META-INF/MANIFEST.MF") || name.startsWith("META-INF/maven/")) continue;
                Path file = classes.resolve(name);
                if (!Files.isRegularFile(file) || !Arrays.equals(Files.readAllBytes(file), zip.getInputStream(entry).readAllBytes())) {
                    return false;
                }
            }
            return true;
        }
    }

    private Map<String, String> digests(MavenProject project, List<Dependency> dependencies, boolean repackaged) {
        var digests = new HashMap<String, String>();
        var used = new TreeSet<String>();
        used.add(models.get(id(project)));
        for (Dependency d : dependencies) if (d.module != null) used.add(models.get(d.module));
        digests.put("maven.models", Digest.of(used.toString()));
        digests.put("maven.options", optionsDigest);
        // Never the same twice: the classes directories do not show what is in this jar, so its tests always run
        if (repackaged) digests.put("maven.repackaged", UUID.randomUUID().toString());
        return digests;
    }

    private String modelDigest(MavenProject project) throws IOException {
        var xml = new StringWriter();
        new MavenXpp3Writer().write(xml, project.getModel());
        return Digest.of(withoutPaths(xml.toString()));
    }

    /** So that a checkout elsewhere, or by another user, has the same digests. */
    private String withoutPaths(String text) throws IllegalStateException {
        String s = text.replace(root.toString(), "<REPO>");
        try {
            s = s.replace(root.toRealPath().toString(), "<REPO>");
        } catch (IOException e) {
            // keep what there is
        }
        return s.replace(System.getProperty("user.home"), "<HOME>").replace('\\', '/');
    }

    // ---- One goal ---------------------------------------------------------------------------

    @Override
    public void beforeMojoExecution(MojoExecutionEvent event) throws MojoExecutionException {
        if (inactive()) return;
        MojoExecution execution = event.getExecution();
        boolean tests = TestRun.isTestGoal(execution);
        if ("pom".equals(event.getProject().getPackaging())) return; // has no tests
        String phase = execution.getLifecyclePhase();
        Module known = modules.get(event.getProject());
        if (known != null) known.last = execution;
        if (!tests && (phase == null || BEFORE_TESTS.contains(phase))) return;
        try {
            Module module = module(event.getSession(), event.getProject());
            module.last = execution;
            if (!tests) return;
            TestRun run = module.runs.get(TestRun.nameOf(execution));
            Params params = new Params(event.getMojo());
            if (selection != null) filter(event, module, run, params);
            else if (out != null) capture(event, run, params);
        } catch (MojoExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw new MojoExecutionException("[axiom] " + e.getMessage(), e);
        }
    }

    private void capture(MojoExecutionEvent event, TestRun run, Params params) throws Exception {
        MojoExecution execution = event.getExecution();
        MavenProject project = event.getProject();
        if (run == null) {
            LOG.warn("[axiom] Not recording {}: it is no part of 'mvn verify' in {}.", execution, id(project));
            return;
        }
        if (run.unsupported() != null) return;
        Path witness = file(project, run.name());
        if (params.skipped() || !Files.isDirectory(run.testClasses())) {
            Files.writeString(expected(witness), expectation(params.skipped() ? "SKIPPED" : "NO-SOURCE", project, run.name()));
            return;
        }
        if (!params.text("test").isEmpty()) {
            throw new MojoExecutionException("[axiom] A capture needs every test: leave out -Dtest and -Dit.test ("
                    + params.text("test") + ").");
        }
        // Failsafe takes the jar of the module, which exists only now
        File jar = params.find("classesDirectory") == null ? project.getArtifact().getFile() : null;
        if (manifest != null && jar != null && jar.isFile() && !holdsOnly(jar.toPath(), Path.of(project.getBuild().getOutputDirectory()))) {
            List<Dependency> resolved = dependencies(event.getSession(), project);
            writeRow(run.manifestRow(project, event.getSession(), toolchains, execution, params,
                    classpath(project, params, resolved), digests(project, resolved, true))); // the last row counts
            LOG.warn("[axiom] {} holds other files than the classes directory, so the tests of {} always run. Set"
                    + " classesDirectory of the plugin to ${project.build.outputDirectory} if they can use that.", jar, run.path());
        }

        Files.writeString(witness, "");
        Files.deleteIfExists(Path.of(witness + ".loads"));
        Files.writeString(expected(witness), expectation("EXPECTED", project, run.name()));
        String own = params.text("argLine");
        String argLine = "\"" + agent + ",out=" + witness + ",taskB64=" + base64(identity(project, run.name())) + "\"";
        if (isolated) {
            params.set("reuseForks", false);
            argLine += tuning(TestRun.resolve(own, project));
        }
        if (params.text("forkCount").equals("0")) params.set("forkCount", "1"); // without a fork there is no JVM for the agent
        params.set("argLine", (argLine + " " + own).trim());
        // A test that is left out after a failure would look like one that is disabled
        params.set("skipAfterFailureCount", 0);
        if (params.isTrue("testFailureIgnore") && TIMEOUTS.stream().anyMatch(t -> !params.text(t).matches("[0.]*"))) {
            LOG.warn("[axiom] {}: testFailureIgnore is off during a capture, because with a timeout it also hides tests"
                    + " that were stopped. To go on after a failed test, run Maven with -fn.", run.path());
            params.set("testFailureIgnore", false);
        }
        params.setIfPresent("disableXmlReport", false);
        params.setIfPresent("statelessTestsetReporter", null); // can put other names into the reports
        running.put(execution, new Running(run, new Reports(params.file("reportsDirectory"), run.testClasses()), witness, null, params.text("reportNameSuffix")));
    }

    /** As in axiom-shadow.init.gradle.kts: such a short JVM ends before the optimizing compiler pays off. */
    private static String tuning(String argLine) {
        String all = argLine;
        for (String name : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            if (System.getenv(name) != null) all += " " + System.getenv(name);
        }
        boolean chosen = TestRun.words(all).stream().anyMatch(a -> a.startsWith("-XX:") || a.startsWith("@")
                || a.equals("-Xint") || a.equals("-Xcomp") || a.startsWith("-Xmaxjitcodesize"));
        return chosen ? "" : " -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=240m -XX:+UseSerialGC";
    }

    private void filter(MojoExecutionEvent event, Module module, TestRun run, Params params) throws Exception {
        String path = id(event.getProject()) + ":" + TestRun.nameOf(event.getExecution());
        owners.add(id(event.getProject()));
        owners.add(path);
        if (selection.problem() != null || params.skipped()) return;
        if (run == null || run.unsupported() != null) {
            LOG.info("[axiom] {}: running all of its tests.", path);
            return;
        }
        if (!params.text("test").isEmpty()) {
            LOG.warn("[axiom] {}: running {}, which this build asks for, and not the selection.", path, params.text("test"));
            return;
        }
        var lines = new ArrayList<Selection.Line>();
        var stale = new TreeSet<String>();
        for (Selection.Line line : selection.lines()) {
            boolean own = line.owner().equals(run.path());
            if (!own && !line.owner().equals(run.module())) continue;
            if (run.has(line.className())) lines.add(line);
            else if (own || module.runs.values().stream().noneMatch(r -> r.unsupported() != null || r.has(line.className()))) stale.add(line.className());
        }
        if (!stale.isEmpty()) {
            throw new MojoExecutionException("[axiom] " + run.path() + " has no test classes " + stale + ". The selection belongs"
                    + " to another build: compile the tests and run 'axiomatic select' again.");
        }
        if (lines.isEmpty()) {
            params.set("skipExec", true);
            dropOldSummary(event.getSession(), params);
            LOG.info("[axiom] {}: no test is selected.", run.path());
            return;
        }
        params.set("test", Selection.pattern(lines));
        params.setIfPresent("failIfNoSpecifiedTests", false); // a selected test can be disabled
        LOG.info("[axiom] {}: running {} selected test(s).", run.path(), lines.size());
        running.put(event.getExecution(),
                new Running(run, new Reports(params.file("reportsDirectory"), run.testClasses()), null, lines, params.text("reportNameSuffix")));
    }

    /** Failsafe's verify goal reads this file. One of an earlier build says nothing about this one; one of this build does. */
    private static void dropOldSummary(MavenSession session, Params params) throws IOException {
        if (!(params.find("summaryFile") instanceof File file) || !file.isFile()) return;
        if (file.lastModified() < session.getRequest().getStartTime().getTime()) Files.delete(file.toPath());
    }

    @Override
    public void afterMojoExecutionSuccess(MojoExecutionEvent event) throws MojoExecutionException {
        Running done = running.remove(event.getExecution());
        if (done == null) return;
        try {
            List<Reports.Result> results = done.reports.read(done.suffix);
            if (done.witness != null) {
                if (stopped(new Params(event.getMojo()))) {
                    LOG.error("[axiom] A test JVM of {} was stopped or crashed. This capture cannot be used.", done.run.path());
                } else {
                    writeResults(event.getProject(), done, results);
                }
                return;
            }
            var missing = new TreeSet<String>();
            for (Selection.Line line : done.selected) if (results == null || results.stream().noneMatch(r -> covers(line, r))) {
                missing.add(line.className() + (line.method() == null ? "" : "#" + line.method()));
            }
            if (!missing.isEmpty()) {
                LOG.warn("[axiom] {}: Maven did not report the selected test(s) {}. They may be disabled or excluded by the"
                        + " build. Check any that should have run.", done.run.path(), missing);
            }
        } catch (IOException e) {
            throw new MojoExecutionException("[axiom] " + e.getMessage(), e);
        }
    }

    @Override
    public void afterExecutionFailure(MojoExecutionEvent event) {} // see afterProjectExecutionFailure

    /** Failsafe's integration-test goal succeeds whatever happens, and leaves the rest to its verify goal. */
    private static boolean stopped(Params params) throws IOException {
        if (!(params.find("summaryFile") instanceof File file) || !file.isFile()) return false;
        String summary = Files.readString(file.toPath());
        return summary.contains("timeout=\"true\"") || summary.matches("(?s).*<failureMessage[^>/]*>.*");
    }

    private void writeResults(MavenProject project, Running done, List<Reports.Result> results) throws IOException {
        if (results == null && Files.size(done.witness) > 0) {
            throw new IOException("Surefire wrote no XML reports for " + done.run.path());
        }
        var ledger = new StringBuilder("AXIOM1\t" + base64(project.getBasedir().getAbsolutePath()) + "\t" + base64(done.run.name()) + "\n");
        var others = new TreeSet<String>();
        for (Reports.Result r : results == null ? List.<Reports.Result>of() : results) {
            if (!r.className().isEmpty() && !done.run.has(r.className())) others.add(r.className());
        }
        if (!others.isEmpty()) {
            throw new IOException(done.run.path() + " runs " + others + " through another class, such as a suite: they are not among"
                    + " the module's own test classes that its patterns include, so a selection of them would run nothing");
        }
        int count = 0;
        for (Reports.Result r : results == null ? List.<Reports.Result>of() : results) {
            ledger.append(r.state()).append('\t').append(base64(r.className() + "#" + r.name())).append('\n');
            count++;
        }
        Files.writeString(Path.of(done.witness + ".gradle"), ledger.append("END\t").append(count).append('\n'));
    }

    private static boolean covers(Selection.Line line, Reports.Result result) {
        if (!result.className().equals(line.className())) {
            return line.method() == null && result.className().startsWith(line.className() + "$");
        }
        if (line.method() == null) return true;
        String method = line.method().endsWith("*") ? line.method().substring(0, line.method().length() - 1) : line.method();
        return result.name().equals(method) || result.name().startsWith(method + "(") || result.name().startsWith(method + "[");
    }

    // ---- Files that axiom snapshot and axiom verify read --------------------------------------

    private static String id(MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId();
    }

    private Path file(MavenProject project, String run) {
        return out.resolve(project.getArtifactId() + "_" + Digest.of(project.getBasedir().getAbsolutePath()).substring(0, 8)
                + "_" + run.replaceAll("[^A-Za-z0-9._@-]", "_") + ".jsonl");
    }

    private static Path expected(Path witness) {
        return Path.of(witness + ".expected");
    }

    private Path pending(MavenProject project) {
        return expected(file(project, "unfinished"));
    }

    private static String identity(MavenProject project, String run) {
        return project.getBasedir().getAbsolutePath() + "\n" + run;
    }

    private static String expectation(String state, MavenProject project, String run) {
        return state + "\t" + base64(identity(project, run));
    }

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
