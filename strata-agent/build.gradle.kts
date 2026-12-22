// The Java agent of mode B (spec 6.2). Its classes are bundled into the plugin jar, which is also the agent's jar
// (-javaagent:plugins/strata-<version>.jar): strata-plugin's shadowJar writes the same manifest entry. It uses the JDK
// only (java.lang.classfile, java.lang.instrument).

dependencies {
    // Nullability annotations only; not needed at runtime.
    compileOnlyApi("org.jspecify:jspecify:1.0.0")
}

tasks.jar {
    manifest {
        attributes("Premain-Class" to "org.alex_melan.strata.agent.StrataAgent")
    }
}
