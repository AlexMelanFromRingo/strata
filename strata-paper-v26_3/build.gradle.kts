plugins {
    id("io.papermc.paperweight.userdev")
}

dependencies {
    paperweight.paperDevBundle("26.3.build.277-stable")

    // The plugin jar (shadowJar) bundles strata-format and this adapter; only compile against them here
    compileOnly(project(":strata-plugin"))
    compileOnly(project(":strata-format"))
}
