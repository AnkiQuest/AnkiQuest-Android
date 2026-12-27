// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.tests.InstrumentedTest
import com.ichi2.anki.testutil.GrantStoragePermission
import dalvik.system.DexFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.PatternSyntaxException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Runs AnkiQuest code on ART, where unit tests do not run it. Robolectric runs on the JVM, whose
 * libraries differ from Android's: a regex flag the JVM accepts and ICU rejects made
 * AnkiquestDeckNames fail to initialise in release builds only, which broke the poll worker.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestDeviceTest : InstrumentedTest() {
    @get:Rule
    val runtimePermissionRule = GrantStoragePermission.instance

    /**
     * Every default preference before the test, restored after it. The poll worker writes more than
     * the account (poll markers, caches), and AnkiQuest keeps all of it in the default preferences.
     */
    private lateinit var saved: Map<String, *>
    private var savedSession: AnkiquestSession? = null

    @Before
    fun savePrefs() {
        saved = AnkiDroidApp.sharedPrefs().all.toMap()
        savedSession = AnkiquestSessions.read()
    }

    @After
    fun restorePrefs() {
        AnkiquestSessions.replace(AnkiDroidApp.sharedPrefs(), savedSession) {
            clear()
            saved.forEach { (key, value) -> put(key, value) }
        }
    }

    /**
     * Every class in the package, as the APK under test holds it, initialises without throwing.
     * This runs every AnkiQuest static initialiser in the test process: an object that schedules
     * work or opens a client on init does so here too.
     */
    @Test
    fun everyClassInitialises() {
        val loader = testContext.classLoader
        val names = ankiquestClasses()

        // proguard-rules.pro keeps these names; without it R8 renames the classes and none are found.
        assertTrue(EXPECTED_CLASSES.all { it in names }, "AnkiQuest classes not found in the APK: $names")

        // Class.forName(name, true, ...) runs static initialisers, as the first use in the app does.
        val failures =
            names.mapNotNull { name ->
                try {
                    Class.forName(name, true, loader)
                    null
                } catch (e: Throwable) {
                    "$name: ${e.javaClass.name}: ${e.cause ?: e.message}"
                }
            }
        assertEquals(emptyList(), failures, "AnkiQuest classes failed to initialise")
    }

    /**
     * One poll with a signed-in account and a server that refuses connections. The upload reads the
     * home deck names before it connects, which is where the release build crashed.
     */
    @Test
    fun pollWorkerRuns() {
        AnkiquestSessions.replace(
            AnkiDroidApp.sharedPrefs(),
            AnkiquestSession.of(UNREACHABLE_SERVER, TEST_PLAYER, TEST_TOKEN),
        ) {
            putString(AnkiquestPreferences.PREF_URL, UNREACHABLE_SERVER)
            putString(AnkiquestPreferences.PREF_USER, TEST_PLAYER)
        }
        val worker = TestListenableWorkerBuilder<AnkiquestPollWorker>(testContext).build()

        // An unreachable server is a transient failure: retry; anything thrown fails the test.
        val result = runBlocking { worker.doWork() }
        assertTrue(result == Result.retry() || result == Result.success(), "Unexpected poll result: $result")
    }

    /**
     * Work queued by a release from before the package move is stored under the old class names, and
     * nothing in the code refers to those classes. The shrinker must keep them, or a queued reply is lost.
     */
    @Test
    fun workQueuedUnderTheOldNamesStillStarts() {
        for (name in listOf("AnkiquestReplyWorker", "AnkiquestPollWorker")) {
            val stored =
                Class
                    .forName("${AnkiquestQuest25.PACKAGE}.$name", false, testContext.classLoader)
                    .asSubclass(ListenableWorker::class.java)
            val worker = TestListenableWorkerBuilder.from(testContext, stored).build()
            assertEquals("org.ankiquest.$name", worker.javaClass.superclass?.name)
        }
    }

    /** Check the lint parser's group rules against Android's actual ICU engine. */
    @Test
    fun regexCommentsStayInTheirGroup() {
        val patterns =
            mapOf(
                "(?x)(?-x:a)# (?U)\nb" to "ab",
                "(?x)(a(?-x)b)# (?U)\nc" to "abc",
                "(?x)(?-x:(?i:a))# (?U)\nb" to "ab",
                "(?x)((?-x)a)# (?U)\nb" to "ab",
            )
        patterns.forEach { (pattern, text) -> assertTrue(Regex(pattern).matches(text), pattern) }
    }

    /** Outside the comments group, the deliberately invalid flag must still be rejected. */
    @Test
    fun regexFlagsAfterGroupStillFail() {
        val patterns = listOf("(?x:a)# (?U)b", "((?x)a)# (?U)b", "(?x:a(?i))# (?U)b")
        patterns.forEach { pattern -> assertFailsWith<PatternSyntaxException>(pattern) { Regex(pattern) } }
    }

    /** Writes [value] under [key] with the setter for its type, as [SharedPreferences.getAll] returned it. */
    private fun SharedPreferences.Editor.put(
        key: String,
        value: Any?,
    ) {
        when (value) {
            is String -> putString(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is Boolean -> putBoolean(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> remove(key)
        }
    }

    /** The names of the AnkiQuest classes in the installed APK's dex files. */
    private fun ankiquestClasses(): List<String> {
        val apk = testContext.applicationInfo.sourceDir

        // DexFile is deprecated since API 26 but still works; OrgJsonNotBundledTest reads the APK the same way.
        @Suppress("DEPRECATION")
        return DexFile(apk)
            .entries()
            .toList()
            .filter { it.startsWith(PACKAGE_PREFIX) }
    }

    private companion object {
        const val PACKAGE_PREFIX = "org.ankiquest."

        /** Classes that must be found, so a missing keep rule fails instead of checking nothing. */
        val EXPECTED_CLASSES =
            listOf(
                "org.ankiquest.AnkiquestDeckNames",
                "org.ankiquest.AnkiquestPollWorker",
            )

        /** Port 9 (discard) on this device: nothing listens, so connections fail at once. */
        const val UNREACHABLE_SERVER = "http://127.0.0.1:9"
        const val TEST_PLAYER = "device-test"
        const val TEST_TOKEN = "device-test-token"
    }
}
