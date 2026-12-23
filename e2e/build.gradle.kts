// The end-to-end test's screen reader: an APK of its own that instruments itself, so the app under test
// can be killed and reinstalled beside it (docs/verification.md, "Screen reader").
plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "app.avoska.e2e.screens"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 34
        targetSdk = 36
        testInstrumentationRunner = "app.avoska.e2e.screens.ScreenReader"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}
