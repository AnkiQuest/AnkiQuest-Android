// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestCompanion.Choice
import com.ichi2.anki.ankiquest.AnkiquestUnlocks.Found
import com.ichi2.anki.ankiquest.AnkiquestUnlocks.Milestone
import com.ichi2.anki.ankiquest.AnkiquestUnlocks.Offer
import com.ichi2.anki.ankiquest.AnkiquestUnlocks.Progress
import com.ichi2.anki.ankiquest.ui.R
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Companions earned at milestones, against the shared fixture `tests/fixtures/companion_unlock.json`
 * from the pinned server commit and a fake server that grants and refuses like the real one.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestUnlocksTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var account: HomeAccount

    /** Each request as "METHOD path body", and the companion header of each companion save. */
    private val requests get() = server.requests.map { "${it.method} ${it.path} ${it.body}".trim() }
    private val companionHeaders = CopyOnWriteArrayList<String?>()

    // What the fake server holds.
    @Volatile private var features = listOf<String>()

    @Volatile private var unlocks = setOf<String>()

    @Volatile private var companion = "aki"

    /** The value each live companion's milestone has reached, for its progress. */
    @Volatile private var reached = 0

    /** Runs once the fake server has handled a companion request, before it answers. */
    @Volatile private var beforeCompanionAnswer: () -> Unit = {}

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun serve() {
        AnkiquestTestPacks.useOfficial(folder.newFolder())
        AnkiquestCapabilities.forgetMemory()
        server =
            AnkiquestTestServer { request ->
                val path = request.path
                val sent = request.body
                var status = OK
                val answer =
                    when {
                        path == "/api/capabilities" -> JSONObject().put("version", 1).put("features", JSONArray(features))
                        path.startsWith("/api/unlocks/") && UNLOCKS in features -> {
                            // A reported unlock is granted; the server no longer checks taps.
                            if (sent.isNotEmpty()) {
                                unlocks = unlocks + JSONObject(sent).getString("unlock")
                            }
                            unlocksAnswer()
                        }
                        path.startsWith("/api/companion/") -> {
                            if (sent.isNotEmpty()) {
                                val header = request.headers.getFirst(COMPANIONS_HEADER)
                                companionHeaders += header
                                val chosen = JSONObject(sent).getString("companion")
                                if (refuses(chosen, header)) {
                                    status = CONFLICT
                                } else {
                                    companion = chosen
                                }
                            }
                            beforeCompanionAnswer()
                            JSONObject().put("companion", companion)
                        }
                        else -> null
                    }
                answer?.let { TestResponse(status, it.toString().toByteArray()) }
            }
        account = signIn("cerro")
    }

    @After
    fun stop() {
        AnkiquestPacks.use(null)
        runCatching { server.close() }
        AnkiquestCapabilities.forgetMemory()
    }

    private val fixture = UnlockFixture.json

    /** The fixture's companions that can be earned now; planned ones are ignored, as the server does. */
    private val live: List<JSONObject> =
        UnlockFixture.objects(fixture.getJSONArray("companions")).filter { it.getString("status") == "live" }

    /** A live companion's entry in the fixture. */
    private fun live(choice: Choice): JSONObject = live.first { it.getString("companion") == choice.id }

    /** The progress the server lists for a live companion, at [value]. */
    private fun progress(
        choice: Choice,
        value: Int,
    ): Progress {
        val entry = live(choice)
        return Progress(Milestone.of(entry.getString("kind")), value, entry.getInt("goal"))
    }

    /**
     * The fake server's `GET /api/unlocks/{user}` with milestones: the unlocks, and progress toward
     * each live companion that is neither unlocked nor secret.
     */
    private fun unlocksAnswer(): JSONObject {
        val answer = JSONObject().put("unlocks", JSONArray(unlocks.sorted()))
        if (MILESTONES !in features) {
            return answer
        }
        val progress = JSONObject()
        for (entry in live) {
            val id = entry.getString("companion")
            if (id !in unlocks && !entry.getBoolean("secret")) {
                progress.put(id, JSONObject().put("kind", entry.getString("kind")).put("value", reached).put("goal", entry.getInt("goal")))
            }
        }
        return answer.put("progress", progress)
    }

    /**
     * Whether the server refuses to save [chosen]: a locked companion, for a client that shows locks;
     * for released clients, every locked one but Ankilope, which they offered to everyone.
     */
    private fun refuses(
        chosen: String,
        header: String?,
    ): Boolean {
        val earned = live.any { it.getString("companion") == chosen }
        return earned && chosen !in unlocks && (header == SHOWS_LOCKS || chosen != Choice.ANKILOPE.id)
    }

    private fun signIn(user: String): HomeAccount {
        AnkiDroidApp.sharedPrefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, server.url)
            putString(AnkiquestPreferences.PREF_USER, user)
            putString(AnkiquestPreferences.PREF_TOKEN, "token-$user")
        }
        return requireNotNull(HomeAccount.current())
    }

    /** The server reports [added] from now on, as the app learns at its next capabilities check. */
    private fun serverHas(vararg added: String) =
        runBlocking {
            features = features + added
            AnkiquestCapabilities.refresh(account)
        }

    @Test
    fun `the app draws every live companion and knows every milestone of the shared fixture`() {
        assertTrue(live.isNotEmpty())
        for (entry in live) {
            val id = entry.getString("companion")
            assertTrue(id in AnkiquestCompanion.drawn, id)
            assertNotNull(Milestone.of(entry.getString("kind")), id)
        }

        // A planned companion is never offered, even where its pack is installed: the server shows no progress for it.
        val planned = UnlockFixture.objects(fixture.getJSONArray("companions")).filter { it.getString("status") == "planned" }
        for (entry in planned) {
            val choice = Choice(entry.getString("companion"))
            assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(choice, PackOrigin.DOWNLOADED, Found.NONE, Choice.AKI), choice.id)
        }
    }

    @Test
    fun `an imported companion is free`() {
        val mine = Choice("mine")
        assertEquals(Offer.Free, AnkiquestUnlocks.offer(mine, PackOrigin.IMPORTED, null, Choice.AKI))
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(mine, PackOrigin.DOWNLOADED, null, Choice.AKI))
    }

    /** Where the test's companions come from: the downloaded packs, none for no companion. */
    private fun origin(choice: Choice): PackOrigin? = if (choice == Choice.NONE) null else PackOrigin.DOWNLOADED

    @Test
    fun `Aki and no companion are always free`() {
        for (found in listOf(null, Found.NONE, Found(setOf(Choice.BLUMA.id), mapOf(Choice.ANKILOPE to progress(Choice.ANKILOPE, 2))))) {
            assertEquals(Offer.Free, AnkiquestUnlocks.offer(Choice.AKI, origin(Choice.AKI), found, Choice.NONE))
            assertEquals(Offer.Free, AnkiquestUnlocks.offer(Choice.NONE, origin(Choice.NONE), found, Choice.AKI))
        }
    }

    @Test
    fun `a companion with progress is locked with its condition`() {
        val level = progress(Choice.ANKILOPE, 2)
        val hours = progress(Choice.BLUMA, 3)
        val found = Found(emptySet(), mapOf(Choice.ANKILOPE to level, Choice.BLUMA to hours))

        assertEquals(Offer.Locked(level), AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), found, Choice.AKI))
        assertEquals(Offer.Locked(hours), AnkiquestUnlocks.offer(Choice.BLUMA, origin(Choice.BLUMA), found, Choice.AKI))
        assertEquals(Milestone.LEVEL, level.milestone)
        assertEquals(Milestone.STUDY_HOURS, hours.milestone)
    }

    @Test
    fun `Anki-tan is locked by her streak until the server unlocks her`() {
        val days = progress(Choice.ANKI_TAN, 12)
        assertEquals(Progress(Milestone.STREAK, 12, 66), days)
        val locked = Found(emptySet(), mapOf(Choice.ANKI_TAN to days))
        assertEquals(Offer.Locked(days), AnkiquestUnlocks.offer(Choice.ANKI_TAN, origin(Choice.ANKI_TAN), locked, Choice.AKI))
        val unlocked = Found(setOf(ANKI_TAN), emptyMap())
        assertEquals(Offer.Unlocked, AnkiquestUnlocks.offer(Choice.ANKI_TAN, origin(Choice.ANKI_TAN), unlocked, Choice.AKI))

        // Like Bluma, released servers never offered her.
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.ANKI_TAN, origin(Choice.ANKI_TAN), Found.NONE, Choice.AKI))
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.ANKI_TAN, origin(Choice.ANKI_TAN), null, Choice.AKI))
    }

    @Test
    fun `an unlocked companion can be chosen`() {
        val found = Found(setOf(Choice.ANKILOPE.id, Choice.BLUMA.id), emptyMap())
        assertEquals(Offer.Unlocked, AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), found, Choice.AKI))
        assertEquals(Offer.Unlocked, AnkiquestUnlocks.offer(Choice.BLUMA, origin(Choice.BLUMA), found, Choice.AKI))
    }

    @Test
    fun `a companion chosen before milestones stays a choice`() {
        val found = Found(emptySet(), mapOf(Choice.ANKILOPE to progress(Choice.ANKILOPE, 2)))
        assertEquals(Offer.Unlocked, AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), found, Choice.ANKILOPE))
        assertEquals(Offer.Unlocked, AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), null, Choice.ANKILOPE))
    }

    @Test
    fun `earned companions without progress stay hidden until unlocked`() {
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), Found.NONE, Choice.AKI))
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.BLUMA, origin(Choice.BLUMA), Found.NONE, Choice.AKI))
        assertEquals(
            Offer.Unlocked,
            AnkiquestUnlocks.offer(Choice.BLUMA, origin(Choice.BLUMA), Found(setOf(Choice.BLUMA.id), emptyMap()), Choice.AKI),
        )
    }

    @Test
    fun `earned companions stay hidden until the server answers`() {
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.ANKILOPE, origin(Choice.ANKILOPE), null, Choice.AKI))
        assertEquals(Offer.Hidden, AnkiquestUnlocks.offer(Choice.BLUMA, origin(Choice.BLUMA), null, Choice.AKI))
        assertNull(AnkiquestUnlocks.found(account))
        assertEquals(listOf(Choice.AKI, Choice.NONE), AnkiquestCompanion.offers(targetContext, account, Choice.AKI).keys.toList())
    }

    @Test
    fun `the picker shows the server's unlocks and progress in order`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(Choice.BLUMA.id)
            reached = 2

            AnkiquestUnlocks.sync(account)

            assertEquals(
                mapOf(
                    Choice.AKI to Offer.Free,
                    Choice.ANKILOPE to Offer.Locked(progress(Choice.ANKILOPE, 2)),
                    Choice.BLUMA to Offer.Unlocked,
                    Choice.ANKI_TAN to Offer.Locked(progress(Choice.ANKI_TAN, 2)),
                    Choice.NONE to Offer.Free,
                ),
                AnkiquestCompanion.offers(targetContext, account, Choice.AKI),
            )
            assertEquals(
                listOf(Choice.AKI, Choice.ANKILOPE, Choice.BLUMA, Choice.ANKI_TAN, Choice.NONE),
                AnkiquestCompanion.offers(targetContext, account, Choice.AKI).keys.toList(),
            )
            assertTrue(requests.none { it.startsWith("POST /api/unlocks") }, "$requests")
        }

    @Test
    fun `unlocks belong to the account`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(Choice.BLUMA.id)
            AnkiquestUnlocks.sync(account)
            assertEquals(setOf(Choice.BLUMA), AnkiquestUnlocks.found(account)?.unlocks)

            assertNull(AnkiquestUnlocks.found(signIn("other")))

            // Signing in again with a new token keeps them: they belong to the player, not the token.
            AnkiDroidApp.sharedPrefs().edit(commit = true) { putString(AnkiquestPreferences.PREF_USER, "cerro") }
            AnkiDroidApp.sharedPrefs().edit(commit = true) { putString(AnkiquestPreferences.PREF_TOKEN, "renewed") }
            assertEquals(setOf(Choice.BLUMA), AnkiquestUnlocks.found(requireNotNull(HomeAccount.current()))?.unlocks)
        }

    @Test
    fun `every companion save says the app shows locked companions`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)

            AnkiquestCompanion.choose(account, Choice.NONE)
            AnkiquestCompanion.choose(account, Choice.AKI)

            assertEquals(listOf<String?>(SHOWS_LOCKS, SHOWS_LOCKS), companionHeaders.toList())
        }

    @Test
    fun `the server refuses a locked companion and the saved one stays`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            AnkiquestCompanion.remember(account, Choice.AKI.id)

            val refused = assertFailsWith<AnkiquestHttpException> { AnkiquestCompanion.choose(account, Choice.ANKILOPE) }

            assertEquals(CONFLICT, refused.code)
            assertEquals(Choice.AKI, AnkiquestCompanion.choice())
            assertEquals("aki", companion)
        }

    @Test
    fun `an unlock and a choice from another device arrive without settings sync`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(Choice.BLUMA.id)
            companion = Choice.BLUMA.id

            assertTrue(AnkiquestCompanion.refresh(account))

            assertEquals(Choice.BLUMA, AnkiquestCompanion.choice())
            assertEquals(Offer.Unlocked, AnkiquestCompanion.offers(targetContext, account, Choice.BLUMA)[Choice.BLUMA])
            assertTrue(requests.none { it.startsWith("POST") }, "$requests")
        }

    @Test
    fun `an unlocked Bluma is saved on the server`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(Choice.BLUMA.id)

            assertEquals(Choice.BLUMA, AnkiquestCompanion.choose(account, Choice.BLUMA))

            assertEquals("bluma", companion)
            assertEquals(Choice.BLUMA, AnkiquestCompanion.choice())
        }

    @Test
    fun `every unlock is kept by id`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(Choice.BLUMA.id, ANKI_TAN, ANKI_TAN_CHIBI)

            AnkiquestUnlocks.sync(account)

            val found = assertNotNull(AnkiquestUnlocks.found(account))
            assertEquals(setOf(Choice.BLUMA, Choice.ANKI_TAN, Choice(ANKI_TAN_CHIBI)), found.unlocks)
            assertEquals(setOf(Choice.BLUMA.id, ANKI_TAN, ANKI_TAN_CHIBI), found.ids)

            // The chibi is data: without an installed pack it is neither offered nor drawn, so not announced.
            assertFalse(Choice(ANKI_TAN_CHIBI) in AnkiquestCompanion.offers(targetContext, account, Choice.AKI))
            assertFalse(ANKI_TAN_CHIBI in AnkiquestCompanion.drawn)
        }

    @Test
    fun `a tapped chibi is reported without its taps and kept`() =
        runBlocking {
            serverHas(UNLOCKS, MILESTONES)
            unlocks = setOf(ANKI_TAN)
            val chibi = AnkiquestChibi.ALL.single { it.base == ANKI_TAN }

            AnkiquestUnlocks.claim(account, chibi)

            assertEquals("POST /api/unlocks/cerro {\"unlock\":\"${chibi.id}\"}", requests.single { it.startsWith("POST") })
            assertEquals(setOf(ANKI_TAN, chibi.id), AnkiquestUnlocks.found(account)?.ids)
        }

    @Test
    fun `the chibi hint is worded as the fixture says`() {
        for (left in 1..AnkiquestChibi.TAPS - AnkiquestChibi.HINT_FROM) {
            val shown = targetContext.resources.getQuantityString(R.plurals.ankiquest_companion_chibi_hint, left, left)
            assertEquals(UnlockFixture.hint(left), shown)
        }
    }

    @Test
    fun `a choice queued for a signed-out account is never sent`() =
        runBlocking {
            val previous = account
            signIn("another-member")

            assertFailsWith<HomeAccountChanged> { AnkiquestCompanion.choose(previous, Choice.NONE) }

            assertTrue(requests.none { it.startsWith("POST /api/companion/") }, "$requests")
            assertEquals("aki", companion)
        }

    @Test
    fun `a choice answered after the account changed is not used`() =
        runBlocking {
            AnkiquestCompanion.remember(account, Choice.AKI.id)
            val previous = account
            beforeCompanionAnswer = { signIn("another-member") }

            assertFailsWith<HomeAccountChanged> { AnkiquestCompanion.choose(previous, Choice.NONE) }

            // Neither account's companion on this phone took the late answer.
            assertEquals(Choice.AKI, AnkiquestCompanion.choice())
            beforeCompanionAnswer = {}
            signIn("cerro")
            assertEquals(Choice.AKI, AnkiquestCompanion.choice())
        }

    @Test
    fun `a refresh queued for a signed-out account reads nothing`() =
        runBlocking {
            val previous = account
            signIn("another-member")

            assertFailsWith<HomeAccountChanged> { AnkiquestCompanion.refresh(previous) }

            assertTrue(requests.none { it.contains("/api/companion/") }, "$requests")
        }

    @Test
    fun `a refresh answered after the account changed is not used`() =
        runBlocking {
            companion = Choice.NONE.id
            val previous = account
            beforeCompanionAnswer = { signIn("another-member") }

            assertFailsWith<HomeAccountChanged> { AnkiquestCompanion.refresh(previous) }

            assertEquals(Choice.AKI, AnkiquestCompanion.choice())
        }

    private companion object {
        const val ANKI_TAN = "anki_tan"
        const val ANKI_TAN_CHIBI = "anki_tan_chibi"
        const val OK = 200
        const val CONFLICT = 409
        const val UNLOCKS = "companion_unlocks"
        const val MILESTONES = "companion_milestones"
        const val COMPANIONS_HEADER = "X-AnkiQuest-Companions"
        const val SHOWS_LOCKS = "milestones"
    }
}
