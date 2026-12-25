plugins {
    `java-library`
    id("com.gradleup.shadow") version "8.3.6"
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// String concatenation through invokedynamic builds its method handles again in every JVM, and Axiom
// runs in many short ones: the CLI, each worker and each test JVM of a capture.
tasks.compileJava {
    options.compilerArgs.add("-XDstringConcat=inline")
}

dependencies {
    implementation(project(":jvm:axiom-boot"))
    implementation("com.google.code.gson:gson:2.13.2") {
        // Keep compile-time annotations off the target application's class path.
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }
    implementation("org.ow2.asm:asm:9.11.1")
    implementation("org.ow2.asm:asm-commons:9.11.1")

    // Optional test-framework listener hooks (compile-only so target repo versions are never overridden)
    compileOnly("junit:junit:4.13.2")
    compileOnly("org.junit.platform:junit-platform-launcher:1.11.3")
    compileOnly("org.testng:testng:7.10.2")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.3")
    // Fixture-only: JUnit 4 runners that AxiomRunner must drive exactly as Gradle does
    testImplementation("junit:junit:4.13.2")
    testImplementation("pl.pragmatists:JUnitParams:1.1.1")
    // Fixture-only: a test that misuses Mockito, for the misuse report (MockitoMisuse)
    testImplementation("org.mockito:mockito-core:5.12.0")
    // Fixture-only: kotlin.Lazy, whose initializers the witness recorder follows
    testImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.0")
    // Fixture-only: real JaCoCo offline instrumentation for off-classpath vs runtime coverage regression tests
    testImplementation("org.jacoco:org.jacoco.core:0.8.14")
    testImplementation("org.jacoco:org.jacoco.agent:0.8.14:runtime")
    // The init scripts under gradle/ run in nested builds of generated projects (ExportInitScriptTest, FilterInitScriptTest)
    testImplementation(gradleTestKit())
}

// The JUnit Vintage engine, for runner tests on a class path that has it; not on this module's own
val vintageEngine: Configuration by configurations.creating
// Load the fixture compiler in its own class loader, outside the test and agent classpaths.
val kotlinCompiler: Configuration by configurations.creating {
    isCanBeConsumed = false
}
dependencies {
    kotlinCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.0")
    kotlinCompiler("org.jetbrains.kotlin:kotlin-stdlib:2.2.0")
    vintageEngine("org.junit.vintage:junit-vintage-engine:5.11.3") { isTransitive = false }
}

// `test` runs every test in one JVM. The lanes below run the same tests side by side.
val initScripts = layout.projectDirectory.dir("../../gradle")
val testKitHome = layout.projectDirectory.dir("../../.gradle/test-kit")
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    val compilerFiles: FileCollection = kotlinCompiler
    inputs.files(compilerFiles).withPropertyName("kotlinCompiler").withNormalizer(ClasspathNormalizer::class)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Daxiom.test.kotlinCompiler=" + compilerFiles.asPath)
    })
    val vintageFiles: FileCollection = vintageEngine
    inputs.files(vintageFiles).withPropertyName("vintageEngine").withNormalizer(ClasspathNormalizer::class)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Daxiom.test.vintageEngine=" + vintageFiles.asPath) })
    // Fixtures that fail, abort or are disabled on purpose; the runner tests run them
    filter { excludeTestsMatching("dev.axiom.fixtures.reconcile.*") }
    // The witness listener is on this module's own class path. Tests here open witness windows
    // of their own (AxiomProbes.beginTest), which must not overlap with windows for themselves.
    systemProperty("junit.platform.execution.listeners.deactivate", "dev.axiom.agent.AxiomJUnit5Listener")
    // JacocoCoverageCopiesTest executes offline-instrumented fixture classes via jacoco-agent runtime;
    // keep the test JVM from writing a stray jacoco.exec into the module working directory.
    systemProperty("jacoco-agent.output", "none")
    // End-to-end tests fork a JVM under the built agent, as a capture does
    val bootJar = project(":jvm:axiom-boot").tasks.named<Jar>("jar")
    dependsOn(tasks.shadowJar, bootJar)
    val agentJarFile = tasks.shadowJar.flatMap { it.archiveFile }
    val bootJarFile = bootJar.flatMap { it.archiveFile }
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Daxiom.test.agentJar=" + agentJarFile.get().asFile.absolutePath,
            "-Daxiom.test.bootJar=" + bootJarFile.get().asFile.absolutePath,
        )
    })
    // The init scripts that tests run in nested Gradle builds
    inputs.dir(initScripts).withPropertyName("initScripts").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("axiom.test.initScripts", initScripts.asFile.absolutePath)
    // The nested builds' own Gradle home. An empty one costs about 40 s, so it outlives `clean` and CI caches it.
    systemProperty("org.gradle.testkit.dir", testKitHome.asFile.absolutePath)
}

