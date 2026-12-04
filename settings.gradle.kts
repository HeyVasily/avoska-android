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

rootProject.name = "avoska"
include(":app")
