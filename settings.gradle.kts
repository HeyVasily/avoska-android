pluginManagement {
    resolutionStrategy {
        eachPlugin {
            val module = when (requested.id.id) {
                "com.android.application" -> "com.android.tools.build:gradle"
                "org.jetbrains.kotlin.android" -> "org.jetbrains.kotlin:kotlin-gradle-plugin"
                "org.jetbrains.kotlin.plugin.compose" -> "org.jetbrains.kotlin:compose-compiler-gradle-plugin"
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
        providers.environmentVariable("AVOSKA_CI_MAVEN_MIRROR").orNull?.let { mirror ->
            mavenCentral {
                name = "MavenCentralMirror"
                url = uri(mirror)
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
        providers.environmentVariable("AVOSKA_CI_MAVEN_MIRROR").orNull?.let { mirror ->
            mavenCentral {
                name = "MavenCentralMirror"
                url = uri(mirror)
            }
        }
        mavenCentral()
    }
}

rootProject.name = "avoska"
include(":app")
