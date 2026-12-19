import com.android.aapt.Resources
import com.android.build.api.artifact.SingleArtifact
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.process.ExecOperations
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.util.zip.CRC32
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "app.avoska"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.avoska"
        minSdk = 34
        targetSdk = 36
        versionCode = 8
        versionName = "0.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The Syncthing bridge is available for these ABIs.
        ndk.abiFilters += setOf("arm64-v8a", "x86_64")
    }

    buildTypes {
        release {
            // Keep the APK identical when built from a checkout or a source archive.
            vcsInfo.include = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The Baseline Profile plugin adds these build types for :baselineprofile.
    buildTypes.configureEach {
        if (name == "nonMinifiedRelease" || name == "benchmarkRelease") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            // Stored uncompressed and 16 KB-aligned in the APK, loaded in place (16 KB page support).
            useLegacyPackaging = false
        }
    }
}

// The plugin gives nonMinifiedRelease the release sources. Generation runs on the debug scenes
// instead, so the demo engine fills Files; no release build compiles them.
androidComponents.finalizeDsl { android ->
    android.sourceSets.getByName("nonMinifiedRelease").run {
        for (dirs in listOf(java.directories, kotlin.directories)) {
            dirs.clear()
            dirs += "src/debug/java"
        }
    }
}

// The committed profile (src/main/generated/baselineProfiles) is a plain source input of every
// build; only `generateBaselineProfile` regenerates it, on a device (docs/ci.md#baseline-profile).
baselineProfile {
    automaticGenerationDuringBuild = false
    saveInSrc = true
    mergeIntoMain = true
    dexLayoutOptimization = false
    filter {
        // The libraries ship their own profiles, which every build merges; this one adds the app's
        // code and stays under the repository's 1 MiB file limit (docs/ci.md#baseline-profile).
        include("app.avoska.**")
        // Debug scenes and the demo engine only run during generation. The demo engine's synthetic
        // classes keep a few rules; they exist in release builds too and are never loaded there.
        exclude("app.avoska.DebugHooks")
        exclude("app.avoska.probe.**")
        exclude("app.avoska.engine.DemoData")
        exclude("app.avoska.engine.DemoFile")
        exclude("app.avoska.engine.DemoState")
        exclude("app.avoska.engine.DemoSyncEngine")
        exclude("app.avoska.engine.DemoSyncEngineKt")
    }
}

// The gomobile bridge (engine/bridge) is built from source into a gitignored AAR; never committed.
// Needs ANDROID_NDK_HOME (see dev/build-bridge.sh). Up to date while its Go inputs are unchanged.
val bridgeAar = rootProject.layout.projectDirectory.file(".build/bridge/bridge.aar")
val buildBridge = tasks.register<Exec>("buildBridge") {
    description = "Builds the Syncthing bridge AAR with gomobile (dev/build-bridge.sh)."
    val root = rootProject.layout.projectDirectory
    inputs.files(
        root.file("dev/build-bridge.sh"),
        root.file("dev/gomobile-relative-module.patch"),
        root.file("engine/go.mod"),
        root.file("engine/go.sum"),
    )
    inputs.dir(root.dir("engine/bridge"))
    outputs.file(bridgeAar)
    commandLine("bash", root.file("dev/build-bridge.sh").asFile.absolutePath)
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.concurrent.futures.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.qrcodegen)
    implementation(libs.zxing.core)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.okhttp)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(files(bridgeAar).builtBy(buildBridge))
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))
    constraints {
        implementation(libs.guava) { because("Media3 1.11.1 brings Guava 33.3.1-android (GHSA-xxph-c9ww-hj94)") }
    }

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.work.testing)
}

abstract class GenerateOpenSourceLicenses @Inject constructor(
    private val processes: ExecOperations,
) : DefaultTask() {
    @get:InputFile abstract val generator: RegularFileProperty
    @get:InputFile abstract val bridge: RegularFileProperty
    @get:InputFiles abstract val licenseInputs: ConfigurableFileCollection
    @get:Input abstract val runtimeArtifacts: ListProperty<String>
    @get:Input abstract val appVersion: Property<String>
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun generate() {
        processes.exec {
            commandLine(
                "python3", "-B", generator.get().asFile,
                "--bridge", bridge.get().asFile,
                "--output", assets.file("open-source-licenses.json").get().asFile,
                "--app-version", appVersion.get(),
            )
            args(runtimeArtifacts.get())
        }
    }
}

abstract class CheckOpenSourceLicenses @Inject constructor(
    private val processes: ExecOperations,
) : DefaultTask() {
    @get:InputFile abstract val checker: RegularFileProperty
    @get:InputFile abstract val bridge: RegularFileProperty
    @get:InputFile abstract val inventory: RegularFileProperty
    @get:InputFile abstract val archive: RegularFileProperty
    @get:InputFiles abstract val runtimeFiles: ConfigurableFileCollection
    @get:Input abstract val runtimeArtifacts: ListProperty<String>
    @get:Input abstract val appVersion: Property<String>
    @get:Input abstract val archivePrefix: Property<String>

    @TaskAction
    fun check() {
        processes.exec {
            commandLine(
                "python3", "-B", checker.get().asFile,
                "--bridge", bridge.get().asFile,
                "--inventory", inventory.get().asFile,
                "--app-version", appVersion.get(),
                "--archive", archive.get().asFile,
                "--prefix", archivePrefix.get(),
            )
            args(runtimeArtifacts.get())
        }
    }
}

