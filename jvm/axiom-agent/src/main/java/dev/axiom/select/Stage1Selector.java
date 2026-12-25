package dev.axiom.select;

import dev.axiom.cli.AxiomMain;
import dev.axiom.store.AxiomBinaryStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stage-1 Out-of-Band Pre-Compile Selector.
 *
 * <p>Parses Gradle multi-module and multi-composite ({@code includeBuild}) graphs statically in
 * milliseconds without booting Gradle, classifies changed files conservatively for soundness,
 * and computes the minimal set of modules/composites that must be compiled before Stage-2
 * canonical bytecode diffing.
 */
public final class Stage1Selector {

    private static final Pattern INCLUDE_BUILD = Pattern.compile("includeBuild\\s*\\(?\\s*[\"']([^\"']+)[\"']");
    private static final Pattern INCLUDE_BLOCK = Pattern.compile("\\binclude\\s*\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern INCLUDE_GROOVY_LINE = Pattern.compile("^\\s*include\\s+(.+)$", Pattern.MULTILINE);
    private static final Pattern QUOTED_STR = Pattern.compile("[\"']([^\"']+)[\"']");
    private static final Pattern CUSTOM_INCLUDE_CALL = Pattern.compile("\\b[a-zA-Z0-9_]*Include\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)");
    private static final Pattern PROJECT_DIR_TEMPLATE = Pattern.compile("File\\s*\\(\\s*\"([^\"]*)\\$\\w+([^\"]*)\"\\s*\\)");
    private static final Pattern LIST_OF_FEATURES = Pattern.compile("listOf\\(([^)]+)\\)\\.forEach");
    private static final Pattern PROJECT_DEP = Pattern.compile("project\\s*\\(\\s*[\"'](:[^\"']+)[\"']\\s*\\)");
    private static final Pattern TYPESAFE_PROJECT_DEP = Pattern.compile("\\bprojects\\.([a-zA-Z0-9_.]+)");
    private static final Set<String> IGNORED_SCAN_DIRS = Set.of(
            "buildSrc", "fastlane", "submodules", "node_modules", "gradle", "build", "build-cache", ".git", ".gradle", ".idea");
    private static final Pattern PACKAGE_DECL = Pattern.compile("^\\s*package\\s+([\\w.]+)", Pattern.MULTILINE);
    private static final Pattern TYPE_DECL = Pattern.compile("\\b(?:class|object|interface|enum\\s+class)\\s+([A-Za-z_][A-Za-z0-9_]*)");

    private Stage1Selector() {}

    public record ModuleNode(
            String id,
            String compositeRoot,
            Path dir,
            Set<String> directDeps,
            Set<String> reverseDeps) {}

    public record WorkspaceGraph(
            Map<String, ModuleNode> modules,
            Set<String> composites,
            Set<String> pluginComposites,
            boolean graphVerified) {
        public WorkspaceGraph(Map<String, ModuleNode> modules, Set<String> composites) {
            this(modules, composites, Set.of(), false);
        }

        public WorkspaceGraph(Map<String, ModuleNode> modules, Set<String> composites, Set<String> pluginComposites) {
            this(modules, composites, pluginComposites, false);
        }
    }

    public enum ChangeKind {
        NO_OP_NON_CODE,
        NO_OP_COMMENT_ONLY,
        BODY_ONLY_SAFE,
        RESOURCE_XML_SCOPED,
        ABI_OR_INLINE_PROPAGATE,
        BUILD_CONFIG_GLOBAL
    }

    public record FileClassification(String relPath, String moduleId, ChangeKind kind, String detail) {}

    public record Stage1Plan(
            List<FileClassification> classifications,
            Set<String> modulesToCompile,
            Set<String> modulesSkipped,
            Set<String> compositesToCompile,
            Set<String> compositesSkipped,
            Set<String> candidateTests,
            Map<String, Set<String>> moduleInclusionReasons,
            boolean fallbackToFull,
            List<String> fallbackReasons) {

        public Stage1Plan(
                List<FileClassification> classifications,
                Set<String> modulesToCompile,
                Set<String> modulesSkipped,
                Set<String> compositesToCompile,
                Set<String> compositesSkipped,
                Set<String> candidateTests) {
            this(classifications, modulesToCompile, modulesSkipped, compositesToCompile, compositesSkipped,
                    candidateTests, Map.of(), false, List.of());
        }
    }

    /**
     * Statically parses {@code settings.gradle(.kts)} and included composite builds without booting Gradle.
     * Supports both uber-root monorepos (e.g. HomeSafe) and rootless multi-composite monorepos
     * (e.g. {@code blundell/monorepo} where peer apps each have their own {@code settings.gradle.kts}).
     */
    public static WorkspaceGraph parseWorkspace(Path repoRoot) throws IOException {
        return parseWorkspace(repoRoot, null);
    }

    /**
     * Parses the workspace statically and optionally merges an exact Gradle-exported module
     * dependency graph ({@code axiom-graph.init.gradle.kts} TSV: {@code modPath\tmodDir\tdep1,dep2}).
     * Eliminates blind spots from compiled binary convention plugins that inject hidden
     * {@code implementation(project(...))} edges not visible in static {@code build.gradle(.kts)} files.
     */
    public static WorkspaceGraph parseWorkspace(Path repoRoot, Path exportedGraphFile) throws IOException {
        Map<String, ModuleNode> modules = new TreeMap<>();
        Set<String> composites = new TreeSet<>();
        Set<String> pluginComposites = new TreeSet<>();

        if (findSettingsFile(repoRoot) != null) {
            parseBuildRoot(repoRoot, repoRoot, ".", modules, composites, pluginComposites);
        } else {
            // Rootless multi-composite monorepo: discover all peer settings.gradle(.kts) roots (depth <= 2)
            try (var stream = Files.walk(repoRoot, 2)) {
                List<Path> settingsFiles = stream
                        .filter(p -> {
                            String n = p.getFileName().toString();
                            return n.equals("settings.gradle.kts") || n.equals("settings.gradle");
                        })
                        .sorted()
                        .toList();
                for (Path sf : settingsFiles) {
                    Path compDir = sf.getParent();
                    String label = repoRoot.relativize(compDir).toString();
                    if (!composites.contains(label)) {
                        parseBuildRoot(repoRoot, compDir, label, modules, composites, pluginComposites);
                    }
                }
            }
        }

        // Merge exact Gradle-exported module graph FIRST (covers binary convention plugin dependencies
        // and avoids scanning hundreds of build.gradle(.kts) files when an exported graph is present).
        Set<String> exportedModules = new java.util.HashSet<>();
        boolean graphVerified = false;
        if (exportedGraphFile != null && Files.isRegularFile(exportedGraphFile)) {
            exportedModules = mergeExportedGraph(repoRoot, exportedGraphFile, modules, composites);
            graphVerified = !exportedModules.isEmpty();
        }

        // Wire module-to-module dependencies statically ONLY for modules absent from the exported graph.
        if (exportedModules.size() < modules.size()) {
            Map<String, String> normalizedToModuleId = new HashMap<>();
            for (String id : modules.keySet()) {
                normalizedToModuleId.put(id.toLowerCase().replace("-", "").replace("_", ""), id);
            }
            for (ModuleNode node : modules.values()) {
                if (exportedModules.contains(node.id)) continue;
                Path buildFile = findBuildFile(node.dir);
                if (buildFile == null) continue;
                String content = Files.readString(buildFile, StandardCharsets.UTF_8);
                Matcher m = PROJECT_DEP.matcher(content);
                while (m.find()) {
                    wireDep(modules, node, m.group(1));
                }
                Matcher tm = TYPESAFE_PROJECT_DEP.matcher(content);
                while (tm.find()) {
                    String accessor = ":" + tm.group(1).replace('.', ':');
                    String norm = qualifyModule(node.compositeRoot, accessor).toLowerCase().replace("-", "").replace("_", "");
                    String resolved = normalizedToModuleId.getOrDefault(norm, normalizedToModuleId.get(accessor.toLowerCase().replace("-", "").replace("_", "")));
                    if (resolved != null && !resolved.equals(node.id)) {
                        node.directDeps.add(resolved);
                        modules.get(resolved).reverseDeps.add(node.id);
                    }
                }
            }
        }
        return new WorkspaceGraph(modules, composites, pluginComposites, graphVerified);
    }

    private static Set<String> mergeExportedGraph(
            Path repoRoot,
            Path exportedGraphFile,
            Map<String, ModuleNode> modules,
            Set<String> composites) throws IOException {
        // Index existing statically-discovered modules by normalized absolute directory so a
        // sub-composite's exported graph (e.g. `:foo` at `/ws/home/foo`) merges cleanly into
        // `home:foo` instead of creating duplicate un-wired nodes!
        Map<Path, String> dirToExistingId = new HashMap<>();
        for (ModuleNode n : modules.values()) {
            dirToExistingId.put(canonicalPath(n.dir), n.id);
        }

        List<String[]> rows = new ArrayList<>();
        Map<String, String> exportedPathToCanonicalId = new HashMap<>();
        for (String line : Files.readAllLines(exportedGraphFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", -1);
            if (parts.length < 2) continue;
            String modPath = parts[0].trim();
            if (modPath.isEmpty() || ":".equals(modPath)) continue;
            Path modDir = canonicalPath(Path.of(parts[1].trim()));
            String depsCsv = parts.length >= 3 ? parts[2].trim() : "";

            String canonicalId = dirToExistingId.get(modDir);
            if (canonicalId == null) {
                String compLabel = inferCompositeLabel(repoRoot, modDir, composites);
                canonicalId = qualifyModule(compLabel, modPath);
                composites.add(compLabel);
                modules.putIfAbsent(canonicalId, new ModuleNode(canonicalId, compLabel, modDir, new TreeSet<>(), new TreeSet<>()));
                dirToExistingId.put(modDir, canonicalId);
            }
            exportedPathToCanonicalId.put(modPath, canonicalId);
            rows.add(new String[] {canonicalId, depsCsv});
        }
        Set<String> covered = new java.util.HashSet<>(rows.size() * 2);
        for (String[] row : rows) {
            covered.add(row[0]);
            ModuleNode node = modules.get(row[0]);
            if (node == null || row[1].isEmpty()) continue;
            for (String dep : row[1].split(",")) {
                String d = dep.trim();
                if (d.isEmpty()) continue;
                String resolved = exportedPathToCanonicalId.getOrDefault(d, d);
                if (!resolved.equals(node.id)) {
                    wireDep(modules, node, resolved);
                }
            }
        }
        return covered;
    }

    private static String inferCompositeLabel(Path repoRoot, Path modDir, Set<String> composites) {
        Path normRoot = repoRoot.toAbsolutePath().normalize();
        String best = ".";
        int bestLen = -1;
        for (String comp : composites) {
            if (".".equals(comp)) continue;
            Path compDir = normRoot.resolve(comp).normalize();
            if (modDir.startsWith(compDir) && compDir.toString().length() > bestLen) {
                bestLen = compDir.toString().length();
                best = comp;
            }
        }
        return best;
    }

    private static void wireDep(Map<String, ModuleNode> modules, ModuleNode node, String dep) {
        String qualified = qualifyModule(node.compositeRoot, dep);
        if (modules.containsKey(qualified)) {
            node.directDeps.add(qualified);
            modules.get(qualified).reverseDeps.add(node.id);
        } else if (modules.containsKey(dep)) {
            node.directDeps.add(dep);
            modules.get(dep).reverseDeps.add(node.id);
        }
    }

    private static void parseBuildRoot(
            Path repoRoot,
            Path rootDir,
            String compositeLabel,
            Map<String, ModuleNode> modules,
            Set<String> composites,
            Set<String> pluginComposites) throws IOException {
        Path settings = findSettingsFile(rootDir);
        if (settings == null) {
            return;
        }
        composites.add(compositeLabel);
        String rawContent = Files.readString(settings, StandardCharsets.UTF_8);
        // Strip single-line comments so commented-out `//include(":foo")` entries are ignored
        String content = rawContent.replaceAll("(?m)^\\s*//.*$", "");
        Set<String> pluginMgmtIncludeBuilds = extractPluginManagementIncludeBuilds(content);

        // 1. Direct include(":a", ":b", ...) blocks (single-line or multi-line) + Groovy `include ':a', ':b'`
        Matcher blockMatcher = INCLUDE_BLOCK.matcher(content);
        while (blockMatcher.find()) {
            Matcher qm = QUOTED_STR.matcher(blockMatcher.group(1));
            while (qm.find()) {
                String raw = qm.group(1);
                if (raw.contains("$")) continue;
                String modPath = raw.startsWith(":") ? raw : ":" + raw;
                Path modDir = rootDir.resolve(modPath.substring(1).replace(':', '/')).normalize();
                String qid = qualifyModule(compositeLabel, modPath);
                modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, modDir, new TreeSet<>(), new TreeSet<>()));
            }
        }
        Matcher groovyInc = INCLUDE_GROOVY_LINE.matcher(content);
        while (groovyInc.find()) {
            Matcher qm = QUOTED_STR.matcher(groovyInc.group(1));
            while (qm.find()) {
                String raw = qm.group(1);
                if (raw.contains("$")) continue;
                String modPath = raw.startsWith(":") ? raw : ":" + raw;
                Path modDir = rootDir.resolve(modPath.substring(1).replace(':', '/')).normalize();
                String qid = qualifyModule(compositeLabel, modPath);
                modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, modDir, new TreeSet<>(), new TreeSet<>()));
            }
        }

        // 2. Helper patterns like Blundell's `monoInclude("http")` + `File("../mono-libraries/$name")`
        String sharedDirPrefix = null;
        String sharedDirSuffix = "";
        Matcher tpl = PROJECT_DIR_TEMPLATE.matcher(content);
        if (tpl.find()) {
            sharedDirPrefix = tpl.group(1);
            sharedDirSuffix = tpl.group(2);
        }
        Matcher customInc = CUSTOM_INCLUDE_CALL.matcher(content);
        while (customInc.find()) {
            String name = customInc.group(1);
            if (name.contains("$")) continue;
            String modPath = name.startsWith(":") ? name : ":" + name;
            Path modDir = sharedDirPrefix != null
                    ? rootDir.resolve(sharedDirPrefix + name + sharedDirSuffix).normalize()
                    : rootDir.resolve(modPath.substring(1).replace(':', '/')).normalize();
            String qid = qualifyModule(compositeLabel, modPath);
            modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, modDir, new TreeSet<>(), new TreeSet<>()));
        }

        // 3. Pattern like HomeSafe's `listOf("finance", "weather", ...).forEach { include(":$feature") }`
        Matcher listMatcher = LIST_OF_FEATURES.matcher(content);
        while (listMatcher.find()) {
            Matcher q = Pattern.compile("\"([^\"]+)\"").matcher(listMatcher.group(1));
            while (q.find()) {
                String feature = q.group(1);
                String modPath = ":" + feature;
                Path candidate = rootDir.resolve("features").resolve(feature);
                if (!Files.isDirectory(candidate)) {
                    candidate = rootDir.resolve(feature);
                }
                if (Files.isDirectory(candidate)) {
                    String qid = qualifyModule(compositeLabel, modPath);
                    modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, candidate.normalize(), new TreeSet<>(), new TreeSet<>()));
                }
            }
        }

        // 4. Composite includeBuild("subproject") or includeBuild("../mono-build-logic")
        Path absRepoRoot = repoRoot.toAbsolutePath().normalize();
        Matcher compMatcher = INCLUDE_BUILD.matcher(content);
        while (compMatcher.find()) {
            String rel = compMatcher.group(1);
            Path subRoot = rootDir.toAbsolutePath().normalize().resolve(rel).normalize();
            if (Files.isDirectory(subRoot) && subRoot.startsWith(absRepoRoot)) {
                String subLabel = absRepoRoot.relativize(subRoot).toString().replace('\\', '/');
                if (subLabel.isEmpty()) subLabel = ".";
                if (pluginMgmtIncludeBuilds.contains(rel) || isGradlePluginBuild(subRoot)) {
                    pluginComposites.add(subLabel);
                }
                if (!composites.contains(subLabel)) {
                    parseBuildRoot(repoRoot, subRoot, subLabel, modules, composites, pluginComposites);
                }
            }
        }

        // 5. Dynamic settings.gradle module discovery (e.g. duckduckgo/Android's `rootDir.eachFile` scan)
        int modulesBeforeDynamic = modules.size();
        boolean usesDynamicDiscovery = content.contains("eachFile") || content.contains("listFiles") || modulesBeforeDynamic == 0;
        if (usesDynamicDiscovery) {
            try (var level1 = Files.list(rootDir)) {
                List<Path> dirs1 = level1.filter(Files::isDirectory).sorted().toList();
                for (Path parent : dirs1) {
                    String pName = parent.getFileName().toString();
                    if (pName.startsWith(".") || IGNORED_SCAN_DIRS.contains(pName)) continue;
                    if (findSettingsFile(parent) != null) continue; // Separate composite root
                    if (findBuildFile(parent) != null) {
                        String qid = qualifyModule(compositeLabel, ":" + pName);
                        modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, parent.normalize(), new TreeSet<>(), new TreeSet<>()));
                    } else {
                        try (var level2 = Files.list(parent)) {
                            for (Path child : level2.filter(Files::isDirectory).sorted().toList()) {
                                String cName = child.getFileName().toString();
                                if (cName.startsWith(".") || IGNORED_SCAN_DIRS.contains(cName)) continue;
                                if (findSettingsFile(child) != null) continue;
                                if (findBuildFile(child) != null) {
                                    String qid = qualifyModule(compositeLabel, ":" + cName);
                                    modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, child.normalize(), new TreeSet<>(), new TreeSet<>()));
                                }
                            }
                        }
                    }
                }
            }
        }

        // 6. Standalone single-project included build (has build.gradle(.kts) but no include() calls)
        if (findBuildFile(rootDir) != null && !compositeLabel.equals(".")) {
            String qid = qualifyModule(compositeLabel, ":root");
            modules.putIfAbsent(qid, new ModuleNode(qid, compositeLabel, rootDir.normalize(), new TreeSet<>(), new TreeSet<>()));
        }
    }

    /**
     * Produces a conservative, sound Stage-1 compilation plan for a set of changed files.
     */
    public static Stage1Plan plan(
            Path repoRoot,
            WorkspaceGraph graph,
            AxiomMain.GoldenStore golden,
            Map<String, String> changedFileDiffs) throws IOException {
        return planInternal(repoRoot, graph, golden, null, changedFileDiffs);
    }

    /**
     * Fast Stage-1 planning backed directly by a packed {@code .axb} {@link AxiomBinaryStore.IndexedStore},
     * avoiding full golden store expansion when checking {@code FILE:}/{@code RES:} atoms and candidate tests.
     */
    public static Stage1Plan planIndexed(
            Path repoRoot,
            WorkspaceGraph graph,
            AxiomBinaryStore.IndexedStore indexedGolden,
            Map<String, String> changedFileDiffs) throws IOException {
        return planInternal(repoRoot, graph, null, indexedGolden, changedFileDiffs);
    }

    private static Stage1Plan planInternal(
            Path repoRoot,
            WorkspaceGraph graph,
            AxiomMain.GoldenStore golden,
            AxiomBinaryStore.IndexedStore indexedGolden,
            Map<String, String> changedFileDiffs) throws IOException {
        List<FileClassification> classifications = new ArrayList<>();
        Set<String> modulesToCompile = new TreeSet<>();
        Map<String, Set<String>> inclusionReasons = new TreeMap<>();
        Set<String> candidateTests = new TreeSet<>();
        List<String> fallbackReasons = new ArrayList<>();

        // Build reverse index from class internal-name prefix -> test IDs and track dynamic FILE:/RES: atoms
        Map<String, Set<String>> classToTests = new HashMap<>();
        Set<String> dynamicResourceOrFilePaths = new java.util.HashSet<>();
        if (indexedGolden != null) {
            if (indexedGolden.atomsStrictlyAscending) {
                int[] fRange = indexedGolden.prefixRange("FILE:");
                for (int i = fRange[0]; i < fRange[1]; i++) {
                    dynamicResourceOrFilePaths.add(indexedGolden.atomKeys[i].substring(5).replace('\\', '/'));
                }
                int[] rRange = indexedGolden.prefixRange("RES:");
                for (int i = rRange[0]; i < rRange[1]; i++) {
                    dynamicResourceOrFilePaths.add(indexedGolden.atomKeys[i].substring(4).replace('\\', '/'));
                }
            } else {
                for (String atomKey : indexedGolden.atomKeys) {
                    if (atomKey.startsWith("FILE:")) {
                        dynamicResourceOrFilePaths.add(atomKey.substring(5).replace('\\', '/'));
                    } else if (atomKey.startsWith("RES:")) {
                        dynamicResourceOrFilePaths.add(atomKey.substring(4).replace('\\', '/'));
                    }
                }
            }
        } else if (golden != null) {
            for (String atomKey : golden.atoms().keySet()) {
                if (atomKey.startsWith("FILE:")) {
                    dynamicResourceOrFilePaths.add(atomKey.substring(5).replace('\\', '/'));
                } else if (atomKey.startsWith("RES:")) {
                    dynamicResourceOrFilePaths.add(atomKey.substring(4).replace('\\', '/'));
                }
            }
            for (AxiomMain.WitnessRecord rec : golden.tests().values()) {
                for (String atom : rec.atoms()) {
                    String owner = extractOwner(atom);
                    if (owner != null) {
                        classToTests.computeIfAbsent(owner, k -> new TreeSet<>()).add(rec.testId());
                    }
                }
            }
        }

        // Directories whose listing a test depends on, as a prefix of the paths below them
        for (String key : indexedGolden != null ? java.util.Arrays.asList(indexedGolden.atomKeys)
                : golden != null ? golden.atoms().keySet() : Set.<String>of()) {
            if (key.startsWith("TYPE:")) dynamicResourceOrFilePaths.add(key.substring(5));
            if (key.startsWith("DIR:") || key.startsWith("TREE:")) {
                dynamicResourceOrFilePaths.add(key.substring(key.indexOf(':') + 1) + "/");
            }
        }

        boolean globalInvalidation = false;
        if (graph.modules().isEmpty()) {
            globalInvalidation = true;
            fallbackReasons.add("workspace graph contains no modules");
        }

        for (Map.Entry<String, String> entry : changedFileDiffs.entrySet()) {
            String relPath = entry.getKey().replace('\\', '/');
            String unifiedDiff = entry.getValue();
            List<String> modIds = locateModules(repoRoot, graph, relPath);
            String primaryModId = modIds.isEmpty() ? null : String.join(",", modIds);
            boolean fileExists = Files.isRegularFile(repoRoot.resolve(relPath));
            boolean isTestSource = isTestSourcePath(relPath);

            if (isGlobalBuildConfig(relPath, modIds, graph)) {
                classifications.add(new FileClassification(relPath, primaryModId, ChangeKind.BUILD_CONFIG_GLOBAL, "global build config"));
                globalInvalidation = true;
                fallbackReasons.add("global build/toolchain config changed: " + relPath);
                continue;
            }
            if (isNonCodeFile(relPath, dynamicResourceOrFilePaths)) {
                classifications.add(new FileClassification(relPath, primaryModId, ChangeKind.NO_OP_NON_CODE, "tooling"));
                continue;
            }
            if (isModuleBuildScript(relPath)) {
                // Leaf/module build.gradle(.kts) only invalidates that module + its reverse dependents!
                classifications.add(new FileClassification(relPath, primaryModId, ChangeKind.ABI_OR_INLINE_PROPAGATE, "module build script"));
                if (!modIds.isEmpty()) {
                    for (String mId : modIds) {
                        addIncluded(modulesToCompile, inclusionReasons, mId, "module-build-script:" + relPath);
                        for (String rev : transitiveReverseDeps(graph, mId)) {
                            addIncluded(modulesToCompile, inclusionReasons, rev, "reverse-dep-of:" + mId + " (build-script:" + relPath + ")");
                        }
                    }
                } else {
                    globalInvalidation = true;
                    fallbackReasons.add("unowned build script changed: " + relPath);
                }
                continue;
            }
            if (relPath.endsWith(".xml") && (relPath.contains("values") || relPath.contains("composeResources"))) {
                classifications.add(new FileClassification(relPath, primaryModId, ChangeKind.RESOURCE_XML_SCOPED, "xml resource"));
                if (!modIds.isEmpty()) {
                    for (String mId : modIds) {
                        addIncluded(modulesToCompile, inclusionReasons, mId, "xml-resource:" + relPath);
                    }
                } else {
                    globalInvalidation = true;
                    fallbackReasons.add("unowned xml resource changed: " + relPath);
                }
                continue;
            }
            if (relPath.endsWith(".kt") || relPath.endsWith(".java")) {
                Path absFile = repoRoot.resolve(relPath);
                ChangeKind kind;
                String detail;
                if (!fileExists) {
                    kind = ChangeKind.ABI_OR_INLINE_PROPAGATE;
                    detail = isTestSource ? "deleted test source" : "deleted source file";
                } else if (isNewFileDiff(unifiedDiff)) {
                    kind = ChangeKind.ABI_OR_INLINE_PROPAGATE;
                    detail = isTestSource ? "new test source" : "new source file";
                } else {
                    kind = classifySourceDiff(unifiedDiff, absFile);
                    detail = "source diff";
                }
                classifications.add(new FileClassification(relPath, primaryModId, kind, detail));
                if (kind == ChangeKind.NO_OP_COMMENT_ONLY) {
                    continue;
                }
                if (!modIds.isEmpty()) {
                    for (String mId : modIds) {
                        addIncluded(modulesToCompile, inclusionReasons, mId, detail + ":" + relPath);
                        // Test-only source changes (src/test, src/androidTest, etc.) do not propagate
                        // ABI changes to downstream modules unless they live in testFixtures.
                        boolean propagate = (kind == ChangeKind.ABI_OR_INLINE_PROPAGATE) && !isTestSource;
                        if (propagate) {
                            for (String rev : transitiveReverseDeps(graph, mId)) {
                                addIncluded(modulesToCompile, inclusionReasons, rev,
                                        "reverse-dep-of:" + mId + " (" + detail + ":" + relPath + ")");
                            }
                        }
                    }
                } else {
                    globalInvalidation = true;
                    fallbackReasons.add("unowned source file changed: " + relPath);
                }

                // Match impacted tests directly via class prefix from file package + declared types
                if (fileExists) {
                    for (String fqcn : extractDeclaredInternalNames(absFile)) {
                        if (indexedGolden != null && indexedGolden.atomsStrictlyAscending) {
                            int hId = indexedGolden.findAtomId("H:" + fqcn);
                            if (hId >= 0) {
                                for (int tIdx : indexedGolden.invertedIndex[hId]) {
                                    candidateTests.add(indexedGolden.testIds[tIdx]);
                                }
                            }
                            int[] mRange = indexedGolden.prefixRange("M:" + fqcn + "#");
                            for (int a = mRange[0]; a < mRange[1]; a++) {
                                for (int tIdx : indexedGolden.invertedIndex[a]) {
                                    candidateTests.add(indexedGolden.testIds[tIdx]);
                                }
                            }
                        } else {
                            Set<String> hits = classToTests.get(fqcn);
                            if (hits != null) candidateTests.addAll(hits);
                        }
                    }
                }
                continue;
            }

            // Unknown or resource file type -> conservative module + downstream compile
            classifications.add(new FileClassification(relPath, primaryModId, ChangeKind.ABI_OR_INLINE_PROPAGATE, "conservative fallback"));
            if (!modIds.isEmpty()) {
                for (String mId : modIds) {
                    addIncluded(modulesToCompile, inclusionReasons, mId, "resource-or-other:" + relPath);
                    if (!isTestSource) {
                        for (String rev : transitiveReverseDeps(graph, mId)) {
                            addIncluded(modulesToCompile, inclusionReasons, rev,
                                    "reverse-dep-of:" + mId + " (resource-or-other:" + relPath + ")");
                        }
                    }
                }
            } else {
                globalInvalidation = true;
                fallbackReasons.add("unowned file changed: " + relPath);
            }
        }

        if (globalInvalidation) {
            String reason = fallbackReasons.isEmpty() ? "global-fallback" : "global-fallback:" + fallbackReasons.get(0);
            for (String mId : graph.modules().keySet()) {
                addIncluded(modulesToCompile, inclusionReasons, mId, reason);
            }
        }

        Set<String> modulesSkipped = new TreeSet<>(graph.modules.keySet());
        modulesSkipped.removeAll(modulesToCompile);

        Set<String> compositesToCompile = new TreeSet<>();
        for (String mod : modulesToCompile) {
            ModuleNode n = graph.modules.get(mod);
            if (n != null) compositesToCompile.add(n.compositeRoot);
        }
        Set<String> compositesSkipped = new TreeSet<>(graph.composites);
        compositesSkipped.removeAll(compositesToCompile);

        Map<String, Set<String>> frozenReasons = new TreeMap<>();
        inclusionReasons.forEach((k, v) -> frozenReasons.put(k, Collections.unmodifiableSet(v)));

        return new Stage1Plan(
                Collections.unmodifiableList(classifications),
                Collections.unmodifiableSet(modulesToCompile),
                Collections.unmodifiableSet(modulesSkipped),
                Collections.unmodifiableSet(compositesToCompile),
                Collections.unmodifiableSet(compositesSkipped),
                Collections.unmodifiableSet(candidateTests),
                Collections.unmodifiableMap(frozenReasons),
                globalInvalidation,
                Collections.unmodifiableList(fallbackReasons));
    }

    private static void addIncluded(
            Set<String> modulesToCompile,
            Map<String, Set<String>> inclusionReasons,
            String modId,
            String reason) {
        modulesToCompile.add(modId);
        inclusionReasons.computeIfAbsent(modId, k -> new TreeSet<>()).add(reason);
    }

    /**
     * Computes qualified Gradle preparation/export tasks for a single Gradle invocation.
     * Returns {@code List.of(exportTask)} when {@code fallbackToFull} is set (or when an included
     * module belongs to a non-root composite build that cannot be qualified directly from the root
     * build), an empty list when zero modules need preparation, or sorted {@code <mod>:<exportTask>}
     * tasks otherwise.
     */
    public static List<String> qualifiedGradleTasks(
            Stage1Plan plan, WorkspaceGraph graph, String exportTask) {
        String taskName = (exportTask == null || exportTask.isBlank()) ? "axiomExportClasspath" : exportTask.trim();
        if (plan.fallbackToFull()) {
            return List.of(taskName);
        }
        if (plan.modulesToCompile().isEmpty()) {
            return List.of();
        }
        List<String> tasks = new ArrayList<>(plan.modulesToCompile().size());
        for (String modId : plan.modulesToCompile()) {
            ModuleNode node = graph.modules().get(modId);
            if (node == null || !".".equals(node.compositeRoot()) || !modId.startsWith(":")) {
                // Non-root composite or unqualified module: fall back to full export task cleanly
                return List.of(taskName);
            }
            tasks.add(":".equals(modId) ? ":" + taskName : modId + ":" + taskName);
        }
        Collections.sort(tasks);
        return Collections.unmodifiableList(tasks);
    }

    private static boolean isNewFileDiff(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) return false;
        return unifiedDiff.contains("--- /dev/null") || unifiedDiff.contains("new file mode ");
    }

    private static boolean isTestSourcePath(String relPath) {
        String norm = "/" + relPath.replace('\\', '/').toLowerCase();
        if (norm.contains("/src/testfixtures/")) return false;
        return norm.contains("/src/test/")
                || norm.contains("/src/androidtest/")
                || norm.contains("/src/jvmtest/")
                || norm.contains("/src/commontest/")
                || norm.contains("/src/unittest/")
                || norm.contains("/src/debugunittest/");
    }

    /**
     * Conservative AST/line diff classifier that also inspects the enclosing source file when
     * available so edits inside a Kotlin {@code inline fun} or {@code const val} / Java
     * {@code static final} constant file never slip through as {@code BODY_ONLY_SAFE}.
     */
    public static ChangeKind classifySourceDiff(String unifiedDiff, Path sourceFile) {
        ChangeKind base = classifySourceDiff(unifiedDiff);
        if (base != ChangeKind.BODY_ONLY_SAFE || sourceFile == null || !Files.isRegularFile(sourceFile)) {
            return base;
        }
        try {
            String text = Files.readString(sourceFile, StandardCharsets.UTF_8);
            // If the file declares Kotlin inline functions / value classes or compile-time constants
            // (const val / Java static final), edits inside them can inline into downstream modules.
            if (text.contains("inline fun ")
                    || text.contains("inline\n")
                    || text.contains("const val ")
                    || text.contains("static final ")) {
                return ChangeKind.ABI_OR_INLINE_PROPAGATE;
            }
        } catch (IOException e) {
            return ChangeKind.ABI_OR_INLINE_PROPAGATE;
        }
        return base;
    }

    /**
     * Conservative AST/line diff classifier: returns {@link ChangeKind#BODY_ONLY_SAFE} ONLY when
     * every added/removed code line is provably inside a non-inline, non-const, non-signature body;
     * otherwise conservatively escalates to {@link ChangeKind#ABI_OR_INLINE_PROPAGATE}.
     */
    public static ChangeKind classifySourceDiff(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return ChangeKind.ABI_OR_INLINE_PROPAGATE;
        }
        boolean sawCodeLine = false;
        for (String raw : unifiedDiff.split("\n")) {
            if (raw.startsWith("+++") || raw.startsWith("---") || raw.startsWith("@@") || raw.startsWith("diff ")) {
                continue;
            }
            if (!raw.startsWith("+") && !raw.startsWith("-")) {
                continue;
            }
            String line = raw.substring(1).trim();
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("/*") || line.startsWith("*") || line.startsWith("*/")) {
                continue;
            }
            sawCodeLine = true;
            // Any signature, visibility, inheritance, inline, const, annotation, or import change escalates conservatively!
            if (line.contains("inline ")
                    || line.contains("const ")
                    || line.startsWith("package ")
                    || line.startsWith("import ")
                    || line.startsWith("@")
                    || line.matches(".*\\b(class|interface|object|enum|sealed|data|fun|val|var|override|open|abstract|public|internal|protected)\\b.*\\(.*")
                    || line.matches("^(public|internal|protected|private|open|abstract|sealed|data|enum|class|interface|object)\\b.*")) {
                return ChangeKind.ABI_OR_INLINE_PROPAGATE;
            }
        }
        return sawCodeLine ? ChangeKind.BODY_ONLY_SAFE : ChangeKind.NO_OP_COMMENT_ONLY;
    }

    private static Set<String> transitiveReverseDeps(WorkspaceGraph graph, String startMod) {
        Set<String> visited = new TreeSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(startMod);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            ModuleNode node = graph.modules.get(cur);
            if (node == null) continue;
            for (String rev : node.reverseDeps) {
                if (visited.add(rev)) {
                    queue.add(rev);
                }
            }
        }
        return visited;
    }

    /**
     * Returns ALL module IDs whose directory owns {@code relPath} (for shared library directories
     * included by multiple independent composites, e.g. {@code ../mono-libraries/http}). Empty for a
     * file that is only in a {@linkplain #isShared shared} directory.
     */
    private static List<String> locateModules(Path repoRoot, WorkspaceGraph graph, String relPath) {
        String normalizedRel = relPath.replace('\\', '/');
        Path abs = repoRoot.resolve(normalizedRel).normalize();
        List<String> matched = matchModulesByPath(abs, graph);
        if (!matched.isEmpty()) {
            return isShared(abs, graph, matched.get(0)) ? List.of() : matched;
        }
        // Auto-strip leading composite directory prefix when diff came from monorepo root
        // (e.g. `repoRoot = /ws/subapp` and `relPath = subapp/feature/Foo.kt`)
        Path repoName = repoRoot.toAbsolutePath().normalize().getFileName();
        if (repoName != null) {
            String prefix = repoName.toString() + "/";
            if (normalizedRel.startsWith(prefix)) {
                String stripped = normalizedRel.substring(prefix.length());
                abs = repoRoot.resolve(stripped).normalize();
                matched = matchModulesByPath(abs, graph);
                return !matched.isEmpty() && isShared(abs, graph, matched.get(0)) ? List.of() : matched;
            }
        }
        return matched;
    }

    /**
     * Whether a file in the directory of {@code moduleId} has to count as in no module. For
     * {@code include("services:rates")} Gradle makes a project {@code :services} too, so
     * {@code services/config/today.txt} is in the directory of a module that nobody wrote and nothing
     * depends on, while {@code :services:rates} may copy it. This holds for every file below a module
     * that has other modules below it and no build script. With a build script, or with no modules below
     * it, the module keeps the files in its {@code src}, and only a module with a build script and no
     * modules below it keeps the others.
     */
    private static boolean isShared(Path file, WorkspaceGraph graph, String moduleId) {
        Path dir = canonicalPath(graph.modules().get(moduleId).dir());
        Path inModule = dir.relativize(canonicalPath(file));
        boolean inSource = inModule.getNameCount() > 1 && inModule.startsWith("src");
        boolean hasScript = hasBuildScript(dir);
        if (hasScript && inSource) return false;
        if (!hasScript && !inSource) return true;
        for (ModuleNode other : graph.modules().values()) {
            Path below = canonicalPath(other.dir());
            if (!below.equals(dir) && below.startsWith(dir)) return true;
        }
        return false;
    }

    /** A build can name its scripts after the modules ({@code rates/rates.gradle}). */
    private static boolean hasBuildScript(Path dir) {
        if (findBuildFile(dir) != null) return true;
        try (var scripts = Files.newDirectoryStream(dir, "*.{gradle,gradle.kts}")) {
            return scripts.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    private static Path canonicalPath(Path p) {
        if (p == null) return null;
        Path norm = p.toAbsolutePath().normalize();
        try {
            return norm.toRealPath();
        } catch (IOException e) {
            // For deleted files (e.g. deleted tests under symlinked roots like /var -> /private/var),
            // canonicalize the nearest existing ancestor and re-attach the missing suffix.
            Path cur = norm.getParent();
            List<Path> tail = new ArrayList<>();
            if (norm.getFileName() != null) tail.add(norm.getFileName());
            while (cur != null && !Files.exists(cur)) {
                if (cur.getFileName() != null) tail.add(cur.getFileName());
                cur = cur.getParent();
            }
            if (cur != null) {
                try {
                    Path base = cur.toRealPath();
                    for (int i = tail.size() - 1; i >= 0; i--) {
                        base = base.resolve(tail.get(i));
                    }
                    return base;
                } catch (IOException ignored) {
                    // Fall through to normalized path
                }
            }
            return norm;
        }
    }

    private static List<String> matchModulesByPath(Path abs, WorkspaceGraph graph) {
        Path normAbs = canonicalPath(abs);
        int bestLen = -1;
        List<String> bestIds = new ArrayList<>();
        for (ModuleNode node : graph.modules.values()) {
            Path normDir = canonicalPath(node.dir);
            if (normAbs.startsWith(normDir)) {
                int len = normDir.toString().length();
                if (len > bestLen) {
                    bestLen = len;
                    bestIds.clear();
                    bestIds.add(node.id);
                } else if (len == bestLen) {
                    bestIds.add(node.id);
                }
            }
        }
        return bestIds;
    }

    private static List<String> extractDeclaredInternalNames(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Matcher pm = PACKAGE_DECL.matcher(text);
        String pkg = pm.find() ? pm.group(1).replace('.', '/') + "/" : "";
        List<String> names = new ArrayList<>();
        Matcher tm = TYPE_DECL.matcher(text);
        while (tm.find()) {
            names.add(pkg + tm.group(1));
        }
        String fileName = file.getFileName().toString();
        if (fileName.endsWith(".kt")) {
            names.add(pkg + fileName.substring(0, fileName.length() - 3) + "Kt");
        }
        return names;
    }

    private static String extractOwner(String atom) {
        if (atom.startsWith("H:")) return atom.substring(2);
        if (atom.startsWith("M:") || atom.startsWith("F:")) {
            int hash = atom.indexOf('#');
            if (hash > 2) return atom.substring(2, hash);
        }
        return null;
    }

    /** Returns whether {@code relPath} would be classified as non-code without golden FILE:/RES: atoms. */
    public static boolean mightBeNonCodeFile(String relPath) {
        return isNonCodeFile(relPath, Set.of());
    }

    /**
     * Whether no test can depend on the file. A build can copy any other file onto a test's classpath, under
     * another name too ({@code processResources { from("$rootDir/config"); rename(...) }}), and then no recorded
     * name matches it. So documentation, images and files below {@code config/} or {@code docs/} count as a
     * change: of their module, or of every module if they are in none.
     */
    private static boolean isNonCodeFile(String relPath, Set<String> dynamicResourceOrFilePaths) {
        String norm = relPath.replace('\\', '/');
        String lower = norm.toLowerCase();
        // Never treat Gradle version catalogs, wrapper/toolchain files, or build scripts as non-code
        if (lower.endsWith(".versions.toml")
                || lower.endsWith(".gradle")
                || lower.endsWith(".gradle.kts")
                || lower.endsWith("gradle.properties")
                || lower.endsWith("gradle.lockfile")
                || lower.startsWith("gradle/wrapper/")
                || lower.equals("gradlew")
                || lower.equals("gradlew.bat")) {
            return false;
        }
        // Never skip files inside module source/resource/res/assets trees (tests read resources like data.txt!)
        String slashNorm = "/" + lower;
        if (slashNorm.contains("/src/")) {
            return false;
        }
        // Never skip any file tracked by golden FILE: or RES: atoms
        if (dynamicResourceOrFilePaths != null && !dynamicResourceOrFilePaths.isEmpty()) {
            if (dynamicResourceOrFilePaths.contains(norm)) return false;
            for (String tracked : dynamicResourceOrFilePaths) {
                if (!tracked.isEmpty() && (norm.endsWith("/" + tracked) || norm.equals(tracked))) {
                    return false;
                }
                if (tracked.endsWith("/") && (tracked.equals("./") || norm.startsWith(tracked))) return false;
            }
        }
        return lower.endsWith(".swift")
                || lower.endsWith(".pbxproj")
                || slashNorm.endsWith("/.editorconfig")
                || lower.startsWith(".github/")
                || lower.startsWith(".claude/")
                || lower.startsWith(".agents/")
                || lower.startsWith(".codex/");
    }

    private static boolean isModuleBuildScript(String relPath) {
        return relPath.endsWith("build.gradle.kts") || relPath.endsWith("build.gradle");
    }

    private static boolean isGlobalBuildConfig(String relPath, List<String> owningModules, WorkspaceGraph graph) {
        String norm = relPath.replace('\\', '/');
        String lower = norm.toLowerCase();
        if (lower.endsWith("settings.gradle.kts")
                || lower.endsWith("settings.gradle")
                || lower.endsWith(".versions.toml")
                || lower.endsWith("gradle.properties")
                || lower.endsWith("gradle.lockfile")
                || lower.startsWith("gradle/wrapper/")
                || lower.equals("gradlew")
                || lower.equals("gradlew.bat")
                || lower.equals(".java-version")
                || lower.equals(".sdkmanrc")
                || lower.equals(".tool-versions")
                || lower.equals("jdk.properties")
                || norm.startsWith("buildSrc/")
                || norm.startsWith("build-logic/")
                || norm.contains("/build-logic/")
                || norm.contains("/buildSrc/")) {
            return true;
        }
        // Any included build declared in pluginManagement (e.g. `plugins/`) or providing Gradle plugins
        if (graph != null && graph.pluginComposites() != null && !graph.pluginComposites().isEmpty()) {
            for (String pc : graph.pluginComposites()) {
                String prefix = pc.replace('\\', '/');
                if (!".".equals(prefix) && (norm.equals(prefix) || norm.startsWith(prefix + "/"))) {
                    return true;
                }
            }
            if (owningModules != null) {
                for (String modId : owningModules) {
                    ModuleNode node = graph.modules().get(modId);
                    if (node != null && graph.pluginComposites().contains(node.compositeRoot())) {
                        return true;
                    }
                }
            }
        }
        // Only root/composite-root build.gradle(.kts) (not owned by a specific module) is global
        if (isModuleBuildScript(norm)) {
            if (owningModules != null && !owningModules.isEmpty()) {
                return false;
            }
            return true;
        }
        return false;
    }

    /** Extracts {@code includeBuild("...")} paths inside any {@code pluginManagement { ... }} block. */
    private static Set<String> extractPluginManagementIncludeBuilds(String settingsContent) {
        Set<String> out = new TreeSet<>();
        int idx = 0;
        while ((idx = settingsContent.indexOf("pluginManagement", idx)) >= 0) {
            int brace = settingsContent.indexOf('{', idx + "pluginManagement".length());
            if (brace < 0) break;
            int depth = 0;
            int end = -1;
            for (int i = brace; i < settingsContent.length(); i++) {
                char c = settingsContent.charAt(i);
                if (c == '{') depth++;
                else if (c == '}') {
                    if (--depth == 0) {
                        end = i;
                        break;
                    }
                }
            }
            if (end < 0) break;
            String block = settingsContent.substring(brace + 1, end);
            Matcher m = INCLUDE_BUILD.matcher(block);
            while (m.find()) {
                out.add(m.group(1));
            }
            idx = end + 1;
        }
        return out;
    }

    /** Heuristic: whether a composite build root defines Gradle convention plugins. */
    private static boolean isGradlePluginBuild(Path subRoot) {
        Path buildFile = findBuildFile(subRoot);
        if (buildFile == null) return false;
        try {
            String text = Files.readString(buildFile, StandardCharsets.UTF_8);
            return text.contains("java-gradle-plugin")
                    || text.contains("kotlin-dsl")
                    || text.contains("groovy-gradle-plugin")
                    || text.contains("gradlePlugin");
        } catch (IOException e) {
            return false;
        }
    }

    private static String qualifyModule(String compositeRoot, String modPath) {
        return ".".equals(compositeRoot) ? modPath : compositeRoot + modPath;
    }

    private static Path findSettingsFile(Path dir) {
        Path kts = dir.resolve("settings.gradle.kts");
        if (Files.isRegularFile(kts)) return kts;
        Path groovy = dir.resolve("settings.gradle");
        return Files.isRegularFile(groovy) ? groovy : null;
    }

    private static Path findBuildFile(Path dir) {
        Path kts = dir.resolve("build.gradle.kts");
        if (Files.isRegularFile(kts)) return kts;
        Path groovy = dir.resolve("build.gradle");
        return Files.isRegularFile(groovy) ? groovy : null;
    }
}
