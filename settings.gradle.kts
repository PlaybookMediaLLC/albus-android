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

rootProject.name = "albus-android"

include(":albus-core")

val coreOnly = providers.gradleProperty("albus.coreOnly")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
    .get()

if (!coreOnly) {
    include(":albus-android")
    include(":example")
}
