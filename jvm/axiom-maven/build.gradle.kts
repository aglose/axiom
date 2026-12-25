plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Maven brings all of these itself: the jar holds nothing but Axiom's own classes
dependencies {
    compileOnly("org.apache.maven:maven-core:3.9.9")
    compileOnly("javax.inject:javax.inject:1")
}

tasks.jar {
    archiveFileName.set("axiom-maven.jar")
}
