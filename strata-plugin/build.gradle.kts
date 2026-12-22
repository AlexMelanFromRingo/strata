plugins {
    id("com.gradleup.shadow")
}

// Adapter jars (compiled against different Paper dev bundles) that are bundled into the plugin jar.
// The adapters depend on this project through compileOnly, so this separate configuration is what
// keeps the project graph free of cycles.
val adapters = configurations.create("adapters") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")
    // Provided by Paper at runtime
    compileOnly("at.yawk.lz4:lz4-java:1.10.1")
    // Paper's own command-line parser (libraries/net/sf/jopt-simple 5.0.4 in Paper 26.1.2 and 26.3): the bootstrapper
    // reads the server's options (--world, --universe, --forceUpgrade...) exactly as Paper does (world guard, Task 12)
    compileOnly("net.sf.jopt-simple:jopt-simple:5.0.4")
    testImplementation("net.sf.jopt-simple:jopt-simple:5.0.4")

    // strata-format brings zstd-jni transitively (api); it is shaded in as-is, without relocation
    implementation(project(":strata-format"))
    // Mode B: the plugin jar is also the jar of the Java agent (Premain-Class below)
    implementation(project(":strata-agent"))

    // Unit tests run without a server: they touch Bukkit API types (configuration, World as a proxy) and read Anvil
    // lz4 data (R3), both of which Paper provides at runtime only.
    testImplementation("io.papermc.paper:paper-api:26.1.2.build.74-stable")
    testImplementation("at.yawk.lz4:lz4-java:1.10.1")
    testImplementation(testFixtures(project(":strata-format")))

    // Explicit configuration: paperweight also publishes a "reobf" variant, which we do not want
    // (Paper 26.x ships Mojang-mapped, so the plain jar is the final artifact).
    adapters(project(path = ":strata-paper-v26_1_2", configuration = "runtimeElements")) { isTransitive = false }
    adapters(project(path = ":strata-paper-v26_3", configuration = "runtimeElements")) { isTransitive = false }
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("paper-plugin.yml") {
        expand("version" to version)
    }
}

// shadowJar is the only deliverable; a plain jar next to it would only invite shipping the wrong one
tasks.jar {
    enabled = false
}

tasks.shadowJar {
    // strata-<version>.jar (no "-all" classifier)
    archiveBaseName = "strata"
    archiveClassifier = ""
    // Replaces the default (runtimeClasspath only): keep it and add the adapter jars
    configurations = listOf(project.configurations.runtimeClasspath.get(), adapters)
    // The licences of Strata and of what the jar contains.
    from(rootProject.file("LICENSE")) { into("META-INF") }
    from(rootProject.files("licenses/zstd.txt", "licenses/zstd-jni.txt")) { into("META-INF/licenses") }
    manifest {
        attributes("Premain-Class" to "org.alex_melan.strata.agent.StrataAgent")
    }
}
