plugins {
    id("com.gradleup.shadow")
}

dependencies {
    implementation(project(":strata-format"))
    implementation("info.picocli:picocli:4.7.7")
    testImplementation(testFixtures(project(":strata-format")))
    // Standalone CLI has no Paper to provide it (the plugin uses compileOnly)
    implementation("at.yawk.lz4:lz4-java:1.10.1")
}

// shadowJar is the only deliverable; a plain jar next to it would only invite shipping the wrong one
tasks.jar {
    enabled = false
}

tasks.shadowJar {
    // The licences of Strata and of what the jar contains.
    from(rootProject.file("LICENSE")) { into("META-INF") }
    from(rootProject.fileTree("licenses")) { into("META-INF/licenses") }
    // strata-cli-<version>.jar (no "-all" classifier)
    archiveClassifier = ""
    manifest {
        attributes(
            "Main-Class" to "org.alex_melan.strata.cli.StrataCli",
            // zstd-jni loads its native library (and, on JDK 22+, uses FFM): without this the JVM prints a
            // "restricted method" warning on first use.
            "Enable-Native-Access" to "ALL-UNNAMED",
            "Implementation-Version" to project.version,
        )
    }
}
