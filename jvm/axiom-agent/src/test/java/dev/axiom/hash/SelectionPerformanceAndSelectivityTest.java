package dev.axiom.hash;

import static dev.axiom.hash.SharedJarFixture.row;
import static dev.axiom.hash.SharedJarFixture.writeJar;
import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.cli.AxiomMain;
import dev.axiom.cli.SelectionProfile;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.store.AxiomBinaryStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Regression tests for selectivity fixes and Issue #41 selection performance optimizations:
 * <ul>
 *   <li>AGP {@code build/tmp/kotlin-classes/} and {@code build/tmp/kapt3/classes/} classification as
 *       {@link TaskEnvironments.EntryKind#REPO_CLASSES_DIR} (surgical selection on body edits,
 *       conservative on non-class resources or unverified bytes).</li>
 *   <li>Dormant ArchUnit JUnit 5 JARs ({@code archunit-junit5*}) allowing narrowing when
 *       {@code archunit_absent} is attested, and staying conservative otherwise.</li>
 *   <li>Parameterized JUnit 4/5 tests not spuriously re-selected as {@code NEW_TASK_MEMBER} under
 *       narrowed {@code TASK:} changes, while truly unwitnessed tests remain conservatively selected.</li>
 *   <li>Opt-in {@link SelectionProfile} ({@code --profile} / {@code --profile-out}): off by default,
 *       records all phase timings and counts, emits no local paths or property values.</li>
 *   <li>Indexed {@code .axb} selection parity with {@code .axg} and content-addressed
 *       {@code MOD_JAR_CACHE} cold/warm equivalence and invalidation.</li>
 * </ul>
 */
class SelectionPerformanceAndSelectivityTest {

    @TempDir
    Path tmp;

