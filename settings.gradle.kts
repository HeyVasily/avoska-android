pluginManagement {
    resolutionStrategy {
        eachPlugin {
            val module = when (requested.id.id) {
                "com.android.application", "com.android.test" -> "com.android.tools.build:gradle"
                "org.jetbrains.kotlin.android" -> "org.jetbrains.kotlin:kotlin-gradle-plugin"
                "org.jetbrains.kotlin.plugin.compose" -> "org.jetbrains.kotlin:compose-compiler-gradle-plugin"
                "androidx.baselineprofile" -> "androidx.benchmark:benchmark-baseline-profile-gradle-plugin"
                else -> return@eachPlugin
            }
            val version = requested.version ?: return@eachPlugin
            useModule("$module:$version")
        }
    }
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        if (providers.environmentVariable("AVOSKA_CI_MAVEN_MIRROR").orNull == "true") {
            mavenCentral {
                name = "MavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (providers.environmentVariable("AVOSKA_CI_MAVEN_MIRROR").orNull == "true") {
            mavenCentral {
                name = "MavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "avoska"
include(":app")
include(":baselineprofile")
include(":e2e")
