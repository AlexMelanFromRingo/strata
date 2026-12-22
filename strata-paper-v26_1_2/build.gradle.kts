plugins {
    id("io.papermc.paperweight.userdev")
}

// The tests below put strata-plugin's compiled classes on their classpath. strata-plugin has no plain jar (its jar task
// is disabled: the shadow jar is the only deliverable), so a regular project dependency would resolve to a jar that is
// never built. Its main source set output (classes + resources) is used instead, which needs that project configured
// first.
evaluationDependsOn(":strata-plugin")
val pluginMain = project(":strata-plugin").the<SourceSetContainer>()["main"]

// The jar of the Java agent (mode B), as -javaagent takes it
val agentJar = configurations.create("agentJar") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// Tests on Paper's real classes that are the same for every version: mode B's, and the plugin's own
sourceSets.test {
    java.srcDir(project(":strata-agent").file("src/paperTest/java"))
    java.srcDir(project(":strata-plugin").file("src/paperTest/java"))
}

dependencies {
    paperweight.paperDevBundle("26.1.2.build.74-stable")

    // The plugin jar (shadowJar) bundles strata-format and this adapter; only compile against them here
    compileOnly(project(":strata-plugin"))
    compileOnly(project(":strata-format"))

    // Tests drive the adapter through Paper's real RegionFileStorage paths, without a server: they need the plugin core
    // and the format (which brings zstd-jni through its api dependency) at runtime, and lz4-java for Anvil data (R3).
    testImplementation(pluginMain.output)
    testImplementation(project(":strata-format"))
    testImplementation("at.yawk.lz4:lz4-java:1.10.1")
    testImplementation(project(":strata-agent"))
    agentJar(project(":strata-agent")) { isTransitive = false }
}

/** {@code -javaagent:<the jar>}, with the jar as an input of the task. */
class JavaAgent(@get:Classpath val jar: FileCollection) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-javaagent:${jar.singleFile.absolutePath}")
}

// Every test of this module again, with the agent (mode B), and those that need it
val agentTest = tasks.register<Test>("agentTest") {
    group = "verification"
    description = "Runs this module's tests in a JVM with the Strata agent (mode B)."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    jvmArgumentProviders.add(JavaAgent(agentJar))
    shouldRunAfter(tasks.test)
}
tasks.test {
    useJUnitPlatform { excludeTags("agent") }
}
tasks.check {
    dependsOn(agentTest)
}

tasks.withType<Test>().configureEach {
    // Minecraft's bootstrap (which the storage layer needs) loads joml, which uses sun.misc.Unsafe; JDK 24+ warns about
    // that on stderr (JEP 498). Allow it, as a Paper server effectively does, so the test output stays clean.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    // The bootstrapped registries plus a chunk at Paper's 500 MiB limit (oversizedChunkIsRefusedAndKeepsPreviousVersion)
    // do not fit in Gradle's default 512 MiB test heap.
    maxHeapSize = "2g"
}
