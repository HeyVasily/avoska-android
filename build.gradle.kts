buildscript {
    // Patched transitive dependencies used by the Android build tools.
    configurations.classpath {
        resolutionStrategy.eachDependency {
            val patchedVersion = when (requested.group + ":" + requested.name) {
                "org.bouncycastle:bcprov-jdk18on",
                "org.bouncycastle:bcpkix-jdk18on",
                "org.bouncycastle:bcutil-jdk18on" -> "1.87"
                "com.google.guava:guava" -> "33.8.0-jre"
                "org.bitbucket.b_c:jose4j" -> "0.9.6"
                "org.jdom:jdom2" -> "2.0.6.1"
                "org.apache.commons:commons-lang3" -> "3.22.0"
                "org.apache.httpcomponents:httpclient" -> "4.5.14"
                else -> return@eachDependency
            }
            useVersion(patchedVersion)
        }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    // AGP 9 compiles Kotlin itself; this only raises the Kotlin Gradle plugin version it uses.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// Lint resolves its own tool classpath separately from the plugin classpath.
subprojects {
    configurations.matching { it.name == "androidLintTool" }.configureEach {
        resolutionStrategy.force(
            "org.bouncycastle:bcprov-jdk18on:1.87",
            "org.bouncycastle:bcpkix-jdk18on:1.87",
            "org.bouncycastle:bcutil-jdk18on:1.87",
            "com.google.guava:guava:33.8.0-jre",
            "org.bitbucket.b_c:jose4j:0.9.6",
            "org.jdom:jdom2:2.0.6.1",
            "org.apache.commons:commons-lang3:3.22.0",
            "org.apache.httpcomponents:httpclient:4.5.14",
        )
    }
}
