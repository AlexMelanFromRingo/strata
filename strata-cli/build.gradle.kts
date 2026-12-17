plugins {
    id("com.gradleup.shadow")
}

dependencies {
    implementation(project(":strata-format"))
    implementation("info.picocli:picocli:4.7.7")
    // Standalone CLI has no Paper to provide it (the plugin uses compileOnly)
    implementation("at.yawk.lz4:lz4-java:1.10.1")
}

// shadowJar is the only deliverable; a plain jar next to it would only invite shipping the wrong one
tasks.jar {
    enabled = false
}

tasks.shadowJar {
    // strata-cli-<version>.jar (no "-all" classifier)
    archiveClassifier = ""
    manifest {
        // The class itself is added together with the commands in a later task.
        attributes("Main-Class" to "org.alex_melan.strata.cli.StrataCli")
    }
}
