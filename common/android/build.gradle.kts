// SPDX-License-Identifier: GPL-3.0-or-later

import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import com.ichi2.anki.gradle.AnkiquestLocalesTask

plugins {
    id("ankidroid.android.library")
    id("ankidroid.android.compose")
    id("org.jetbrains.kotlin.plugin.parcelize")
}

configure<LibraryExtension> {
    namespace = "com.ichi2.anki.common.android"
    buildFeatures.buildConfig = true
    buildFeatures.viewBinding = true
    testFixtures.enable = true
}

// AnkiQuest: Hebrew, Indonesian and Tagalog under the codes Android and Google Play use
// (buildSrc AnkiquestLocales.kt). AnkiDroid's release builds leave upstream's directories out.
val ankiquestLocales =
    tasks.register<AnkiquestLocalesTask>("ankiquestLocales") {
        upstreamRes.set(layout.projectDirectory.dir("src/main/res"))
        output.set(layout.buildDirectory.dir("generated/ankiquest/locales"))
    }
configure<LibraryAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(ankiquestLocales, AnkiquestLocalesTask::output)
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.google.material)
    implementation(libs.jakewharton.timber)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.platform.launcher)
    testImplementation(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.junit)

    testFixturesApi(libs.androidx.espresso.core)

    testFixturesImplementation(libs.androidx.appcompat)
    testFixturesImplementation(libs.androidx.test.core)
    testFixturesImplementation(libs.jakewharton.timber)
    testFixturesImplementation(libs.junit.vintage.engine)
    testFixturesImplementation(libs.robolectric)
}
