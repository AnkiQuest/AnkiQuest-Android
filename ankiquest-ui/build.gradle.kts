// SPDX-License-Identifier: AGPL-3.0-or-later

import com.android.build.api.dsl.LibraryExtension
import com.ichi2.anki.gradle.AnkiquestArtTask

plugins {
    id("ankidroid.android.library")
}

// AnkiQuest's screens, widgets, notifications and art, for any app that hosts them. It knows
// nothing of AnkiDroid: the app gives it navigation and study data through AnkiquestHost, and the
// views reach the server and the rules only through :ankiquest-core.
configure<LibraryExtension> {
    namespace = "com.ichi2.anki.ankiquest.ui"
    testOptions.unitTests.isIncludeAndroidResources = true

    // java.time below API 26 comes from desugaring, as in the app.
    compileOptions.isCoreLibraryDesugaringEnabled = true
}

// No companion picture is committed. Every build unpacks the drawables of the Art release that
// ankiquest-art.json pins (android-drawables.zip, SHA-256-checked) into this module's generated
// resources, so its R and the app that hosts it both see them. Downloads are cached by SHA-256 in
// the Gradle user home, or in -PankiquestArtCache=<dir> / ANKIQUEST_ART_CACHE, which CI and the
// F-Droid recipe fill beforehand.
val ankiquestArtCache =
    providers
        .gradleProperty("ankiquestArtCache")
        .orElse(providers.environmentVariable("ANKIQUEST_ART_CACHE"))
        .map { rootProject.file(it) }
        .getOrElse(File(gradle.gradleUserHomeDir, "caches/ankiquest-art"))
androidComponents.onVariants { variant ->
    // One task per variant: AGP gives each generated source directory its own output folder.
    val art =
        tasks.register<AnkiquestArtTask>("ankiquestArt${variant.name.replaceFirstChar { it.uppercase() }}") {
            pin.set(rootProject.layout.projectDirectory.file("ankiquest-art.json"))
            cacheDir.set(ankiquestArtCache)
        }
    variant.sources.res?.addGeneratedSourceDirectory(art, AnkiquestArtTask::resDir)
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)

    // The views' public calls take core's accounts and rules.
    api(project(":ankiquest-core"))
    implementation(project(":common"))
    implementation(project(":common:android"))

    implementation(libs.androidx.activity)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.core.remoteviews)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.work.runtime)
    implementation(libs.google.material)
    implementation(libs.jakewharton.timber)

    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.junit.platform.launcher)
    testImplementation(libs.junit.vintage.engine)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
}
