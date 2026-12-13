pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "io.objectbox") {
                useModule("io.objectbox:objectbox-gradle-plugin:${requested.version}")
            }
        }
    }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // The Scruple eCash SDK ships from the scruple-mint repository and is not on
        // Maven Central yet. Run tools/setup-scruple-sdk.sh once to build it and publish
        // it here; see docs/scruple-sdk.md.
        mavenLocal()
        google()
        mavenCentral()
        maven { url = uri("https://mvn.breez.technology/releases") }
    }
}

rootProject.name = "scroop-android"
include(":app")