    @Test
    void agpKotlinTmpClassesAndKaptDirsSelectOnlyAffectedTest() throws Exception {
        Path repo = tmp.resolve("repo");
        Path kotlinClasses = repo.resolve("app/build/tmp/kotlin-classes/debug");
        Path kaptClasses = repo.resolve("app/build/tmp/kapt3/classes/debug");
        Path appTestClasses = repo.resolve("app/build/tmp/kotlin-classes/debugUnitTest");

        byte[] serviceV1 = simpleServiceBytes("demo/KtService", 1, 10);
        byte[] kaptV1 = simpleServiceBytes("demo/GeneratedAdapter", 5, 50);
        writeBytes(kotlinClasses.resolve("demo/KtService.class"), serviceV1);
        writeBytes(kaptClasses.resolve("demo/GeneratedAdapter.class"), kaptV1);
        writeTestClass(appTestClasses, "demo/AppTest", List.of("usesFirst", "usesSecond", "usesKapt"));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "testDebugUnitTest", repo.resolve("app"),
                        List.of(appTestClasses, kotlinClasses, kaptClasses), List.of(appTestClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"), String.join("\n",
                witness("demo.AppTest#usesFirst", repo.resolve("app"), "testDebugUnitTest",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesFirst()V",
                                "H:demo/KtService", "M:demo/KtService#first()I"), true),
                witness("demo.AppTest#usesSecond", repo.resolve("app"), "testDebugUnitTest",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesSecond()V",
                                "H:demo/KtService", "M:demo/KtService#second()I"), true),
                witness("demo.AppTest#usesKapt", repo.resolve("app"), "testDebugUnitTest",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesKapt()V",
                                "H:demo/GeneratedAdapter", "M:demo/GeneratedAdapter#first()I"), true)));

        Path goldenAxg = tmp.resolve("golden.axg");
        Path goldenAxb = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, goldenAxg, "android", null, true, manifest);
        AxiomBinaryStore.writeBinary(goldenAxb, AxiomMain.readGolden(goldenAxg));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        // 1. Edit only KtService#first() body -> ONLY usesFirst is selected (not usesSecond or usesKapt)
        writeBytes(kotlinClasses.resolve("demo/KtService.class"), simpleServiceBytes("demo/KtService", 2, 10));
        AxiomMain.SelectionResult resAxg = AxiomMain.computeSelection(repo, goldenAxg, "android", rows);
        AxiomMain.SelectionResult resAxb = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);

        assertEquals(Set.of("demo.AppTest#usesFirst"), resAxg.toRun(),
                "AGP build/tmp/kotlin-classes edit must select only the affected test");
        assertEquals(Set.of("demo.AppTest#usesSecond", "demo.AppTest#usesKapt"), resAxg.toSkip());
        assertTrue(resAxg.taskChanges().isEmpty(), "TASK: must not change on tracked class body edit");
        assertEquals(resAxg.toRun(), resAxb.toRun());
        assertEquals(resAxg.toSkip(), resAxb.toSkip());
        assertEquals(resAxg.changedAtoms(), resAxb.changedAtoms());

        // 2. Edit only GeneratedAdapter#first() body in kapt3/classes -> ONLY usesKapt (plus usesFirst still edited)
        writeBytes(kaptClasses.resolve("demo/GeneratedAdapter.class"), simpleServiceBytes("demo/GeneratedAdapter", 6, 50));
        AxiomMain.SelectionResult resKapt = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#usesFirst", "demo.AppTest#usesKapt"), resKapt.toRun());
        assertEquals(Set.of("demo.AppTest#usesSecond"), resKapt.toSkip());

        // 3. Compile-only .kotlin_module metadata stays surgical, while a runtime resource file invalidates TASK:
        writeBytes(kotlinClasses.resolve("META-INF/extra.kotlin_module"), "v2".getBytes(StandardCharsets.UTF_8));
        AxiomMain.SelectionResult resKtMeta = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#usesFirst", "demo.AppTest#usesKapt"), resKtMeta.toRun(),
                "Compile-only .kotlin_module metadata must not invalidate TASK:");

        writeBytes(kotlinClasses.resolve("demo/runtime.properties"), "k=v2\n".getBytes(StandardCharsets.UTF_8));
        AxiomMain.SelectionResult resNonClass = AxiomMain.computeSelection(repo, goldenAxb, "android", rows);
        assertEquals(Set.of("demo.AppTest#usesFirst", "demo.AppTest#usesSecond", "demo.AppTest#usesKapt"),
                resNonClass.toRun(), "Runtime non-class file change inside kotlin-classes dir must invalidate TASK:");
    }

    @Test
    void dormantArchUnitJunit5JarsAllowNarrowingWhenAttested() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/main");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve("core/build/libs/core.jar");
        Path extDir = tmp.resolve("ext");
        Path archJunit5 = extDir.resolve("archunit-junit5-1.3.0.jar");
        Path archJunit5Api = extDir.resolve("archunit-junit5-api-1.3.0.jar");
        Path archJunit5Engine = extDir.resolve("archunit-junit5-engine-1.3.0.jar");

        byte[] dummyClass = simpleServiceBytes("com/tngtech/archunit/junit/AnalyzeClasses", 1, 2);
        writeJar(archJunit5, Map.of("com/tngtech/archunit/junit/AnalyzeClasses.class", dummyClass));
        writeJar(archJunit5Api, Map.of("com/tngtech/archunit/junit/AnalyzeClasses.class", dummyClass));
        writeJar(archJunit5Engine, Map.of("com/tngtech/archunit/junit/AnalyzeClasses.class", dummyClass));

        byte[] coreV1 = simpleServiceBytes("demo/Core", 1, 10);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("usesFirst", "usesSecond"));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "test", repo.resolve("app"),
                        List.of(appTestClasses, coreJar, archJunit5, archJunit5Api, archJunit5Engine),
                        List.of(appTestClasses))));

        // Case A: archunit_absent=true -> narrowing succeeds
        Path witnessAbsent = tmp.resolve("witness-absent");
        Files.createDirectories(witnessAbsent);
        Files.writeString(witnessAbsent.resolve("app.jsonl"), String.join("\n",
                witness("demo.AppTest#usesFirst", repo.resolve("app"), "test",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesFirst()V",
                                "H:demo/Core", "M:demo/Core#first()I"), true),
                witness("demo.AppTest#usesSecond", repo.resolve("app"), "test",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesSecond()V",
                                "H:demo/Core", "M:demo/Core#second()I"), true)));
        Path goldenAbsent = tmp.resolve("golden-absent.axb");
        Path goldenAbsentAxg = tmp.resolve("golden-absent.axg");
        AxiomMain.runSnapshot(repo, witnessAbsent, goldenAbsentAxg, null, null, true, manifest);
        AxiomBinaryStore.writeBinary(goldenAbsent, AxiomMain.readGolden(goldenAbsentAxg));

        // Case B: archunit_absent=false -> must stay conservative
        Path witnessUnknown = tmp.resolve("witness-unknown");
        Files.createDirectories(witnessUnknown);
        Files.writeString(witnessUnknown.resolve("app.jsonl"), String.join("\n",
                witness("demo.AppTest#usesFirst", repo.resolve("app"), "test",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesFirst()V",
                                "H:demo/Core", "M:demo/Core#first()I"), false),
                witness("demo.AppTest#usesSecond", repo.resolve("app"), "test",
                        List.of("H:demo/AppTest", "M:demo/AppTest#usesSecond()V",
                                "H:demo/Core", "M:demo/Core#second()I"), false)));
        Path goldenUnknown = tmp.resolve("golden-unknown.axg");
        AxiomMain.runSnapshot(repo, witnessUnknown, goldenUnknown, null, null, true, manifest);

        // Edit Core#first() and add an enclosed Kotlin lambda demo/Core$first$1 into core.jar
        byte[] coreV2 = simpleServiceBytes("demo/Core", 2, 10);
        byte[] lambdaBytes = kotlinEnclosedLambdaBytes("demo/Core$first$1", "demo/Core", "first", "()I");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV2);
        writeBytes(coreClasses.resolve("demo/Core$first$1.class"), lambdaBytes);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV2, "demo/Core$first$1.class", lambdaBytes));

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        AxiomMain.SelectionResult narrowedRes = AxiomMain.computeSelection(repo, goldenAbsent, null, rows);
        assertEquals(Set.of("demo.AppTest#usesFirst"), narrowedRes.toRun(),
                "Dormant archunit-junit5* JARs with archunit_absent=true must allow narrowing");
        assertEquals(Set.of("demo.AppTest#usesSecond"), narrowedRes.toSkip());
        assertTrue(narrowedRes.taskChanges().values().iterator().next().narrowed());

        AxiomMain.SelectionResult conservativeRes = AxiomMain.computeSelection(repo, goldenUnknown, null, rows);
        assertEquals(Set.of("demo.AppTest#usesFirst", "demo.AppTest#usesSecond"), conservativeRes.toRun(),
                "Without archunit_absent attestation, archunit-junit5* JARs must stay conservative");
        assertFalse(conservativeRes.taskChanges().values().iterator().next().narrowed());
    }

    @Test
    void parameterizedTestsAreNotSpuriouslySelectedUnderNarrowedTaskChange() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreClasses = repo.resolve("core/build/classes/kotlin/main");
        Path appTestClasses = repo.resolve("app/build/classes/kotlin/test");
        Path coreJar = repo.resolve("core/build/libs/core.jar");

        byte[] coreV1 = simpleServiceBytes("demo/Core", 1, 10);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));

        // ParamTest has: usesFirst (affected), cases (parameterized JUnit 4), neverWitnessed (unwitnessed @Disabled)
        writeTestClass(appTestClasses, "demo/ParamTest", List.of("usesFirst", "cases", "neverWitnessed"));
        // Param5Test has: cases5 (parameterized JUnit 5 with signature suffix)
        writeTestClass(appTestClasses, "demo/Param5Test", List.of("cases5"));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "test", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"), String.join("\n",
                witness("demo.ParamTest#usesFirst", repo.resolve("app"), "test",
                        List.of("H:demo/ParamTest", "M:demo/ParamTest#usesFirst()V",
                                "H:demo/Core", "M:demo/Core#first()I"), true),
                witness("demo.ParamTest#cases[0]", repo.resolve("app"), "test",
                        List.of("H:demo/ParamTest", "M:demo/ParamTest#cases()V",
                                "H:demo/Core", "M:demo/Core#second()I"), true),
                witness("demo.ParamTest#cases[1]", repo.resolve("app"), "test",
                        List.of("H:demo/ParamTest", "M:demo/ParamTest#cases()V",
                                "H:demo/Core", "M:demo/Core#second()I"), true),
                witness("demo.Param5Test#cases5(String)[1]", repo.resolve("app"), "test",
                        List.of("H:demo/Param5Test", "M:demo/Param5Test#cases5()V",
                                "H:demo/Core", "M:demo/Core#second()I"), true)));

        Path goldenAxg = tmp.resolve("golden.axg");
        Path goldenAxb = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, goldenAxg, null, null, true, manifest);
        AxiomBinaryStore.writeBinary(goldenAxb, AxiomMain.readGolden(goldenAxg));

        // Edit Core#first() and add enclosed Kotlin lambda -> TASK: changes and narrows
        byte[] coreV2 = simpleServiceBytes("demo/Core", 2, 10);
        byte[] lambdaBytes = kotlinEnclosedLambdaBytes("demo/Core$first$1", "demo/Core", "first", "()I");
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV2);
        writeBytes(coreClasses.resolve("demo/Core$first$1.class"), lambdaBytes);
        writeJar(coreJar, orderedMap("demo/Core.class", coreV2, "demo/Core$first$1.class", lambdaBytes));

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        AxiomMain.SelectionResult res = AxiomMain.computeSelection(repo, goldenAxb, null, rows);

        // Exact selection: usesFirst (impacted) + neverWitnessed (genuinely unwitnessed conservative floor).
        // Parameterized methods cases[0], cases[1], cases5(String)[1] MUST NOT be spuriously re-selected as bare keys!
        assertEquals(Set.of("demo.ParamTest#usesFirst", "demo.ParamTest#neverWitnessed"), res.toRun(),
                "Parameterized methods already witnessed in the task must not be re-selected as NEW_TASK_MEMBER");
        assertEquals(Set.of("demo.ParamTest#cases[0]", "demo.ParamTest#cases[1]", "demo.Param5Test#cases5(String)[1]"),
                res.toSkip());
    }

    @Test
    void selectionProfileIsOffByDefaultAndEmitsNoPathsOrSecretPropsWhenEnabled() throws Exception {
        Path repo = tmp.resolve("secret-workspace-dir-999");
        Path coreClasses = repo.resolve("core/build/classes/java/main");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path coreJar = repo.resolve("core/build/libs/core.jar");

        byte[] coreV1 = simpleServiceBytes("demo/Core", 1, 10);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));

        Path manifest = tmp.resolve("classpaths.tsv");
        String encodedProps = Base64.getEncoder().encodeToString(
                "secret.token=super-secret-value-xyz\n".getBytes(StandardCharsets.UTF_8));
        String baseRow = row(":app", "test", repo.resolve("app"),
                List.of(appTestClasses, coreJar), List.of(appTestClasses));
        String[] cols = baseRow.split("\t", -1);
        cols[4] = encodedProps;
        writeManifest(manifest, List.of(String.join("\t", cols)));

        Path witnessDir = tmp.resolve("witness");
        Files.createDirectories(witnessDir);
        Files.writeString(witnessDir.resolve("app.jsonl"),
                witness("demo.AppTest#t1", repo.resolve("app"), "test",
                        List.of("H:demo/AppTest", "M:demo/AppTest#t1()V",
                                "H:demo/Core", "M:demo/Core#first()I"), true));

        Path goldenAxg = tmp.resolve("golden.axg");
        Path goldenAxb = tmp.resolve("golden.axb");
        AxiomMain.runSnapshot(repo, witnessDir, goldenAxg, null, null, true, manifest);
        AxiomBinaryStore.writeBinary(goldenAxb, AxiomMain.readGolden(goldenAxg));

        // 1. Default select CLI: profiling OFF -> no profile header on stdout
        Path out1 = tmp.resolve("sel1.txt");
        String stdoutDefault = captureStdout(() -> assertEquals(0, AxiomMain.runCli(new String[]{
                "select", "--repo", repo.toString(), "--golden", goldenAxb.toString(),
                "--manifest", manifest.toString(), "--out", out1.toString()
        })));
        assertFalse(stdoutDefault.contains("[axiom-profile]"),
                "Selection profiling must be off by default");

        // 2. Opt-in --profile + --profile-out: emits all phase keys, no local paths, no secret property values
        Path out2 = tmp.resolve("sel2.txt");
        Path profileOut = tmp.resolve("profile.txt");
        String stdoutProfiled = captureStdout(() -> assertEquals(0, AxiomMain.runCli(new String[]{
                "select", "--repo", repo.toString(), "--golden", goldenAxb.toString(),
                "--manifest", manifest.toString(), "--out", out2.toString(),
                "--profile", "--profile-out", profileOut.toString()
        })));
        assertTrue(stdoutProfiled.contains("[axiom-profile]"));
        assertTrue(Files.isRegularFile(profileOut));

        String profText = Files.readString(profileOut, StandardCharsets.UTF_8);
        assertTrue(profText.startsWith("axiom-select-profile 1\n"));
        assertTrue(profText.contains("totalSelectWallMs="));
        assertTrue(profText.contains("computeSelectionWallMs="));
        assertTrue(profText.contains("manifestReadMs="));
        assertTrue(profText.contains("loadAndHashWallMs="));
        assertTrue(profText.contains("goldenLoadMs="));
        assertTrue(profText.contains("repoHashMs="));
        assertTrue(profText.contains("loadHashOverlapMs="));
        assertTrue(profText.contains("goldenIndexedMode=1"));
        assertTrue(profText.contains("taskEnvironmentsMs="));
        assertTrue(profText.contains("membershipDiscoveryMs="));
        assertTrue(profText.contains("atomDiffMs="));
        assertTrue(profText.contains("taskChangeAnalysisMs="));
        assertTrue(profText.contains("impactedSelectionMs="));
        assertTrue(profText.contains("postSelectMs="));
        assertTrue(profText.contains("peakHeapUsedBytes="));

        // Security / privacy invariant: never leak local paths or property values
        assertFalse(profText.contains("secret-workspace-dir-999"), "Profile must not contain local workspace paths");
        assertFalse(profText.contains("super-secret-value-xyz"), "Profile must not contain system property values");
        assertFalse(profText.contains(tmp.toString()), "Profile must not contain temp dir path");
        assertFalse(stdoutProfiled.contains("super-secret-value-xyz"), "Profile stdout must not leak property values");
    }

    @Test
    void modJarCacheMatchesColdAndInvalidatesWhenLooseClassesChangeOrDisappear() throws Exception {
        Path repo = tmp.resolve("repo");
        Path coreClasses = repo.resolve("core/build/classes/java/main");
        Path appTestClasses = repo.resolve("app/build/classes/java/test");
        Path coreJar = repo.resolve("core/build/libs/core.jar");

        byte[] coreV1 = simpleServiceBytes("demo/Core", 1, 10);
        writeBytes(coreClasses.resolve("demo/Core.class"), coreV1);
        writeJar(coreJar, Map.of("demo/Core.class", coreV1));
        writeTestClass(appTestClasses, "demo/AppTest", List.of("t1"));

        Path manifest = tmp.resolve("classpaths.tsv");
        writeManifest(manifest, List.of(
                row(":app", "test", repo.resolve("app"),
                        List.of(appTestClasses, coreJar), List.of(appTestClasses))));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);

        Path cacheDir = tmp.resolve("cache");
        String prevCacheDir = System.getProperty("axiom.cacheDir");
        String prevNoCache = System.getProperty("axiom.noCache");
        try {
            // Cold (no cache)
            System.setProperty("axiom.noCache", "true");
            var h1 = AxiomCanonicalHasher.hashRepositoryWithStats(repo, null);
            var cold = TaskEnvironments.computeDetailed(repo, rows, h1.looseClassByteHashes(), null, false, null, null);

            // Warm 1 (populates MOD_JAR_CACHE)
            System.clearProperty("axiom.noCache");
            System.setProperty("axiom.cacheDir", cacheDir.toString());
            SelectionProfile prof1 = new SelectionProfile();
            var warm1 = TaskEnvironments.computeDetailed(repo, rows, h1.looseClassByteHashes(), null, false, null, prof1);
            assertEquals(cold.atoms(), warm1.atoms());

            // Warm 2 (hits MOD_JAR_CACHE on same raw JAR)
            SelectionProfile prof2 = new SelectionProfile();
            var warm2 = TaskEnvironments.computeDetailed(repo, rows, h1.looseClassByteHashes(), null, false, null, prof2);
            assertEquals(cold.atoms(), warm2.atoms());
            assertTrue(prof2.formatSummary().contains("modJars=1") && prof2.formatSummary().contains("hit=1 miss=0"),
                    "Expected MOD_JAR_CACHE hit on second warm run:\n" + prof2.formatSummary());

            // Now mutate the loose .class WITHOUT updating core.jar (stale packaged JAR!)
            // Even though core.jar raw SHA-256 is unchanged (cache hit!), looseClassByteHashes changed so
            // TaskEnvironments MUST detect the mismatch and produce a DIFFERENT TASK: hash matching cold!
            byte[] coreV2 = simpleServiceBytes("demo/Core", 99, 10);
            writeBytes(coreClasses.resolve("demo/Core.class"), coreV2);
            var h2 = AxiomCanonicalHasher.hashRepositoryWithStats(repo, null);
            var warmStale = TaskEnvironments.computeDetailed(repo, rows, h2.looseClassByteHashes(), null, false, null, null);

            System.setProperty("axiom.noCache", "true");
            var coldStale = TaskEnvironments.computeDetailed(repo, rows, h2.looseClassByteHashes(), null, false, null, null);

            assertEquals(coldStale.atoms(), warmStale.atoms(),
                    "Warm MOD_JAR_CACHE must match cold when loose bytes diverge from packaged JAR");
            assertNotEquals(cold.atoms(), warmStale.atoms(),
                    "Stale packaged JAR must change TASK: hash even when raw JAR SHA-256 is cached");
        } finally {
            if (prevCacheDir == null) System.clearProperty("axiom.cacheDir");
            else System.setProperty("axiom.cacheDir", prevCacheDir);
            if (prevNoCache == null) System.clearProperty("axiom.noCache");
            else System.setProperty("axiom.noCache", prevNoCache);
        }
    }

    @Test
    void jarCacheReadsOnlyTheRequestedBucketAndRejectsTruncatedRecords() throws Exception {
        Path repo = tmp.resolve("repo");
        Path jar = repo.resolve("rates/build/libs/rates.jar");
        Path classes = repo.resolve("rates/build/classes/java/main");
        Path tests = repo.resolve("shop/build/classes/java/test");
        byte[] code = simpleServiceBytes("demo/Price", 1, 10);
        writeBytes(classes.resolve("demo/Price.class"), code);
        writeJar(jar, Map.of("demo/Price.class", code));
        writeTestClass(tests, "demo/PriceTest", List.of("t1"));
        Path manifest = tmp.resolve("classpath.tsv");
        writeManifest(manifest, List.of(row(":shop", "test", repo.resolve("shop"),
                List.of(tests, jar), List.of(tests))));
        var rows = AxiomRunner.readManifest(manifest);
        var hashes = AxiomCanonicalHasher.hashRepositoryWithStats(repo, null).looseClassByteHashes();
        Path cache = tmp.resolve("cache");
        String previous = System.getProperty("axiom.cacheDir");
        String disabled = System.getProperty("axiom.noCache");
        try {
            System.clearProperty("axiom.noCache");
            System.setProperty("axiom.cacheDir", cache.toString());
            var cold = TaskEnvironments.computeDetailed(repo, rows, hashes, null, false);
            Path folder = cache.resolve("modjar-digests-v4");
            Path bucket;
            try (var files = Files.list(folder)) {
                var entries = files.toList();
                assertEquals(1, entries.size());
                bucket = entries.get(0);
            }
            byte[] saved = Files.readAllBytes(bucket);
            // A different raw digest must see new resources. If it lands in another bucket,
            // publishing that entry must leave the first file untouched.
            byte[] original = Files.readAllBytes(jar);
            var oldTime = java.nio.file.attribute.FileTime.fromMillis(1000);
            Files.setLastModifiedTime(bucket, oldTime);
            for (int n = 0; ; n++) {
                assertTrue(n < 32, "no digest in a different bucket");
                writeJar(jar, Map.of("demo/Price.class", code, "units", new byte[] {(byte) n}));
                String digest = java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
                if (!bucket.getFileName().toString().startsWith(digest.substring(0, 1))) break;
            }
            var changed = TaskEnvironments.computeDetailed(repo, rows, hashes, null, false);
            assertNotEquals(cold.atoms(), changed.atoms());
            assertEquals(oldTime, Files.getLastModifiedTime(bucket));
            try (var files = Files.list(folder)) {
                assertEquals(2, files.count());
            }
            Files.write(jar, original);
            // A different cache directory must be loaded from disk, even in a long-lived JVM.
            for (boolean intact : List.of(true, false)) {
                Path other = tmp.resolve("copy-" + intact);
                Path file = other.resolve(cache.relativize(bucket));
                writeBytes(file, intact ? saved : java.util.Arrays.copyOf(saved, saved.length - 1));
                System.setProperty("axiom.cacheDir", other.toString());
                var profile = new SelectionProfile();
                var reloaded = TaskEnvironments.computeDetailed(repo, rows, hashes, null, false, null, profile);
                assertEquals(cold.atoms(), reloaded.atoms());
                assertEquals(intact ? 1 : 0, profile.taskModJarCacheHits.get());
                assertEquals(intact ? 0 : 1, profile.taskModJarCacheMisses.get());
            }
        } finally {
            if (previous == null) System.clearProperty("axiom.cacheDir");
            else System.setProperty("axiom.cacheDir", previous);
            if (disabled == null) System.clearProperty("axiom.noCache");
            else System.setProperty("axiom.noCache", disabled);
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private static String captureStdout(ThrowingRunnable action) throws Exception {
        PrintStream orig = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8)) {
            System.setOut(ps);
            action.run();
        } finally {
            System.setOut(orig);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void writeBytes(Path p, byte[] bytes) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, bytes);
    }

    private static void writeManifest(Path p, List<String> rows) throws IOException {
        Files.writeString(p, String.join("\n", rows) + "\n", StandardCharsets.UTF_8);
    }

    private static Map<String, byte[]> orderedMap(String k1, byte[] v1, String k2, byte[] v2) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    private static String witness(
            String testId, Path taskDir, String taskName, List<String> atoms, boolean archUnitAbsent) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"test\":\"").append(testId)
                .append("\",\"passed\":true,\"sealed\":true,\"duration_us\":1000,\"rec_v\":2")
                .append(",\"archunit_absent\":").append(archUnitAbsent)
                .append(",\"task_dir\":\"").append(taskDir.toString().replace("\\", "\\\\"))
                .append("\",\"task_name\":\"").append(taskName)
                .append("\",\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(atoms.get(i)).append('"');
        }
        sb.append("],\"taints\":[],\"lookups\":[]}");
        return sb.toString();
    }

    private static byte[] simpleServiceBytes(String internalName, int firstRet, int secondRet) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor m1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "first", "()I", null, null);
        m1.visitCode();
        m1.visitIntInsn(Opcodes.BIPUSH, firstRet);
        m1.visitInsn(Opcodes.IRETURN);
        m1.visitMaxs(1, 0);
        m1.visitEnd();

        MethodVisitor m2 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "second", "()I", null, null);
        m2.visitCode();
        m2.visitIntInsn(Opcodes.BIPUSH, secondRet);
        m2.visitInsn(Opcodes.IRETURN);
        m2.visitMaxs(1, 0);
        m2.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] kotlinEnclosedLambdaBytes(
            String internalName, String owner, String methodName, String methodDesc) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "kotlin/jvm/internal/Lambda",
                new String[]{"kotlin/jvm/functions/Function0"});
        cw.visitOuterClass(owner, methodName, methodDesc);
        AnnotationVisitor av = cw.visitAnnotation("Lkotlin/Metadata;", true);
        av.visit("k", 3);
        av.visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "invoke", "()Ljava/lang/Object;", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void writeTestClass(Path root, String internalName, List<String> methods) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        for (String m : methods) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
            mv.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 1);
            mv.visitEnd();
        }
        cw.visitEnd();
        writeBytes(root.resolve(internalName + ".class"), cw.toByteArray());
    }
}
