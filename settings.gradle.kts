pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

rootProject.name = "strata"

include(
    "strata-format",
    "strata-cli",
    "strata-agent",
    "strata-plugin",
    "strata-paper-v26_1_2",
    "strata-paper-v26_3",
    "strata-live-tests",
)
