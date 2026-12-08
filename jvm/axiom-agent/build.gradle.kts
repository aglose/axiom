plugins {
    `java-library`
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
}

tasks.test {
    useJUnitPlatform()
}

// Self-contained agent + CLI jar (bundles ASM + axiom-boot, zero Kotlin stdlib conflicts).
val agentJar by tasks.registering(Jar::class) {
    archiveFileName.set("axiom-agent-all.jar")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn(configurations.runtimeClasspath)
    from(sourceSets.main.get().output)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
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

tasks.named("assemble") {
    dependsOn(agentJar)
}
