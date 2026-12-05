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

rootProject.name = "Cookie Extractor"
include(":app")

// COK-56: the libadb the Chrome mode drives is vendored into this repository
// (provenance and licenses in third_party/libadb/README.md), so every build,
// F-Droid's included, compiles it from source instead of resolving it from a
// local Maven repository only the development machine had.
include(":third_party:libadb")
