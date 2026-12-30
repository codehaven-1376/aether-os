pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "aether-os"

include(
    ":app",
    ":core-common",
    ":core-reflex",
    ":core-graph",
    ":core-voice",
    ":core-vision-qc",
    ":core-jni-llm",
    ":core-lab",
    ":core-swarm",
)
