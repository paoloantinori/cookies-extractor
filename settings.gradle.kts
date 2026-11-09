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
        // COK-48.7: instrumented local build of the fork (publishToMavenLocal from
        // ~/data/repo/personal/libadb-android-bc), so the packet trace rides the
        // dependency. Scoped exclusively to its group: the fork exists ONLY in
        // mavenLocal (its coordinates match the upstream release, so no remote
        // repository can serve it), and an unscoped mavenLocal() would let stale
        // local copies shadow google/mavenCentral for every other dependency.
        exclusiveContent {
            forRepository { mavenLocal() }
            filter {
                includeGroup("io.github.muntashirakon")
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "Cookie Extractor"
include(":app")
