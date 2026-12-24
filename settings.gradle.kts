pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}
plugins {
    // Added automatically by Android Studio for Gradle Daemon JVM Criteria
    // https://developer.android.com/studio/releases/past-releases/as-panda-1-release-notes#daemon-jvm-criteria
    // Version catalog references are (mostly) unsupported in settings.gradle.kts
    // https://discuss.gradle.org/t/how-to-use-version-catalog-in-the-root-settings-gradle-kts-file/44603

    // https://github.com/gradle/foojay-toolchains
    // Changelog: https://plugins.gradle.org/plugin/org.gradle.toolchains.foojay-resolver-convention
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    // TODO enforce repositories declared here
    // repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Maven Central rate-limits CI on Robolectric's large SDK jars (HTTP 429).
        // Google's mirror of Maven Central serves the same files; on a 404, Gradle falls back to mavenCentral().
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2") {
            content { includeGroup("org.robolectric") }
        }
        // AnkiQuest: the Rust backend, from Anki-Android-Backend's GitHub releases.
        // gradle/verification-metadata.xml pins the SHA-256 of every file.
        exclusiveContent {
            forRepository {
                ivy(url = "https://github.com/AnkiQuest/Anki-Android-Backend/releases/download") {
                    patternLayout { artifact("v[revision]/[artifact]-[revision](-[classifier]).[ext]") }
                    metadataSources { gradleMetadata() }
                }
            }
            filter { includeModuleByRegex("org\\.ankiquest", "ankiquest-(android-)?backend-.*") }
        }
        google()
        mavenCentral()
        // Keeper's default R8, which google() does not have
        maven(url = "https://storage.googleapis.com/r8-releases/raw") {
            content { includeVersion("com.android.tools", "r8", "8.2.38") }
        }
        maven(url = "https://jitpack.io")
    }
}

// Without a name, Gradle names the root project after the checkout directory, and Kotlin
// puts that name into mangled `internal` member names (`openDB$<root>_libanki`), so builds
// from different directories differed. The name matches the GitHub checkout directory.
rootProject.name = "AnkiQuest-Android"

// alphabetical ordering rather than dependency-tree ordering to avoid bikeshedding
include(
    ":anki-common",
    ":ankiquest-core",
    ":ankiquest-rules",
    ":ankiquest-ui",
    ":api",
    ":AnkiDroid",
    ":baselineprofile",
    ":common",
    ":common:android",
    ":compat",
    ":feature:browse",
    ":libanki",
    ":lint-rules",
    ":note-editor",
    ":vbpd",
    ":widgets",
)
