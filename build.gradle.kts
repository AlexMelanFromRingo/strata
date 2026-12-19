plugins {
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24" apply false
    id("com.gradleup.shadow") version "9.6.1" apply false
}

allprojects {
    group = "org.alex_melan.strata"
    version = "0.1.0-SNAPSHOT"
}

subprojects {
    apply(plugin = "java-library")

    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion = JavaLanguageVersion.of(25)
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
    }

    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:6.1.3"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testImplementation"("org.assertj:assertj-core:3.27.7")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    // Slow crash/corruption sweeps are tagged @Tag("exhaustive"). The regular `test` task (and so `check`/`build`)
    // skips them; `exhaustiveTest` runs only them, over the same test classes and classpath. It is deliberately not
    // wired into `check`: run it on demand (./gradlew exhaustiveTest) and before a final review.
    val testSourceSet = the<SourceSetContainer>()["test"]
    val exhaustiveTest = tasks.register<Test>("exhaustiveTest") {
        group = "verification"
        description = "Runs only the slow tests tagged @Tag(\"exhaustive\"), which the regular test task excludes."
        testClassesDirs = testSourceSet.output.classesDirs
        classpath = testSourceSet.runtimeClasspath
        // Modules without any tagged test must not fail merely because nothing was discovered.
        failOnNoDiscoveredTests = false
        shouldRunAfter(tasks.named("test"))
    }

    tasks.withType<Test>().configureEach {
        val exhaustiveOnly = name == exhaustiveTest.name
        useJUnitPlatform {
            if (exhaustiveOnly) includeTags("exhaustive") else excludeTags("exhaustive")
        }
        // zstd-jni loads its native library via System.loadLibrary
        jvmArgs("--enable-native-access=ALL-UNNAMED")

        // Opt-in integration tests that read a real world: -Dstrata.it.world=<world directory> on the Gradle
        // command line. Without it (or empty) they are disabled. The world is not a task input, so such a run is
        // never reported UP-TO-DATE.
        val itWorld = providers.systemProperty("strata.it.world").orNull
        if (!itWorld.isNullOrBlank()) {
            systemProperty("strata.it.world", itWorld)
            outputs.upToDateWhen { false }
        }
    }
}
