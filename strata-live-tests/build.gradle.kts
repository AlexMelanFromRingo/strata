// End-to-end checks on real Paper servers (Task 13). The servers run as child processes in <root>/run/live/, from the
// Paper jars cached (and sha256-checked) in <root>/run/cache/paper/. They take many minutes, so they never run in
// `build`/`check`: only `./gradlew :strata-live-tests:liveTest` runs them (the scenarios are tagged "live"). The
// harness's own tests that start no server (BenchDriverTest, PaperServerTest) run in `build`.

// PaperFingerprint (the expected outcome of the untested-build scenario) lives in strata-plugin, whose jar task is
// disabled (the shadow jar is the deliverable): its main source set output is used, as the adapter modules do.
evaluationDependsOn(":strata-plugin")
val pluginMain = project(":strata-plugin").the<SourceSetContainer>()["main"]

dependencies {
    testImplementation(project(":strata-format"))
    testImplementation(pluginMain.output)
    // Paper writes deflate by default, but the reader may meet lz4 regions (R3)
    testImplementation("at.yawk.lz4:lz4-java:1.10.1")
}

// The regular test task runs everything except the live scenarios, which would start Paper servers in `build`.
tasks.test {
    useJUnitPlatform {
        excludeTags("live")
    }
}

// Test code only: no jar
tasks.jar {
    enabled = false
}

val pluginJar = project(":strata-plugin").tasks.named("shadowJar")
val cliJar = project(":strata-cli").tasks.named("shadowJar")

tasks.register<Test>("liveTest") {
    group = "verification"
    description = "Starts real Paper 26.1.2 and 26.3 servers and runs the end-to-end scenarios (slow; not in build)."
    val testSourceSet = sourceSets["test"]
    testClassesDirs = testSourceSet.output.classesDirs
    classpath = testSourceSet.runtimeClasspath
    useJUnitPlatform {
        includeTags("live")
    }
    dependsOn(pluginJar, cliJar)
    val runRoot = rootProject.layout.projectDirectory.dir("run").asFile
    systemProperty("strata.live.run", runRoot.absolutePath)
    systemProperty("strata.live.pluginJar", pluginJar.get().outputs.files.singleFile.absolutePath)
    systemProperty("strata.live.cliJar", cliJar.get().outputs.files.singleFile.absolutePath)
    // A selection that matches no scenario fails (LiveScenariosTest.selectionMatchesSomething).
    // -Dstrata.live.versions=26.3 (comma-separated) runs one version only; -Dstrata.live.only=<method name substring>
    for (key in listOf("strata.live.versions", "strata.live.only")) {
        providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
    }
    // Servers, worlds and logs are outside Gradle's view: never up to date, never from the cache.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("it runs real servers") { true }
    maxHeapSize = "1g"
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The stage-1 measurements (Task 14): the generated corpus and the MSPT pairs, on real servers. Hours, not minutes:
// never part of `build` or `liveTest`. ./gradlew :strata-live-tests:bench --args="<command> ..." (see BenchDriver).
tasks.register<JavaExec>("bench") {
    group = "verification"
    description = "Runs BenchDriver: generates the corpus or runs the MSPT pairs on real Paper servers (slow)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "org.alex_melan.strata.live.BenchDriver"
    dependsOn(pluginJar, cliJar)
    val runRoot = rootProject.layout.projectDirectory.dir("run").asFile
    systemProperty("strata.live.run", runRoot.absolutePath)
    systemProperty("strata.live.pluginJar", pluginJar.get().outputs.files.singleFile.absolutePath)
    systemProperty("strata.live.cliJar", cliJar.get().outputs.files.singleFile.absolutePath)
    // -Dstrata.bench.serverJvmArgs="<args>" (e.g. a flight recording) for the servers BenchDriver starts
    // -Dstrata.bench.pregenRate=<chunks per tick>: the same work per tick in every run (see BenchDriver)
    // -Dstrata.bench.nether=<radius>: gives the recompression something to do (see BenchDriver)
    for (key in listOf("strata.bench.serverJvmArgs", "strata.bench.pregenRate", "strata.bench.nether")) {
        providers.systemProperty(key).orNull?.let { systemProperty(key, it) }
    }
    maxHeapSize = "1g"
}
