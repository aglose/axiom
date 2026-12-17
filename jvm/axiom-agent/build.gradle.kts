plugins {
    `java-library`
    id("com.gradleup.shadow") version "8.3.6"
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":jvm:axiom-boot"))
    implementation("com.google.code.gson:gson:2.13.2") {
        // Keep compile-time annotations off the target application's class path.
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }
    implementation("org.ow2.asm:asm:9.7.1")
    implementation("org.ow2.asm:asm-commons:9.7.1")

    // Optional test-framework listener hooks (compile-only so target repo versions are never overridden)
    compileOnly("junit:junit:4.13.2")
    compileOnly("org.junit.platform:junit-platform-launcher:1.11.3")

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
    // The init scripts under gradle/ run in nested builds of generated projects (ExportInitScriptTest)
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

tasks.test {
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
    // The init scripts that tests run in nested Gradle builds
    val initScripts = rootProject.layout.projectDirectory.dir("gradle")
    inputs.dir(initScripts).withPropertyName("initScripts").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("axiom.test.initScripts", initScripts.asFile.absolutePath)
    doFirst {
        systemProperty("axiom.test.agentJar", agentJarFile.get().asFile.absolutePath)
        systemProperty("axiom.test.bootJar", bootJarFile.get().asFile.absolutePath)
    }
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
            "Can-Retransform-Classes" to "false",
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
