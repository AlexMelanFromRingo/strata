plugins {
    id("io.papermc.paperweight.userdev")
}

dependencies {
    paperweight.paperDevBundle("26.1.2.build.74-stable")

    // The plugin jar (shadowJar) bundles strata-format and this adapter; only compile against them here
    compileOnly(project(":strata-plugin"))
    compileOnly(project(":strata-format"))
}
