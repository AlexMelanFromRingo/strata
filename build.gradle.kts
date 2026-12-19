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

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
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