// Test lanes: the tests of `test`, split so that a lane is one JVM (tests set system properties, so
// they cannot share one) and the lanes take about as long as each other. A lane names whole classes
// or single methods. The last lane has no list: it runs whatever the others do not name, so a new
// or renamed test always runs. Same configuration cache = lanes of this project run in parallel:
//
//   gradle :jvm:axiom-agent:testLanes --configuration-cache                every test, all lanes
//   gradle :jvm:axiom-agent:testLanes --configuration-cache -Pshard=0/4    a quarter of the lanes (CI)
//
// CI has four runners, and every fourth lane goes to the same one. Lanes 2, 3 and 6 run nested Gradle builds
// and need the CPU: 2 and 6 have a runner to themselves, and 3 shares one with one other lane.
val lanes: List<List<String>> = listOf(
    listOf("dev.axiom.hash.NarrowingSoundnessOracleTest"),
    listOf("dev.axiom.runner.RunTimelineTest", "dev.axiom.runner.V034RunnerRegressionTest"),
    listOf("dev.axiom.agent.JacocoAgentOrderTest"),
    listOf("dev.axiom.ExportInitScriptTest", "dev.axiom.FilterInitScriptTest"),
    listOf(
        "dev.axiom.hash.ProactiveSelectivityRegressionTest", "dev.axiom.hash.KotlinRemovalTest",
        "dev.axiom.runner.MockitoMisuseTest",
    ),
    listOf("dev.axiom.V033RegressionTest"),
    listOf("dev.axiom.agent.ShadowInitCaptureTest"),
    listOf("dev.axiom.reference.SelectSpeedEquivalenceTest"),
    listOf(
        "dev.axiom.V031RegressionTest", "dev.axiom.V032RegressionTest", "dev.axiom.V034CliRegressionTest",
        "dev.axiom.runner.ReconciliationTest",
    ),
    listOf(), // everything else
)
val laneTasks = lanes.mapIndexed { i, tests ->
    tasks.register<Test>("testLane$i") {
        description = "Runs " + (if (tests.isEmpty()) "the tests that no other lane names" else tests.joinToString()) + "."
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            tests.forEach { includeTestsMatching(it) }
            if (tests.isEmpty()) lanes.flatten().forEach { excludeTestsMatching(it) }
        }
    }
}
tasks.register("testLanes") {
    group = "verification"
    description = "Runs every test in parallel lanes, or with -Pshard=I/N the lanes of shard I of N."
    val (shard, shards) = (findProperty("shard") as String? ?: "0/1").split("/").map(String::toInt)
    require(shard in 0 until shards) { "-Pshard=I/N needs 0 <= I < N" }
    dependsOn(laneTasks.filterIndexed { i, _ -> i % shards == shard })
}

// Self-contained agent + CLI jar with relocated ASM (`dev.axiom.shadow.asm.*`) so it NEVER
// clashes with Robolectric's SandboxClassLoader ASM or AGP's ASM on target test JVMs.
tasks.shadowJar {
    archiveFileName.set("axiom-agent-all.jar")
    archiveClassifier.set("")
    exclude("META-INF/versions/*/module-info.class")
    relocate("com.google.gson", "dev.axiom.shadow.gson")
    relocate("org.objectweb.asm", "dev.axiom.shadow.asm")
    manifest {
        attributes(
            "Premain-Class" to "dev.axiom.agent.AxiomAgent",
            "Agent-Class" to "dev.axiom.agent.AxiomAgent",
            "Can-Redefine-Classes" to "false",
            "Can-Retransform-Classes" to "true",
            "Main-Class" to "dev.axiom.cli.AxiomMain"
        )
    }
}

val agentJar by tasks.registering {
    dependsOn(tasks.shadowJar)
}

tasks.named("assemble") {
    dependsOn(tasks.shadowJar)
}
