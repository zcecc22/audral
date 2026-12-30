import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}

/*
 * Options:
 *   -Paudral.versionName=1.2.3   a release: the version comes from the tag, never from this file
 *   -Paudral.debugSigned         signs a release build with the debug key, to try it on a test device
 *   -Paudral.testShrunk          runs the device tests against the release build
 *   -Paudral.screenshots         renders the review screenshots (tools/screenshots.sh)
 *
 * A release build is otherwise unsigned: the release workflow signs it, in a job that runs no Gradle.
 */
val release = providers.gradleProperty("audral.versionName").orNull
val debugSigned = providers.gradleProperty("audral.debugSigned").isPresent
val testShrunk = providers.gradleProperty("audral.testShrunk").isPresent
val screenshots = providers.gradleProperty("audral.screenshots").isPresent

/** 1.2.3 is 1002003, so a later version always installs over an earlier one. */
fun versionCodeOf(version: String): Int {
    val parts = version.split('.').map { it.toIntOrNull() ?: -1 }
    require(parts.size == 3 && parts.all { it in 0..999 }) { "audral.versionName must be like 1.2.3, not $version" }
    return parts.fold(0) { code, part -> code * 1000 + part }
}

android {
    namespace = "xyz.frentzel.audral"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "xyz.frentzel.audral"
        // Downloads are user-initiated transfer jobs, new in Android 14.
        minSdk = 34
        targetSdk = 37
        versionName = release ?: "0.0.0-dev"
        versionCode = release?.let(::versionCodeOf) ?: 1
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            optimization { enable = true }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (debugSigned) signingConfig = signingConfigs.getByName("debug")
            if (testShrunk) {
                proguardFiles("proguard-device-tests.pro")
                testProguardFiles("proguard-device-tests.pro")
            }
        }
    }
    if (testShrunk) testBuildType = "release"

    // Encrypted for Google alone, so nobody could check it, and a rebuild couldn't reproduce it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        warningsAsErrors = true
        // These ask the network what is newest today, so the same commit could pass and then fail.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable")
    }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.testLogging.exceptionFormat = TestExceptionFormat.FULL
            it.systemProperty("audral.screenshots", screenshots)
            it.systemProperty("audral.screenshotDir", layout.buildDirectory.dir("screenshots").get().asFile.path)
        }
    }
}

/** NOTICE and LICENSE as resources, so the About screen shows the very files of this repository. */
abstract class LegalTexts : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val texts: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val raw = output.get().dir("raw").asFile.apply { mkdirs() }
        texts.forEach { it.copyTo(raw.resolve(it.name.lowercase() + ".txt"), overwrite = true) }
    }
}

val legalTexts = tasks.register<LegalTexts>("legalTexts") {
    texts.from(rootProject.file("NOTICE"), rootProject.file("LICENSE"))
}
androidComponents.onVariants { it.sources.res?.addGeneratedSourceDirectory(legalTexts, LegalTexts::output) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity)
    implementation(libs.core)
    implementation(libs.coroutines)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    debugImplementation(platform(libs.compose.bom))
    debugImplementation(libs.compose.test.manifest)

    androidTestImplementation(libs.test.junit)
    androidTestImplementation(libs.test.runner)
}
