plugins {
    `java-test-fixtures`
}

dependencies {
    // Exposed as API: the plugin and the CLI get it transitively and shade it (never relocated: JNI).
    api("com.github.luben:zstd-jni:1.6.0-2")

    // Nullability annotations only; not needed at runtime.
    compileOnlyApi("org.jspecify:jspecify:1.0.0")

    // Provided by Paper at runtime in the plugin; bundled by the CLI. Tests read Anvil lz4 data.
    compileOnly("at.yawk.lz4:lz4-java:1.10.1")
    testImplementation("at.yawk.lz4:lz4-java:1.10.1")

    testFixturesImplementation(platform("org.junit:junit-bom:6.1.3"))
    testFixturesImplementation("org.junit.jupiter:junit-jupiter-api")
}
