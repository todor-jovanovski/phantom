pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "phantom-e2e"

// The client comes from this repository the way a user's project would take it, as dev.phantom:client.
includeBuild("../..")

include(":app")
