// Generates the app's Baseline Profile on a device; never part of an app build (docs/ci.md#baseline-profile).
plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "app.avoska.baselineprofile"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        minSdk = 34
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    targetProjectPath = ":app"
}

baselineProfile {
    useConnectedDevices = true
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.androidx.benchmark.macro.junit4)
    constraints {
        implementation(libs.okio) { because("Benchmark brings okio 2.10.0 (GHSA-w33c-445m-f8w7)") }
        implementation(libs.wire.runtime) { because("Benchmark brings wire-runtime 6.4.0 (GHSA-9rm7-3qhh-h2mc)") }
    }
}