// The Android Gradle Plugin links the bundle's resource table (base/resources.pb) with the source
// file of every value, named by its position among the build's resource directories sorted by
// absolute path, so the Gradle user home and the checkout location change the bundle. bundletool,
// and so Play, ignores these sources: the APKs it generates are the same with and without them.
// This copies the bundle without them (docs/verification.md#release-apk-and-app-bundle): every
// other entry as its compressed bytes, and each module's table stored uncompressed, so the bundle
// does not depend on the JDK's deflate implementation either.
abstract class StripBundleResourceSources : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val bundle: RegularFileProperty
    @get:OutputFile abstract val strippedBundle: RegularFileProperty

    @TaskAction
    fun strip() {
        // A module's resource table, such as base/resources.pb; not assets or Java resources of that name.
        val moduleTable = Regex("[^/]+/resources\\.pb")
        ZipFile.builder().setFile(bundle.get().asFile).get().use { input ->
            ZipArchiveOutputStream(strippedBundle.get().asFile).use { output ->
                for (entry in input.entriesInPhysicalOrder) {
                    if (!moduleTable.matches(entry.name)) {
                        input.getRawInputStream(entry).use { output.addRawArchiveEntry(entry, it) }
                        continue
                    }
                    val table = input.getInputStream(entry).use { it.readBytes() }
                    val bytes = withoutSources(Resources.ResourceTable.parseFrom(table)).toByteArray()
                    val copy = ZipArchiveEntry(entry.name)
                    copy.time = entry.time
                    copy.method = ZipArchiveEntry.STORED
                    copy.size = bytes.size.toLong()
                    copy.crc = CRC32().apply { update(bytes) }.value
                    output.putArchiveEntry(copy)
                    output.write(bytes)
                    output.closeArchiveEntry()
                }
            }
        }
    }

    private fun withoutSources(message: Message): Message {
        val builder = message.toBuilder()
        for ((field, value) in message.allFields) {
            when {
                field.name == "source" || field.name == "source_pool" -> builder.clearField(field)
                field.javaType != JavaType.MESSAGE -> Unit
                field.isRepeated -> {
                    builder.clearField(field)
                    for (item in value as List<*>) builder.addRepeatedField(field, withoutSources(item as Message))
                }
                else -> builder.setField(field, withoutSources(value as Message))
            }
        }
        return builder.build()
    }
}

androidComponents.onVariants { variant ->
    val root = rootProject.layout.projectDirectory
    val buildDirectory = layout.buildDirectory
    val artifacts = variant.runtimeConfiguration.incoming.artifacts
    val versionName = variant.outputs.single().versionName
    val artifactArguments = artifacts.resolvedArtifacts.map { resolved ->
        resolved.map { artifact ->
            val id = artifact.id.componentIdentifier
            val coordinate = if (id is ModuleComponentIdentifier) {
                "${id.group}:${id.module}:${id.version}"
            } else {
                id.displayName
            }
            "$coordinate=${artifact.file.absolutePath}"
        }.sorted()
    }
    val variantTitle = variant.name.replaceFirstChar(Char::uppercaseChar)
    val generateLicenses = tasks.register<GenerateOpenSourceLicenses>("generate${variantTitle}OpenSourceLicenses") {
        dependsOn(buildBridge)
        generator.set(root.file("dev/generate_licenses.py"))
        bridge.set(bridgeAar)
        licenseInputs.from(
            artifacts.artifactFiles,
            root.dir("dev/licenses"),
            root.file("LICENSE"),
            root.file("engine/go.mod"),
            root.file("dev/license_inventory.py"),
            root.file("dev/go_source_notices.py"),
        )
        runtimeArtifacts.set(artifactArguments)
        appVersion.set(versionName)
        assets.set(buildDirectory.dir("generated/open-source-licenses/${variant.name}"))
        // The Go toolchain and module cache supply license texts outside the Gradle inputs.
        outputs.upToDateWhen { false }
    }
    variant.sources.assets!!.addGeneratedSourceDirectory(generateLicenses, GenerateOpenSourceLicenses::assets)

    val release = variant.name == "release"
    if (release) {
        val strip = tasks.register<StripBundleResourceSources>("strip${variantTitle}BundleResourceSources")
        variant.artifacts.use(strip)
            .wiredWithFiles(StripBundleResourceSources::bundle, StripBundleResourceSources::strippedBundle)
            .toTransform(SingleArtifact.BUNDLE)
    }
    tasks.register<CheckOpenSourceLicenses>("check${variantTitle}OpenSourceLicenses") {
        dependsOn(if (release) "bundle$variantTitle" else "assemble$variantTitle")
        checker.set(root.file("dev/check-licenses.py"))
        bridge.set(bridgeAar)
        inventory.set(generateLicenses.flatMap { it.assets.file("open-source-licenses.json") })
        archive.set(buildDirectory.file(
            if (release) "outputs/bundle/release/app-release.aab" else "outputs/apk/debug/app-debug.apk",
        ))
        runtimeFiles.from(artifacts.artifactFiles)
        runtimeArtifacts.set(artifactArguments)
        appVersion.set(versionName)
        archivePrefix.set(if (release) "base/" else "")
    }
}
