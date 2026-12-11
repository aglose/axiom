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
}

tasks.test {
    useJUnitPlatform()
}

// Self-contained agent + CLI jar with relocated ASM (`dev.axiom.shadow.asm.*`) so it NEVER
// clashes with Robolectric's SandboxClassLoader ASM or AGP's ASM on target test JVMs.
tasks.shadowJar {
    archiveFileName.set("axiom-agent-all.jar")
    archiveClassifier.set("")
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
