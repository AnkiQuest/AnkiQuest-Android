// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.preferences

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import kotlin.test.assertEquals
import com.ichi2.anki.R as AnkiDroidR

@RunWith(AndroidJUnit4::class)
class AnkiquestSettingsMenuTest : RobolectricTest() {
    /** Each group's key and its settings, in order; a setting outside any group is a group of its own. */
    private fun layout(xml: Int): List<Pair<String, List<String>>> {
        val groups = mutableListOf<Pair<String, MutableList<String>>>()
        targetContext.resources.getXml(xml).use { parser ->
            var depth = 0
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        val id = parser.getAttributeResourceValue(ANDROID, "key", 0)
                        val key = if (id == 0) "" else targetContext.getString(id)
                        when (depth) {
                            1 -> {}
                            2 -> groups.add(key to mutableListOf())
                            else -> groups.last().second.add(key)
                        }
                    }
                    XmlPullParser.END_TAG -> depth--
                }
            }
        }
        return groups
    }

    private fun keys(vararg ids: Int) = ids.map(targetContext::getString)

    @Test
    fun `one screen with a separate group for donations`() {
        assertEquals(
            listOf(
                targetContext.getString(R.string.ankiquest_health_key) to emptyList(),
                targetContext.getString(R.string.ankiquest_account_group_key) to
                    keys(
                        R.string.ankiquest_sign_in_key,
                        R.string.ankiquest_avatar_key,
                        R.string.ankiquest_companion_key,
                        R.string.ankiquest_sign_out_key,
                        R.string.ankiquest_sign_in_screen_key,
                    ),
                targetContext.getString(R.string.ankiquest_notify_group_key) to
                    keys(
                        R.string.ankiquest_notify_friends_key,
                        R.string.ankiquest_notify_reminders_key,
                        R.string.ankiquest_reminder_time_key,
                        R.string.ankiquest_quiet_hours_key,
                        R.string.ankiquest_notify_moments_key,
                        R.string.ankiquest_streak_cue_key,
                    ),
                targetContext.getString(R.string.ankiquest_sharing_group_key) to
                    keys(
                        R.string.ankiquest_share_moments_key,
                        R.string.ankiquest_show_global_key,
                        R.string.ankiquest_moments_decks_key,
                        R.string.ankiquest_deck_share_ask_key,
                    ),
                targetContext.getString(R.string.ankiquest_app_group_key) to
                    keys(
                        R.string.ankiquest_mood_icon_key,
                        R.string.ankiquest_open_today_key,
                        AnkiDroidR.string.ankiquest_countdowns_key,
                        R.string.ankiquest_sync_settings_key,
                        AnkiDroidR.string.ankiquest_rwkv_key,
                        AnkiDroidR.string.ankiquest_rwkv_models_key,
                        AnkiDroidR.string.ankiquest_rwkv_guide_key,
                        AnkiDroidR.string.ankiquest_optimize_reminder_key,
                        R.string.ankiquest_update_channel_key,
                        R.string.ankiquest_check_updates_key,
                        AnkiDroidR.string.ankiquest_ecosystem_key,
                        AnkiDroidR.string.ankiquest_debug_info_key,
                        R.string.aq_privacy_key,
                    ),
                targetContext.getString(AnkiDroidR.string.ankiquest_donation_group_key) to
                    keys(
                        AnkiDroidR.string.ankiquest_donation_key,
                        AnkiDroidR.string.ankiquest_donation_campaign_key,
                        AnkiDroidR.string.ankiquest_donation_public_key,
                        AnkiDroidR.string.ankiquest_donation_id_key,
                        AnkiDroidR.string.ankiquest_donation_earlier_key,
                        AnkiDroidR.string.ankiquest_donation_page_key,
                        AnkiDroidR.string.ankiquest_donation_lost_key,
                        AnkiDroidR.string.ankiquest_donation_code_key,
                        AnkiDroidR.string.ankiquest_donation_move_key,
                        AnkiDroidR.string.ankiquest_donation_saved_code_key,
                    ),
            ),
            layout(AnkiDroidR.xml.preferences_ankiquest),
        )
    }

    @Test
    fun `only the companion and manage account lead to other screens`() {
        assertEquals(
            listOf(AnkiquestCompanionFragment::class.java.name, AnkiquestSignInFragment::class.java.name),
            PreferenceTestUtils.getAttrFromXml(targetContext, AnkiDroidR.xml.preferences_ankiquest, "fragment"),
        )
        assertEquals(AnkiquestSignInFragment::class, getFragmentFromXmlRes(AnkiDroidR.xml.preferences_ankiquest_sign_in)!!::class)
        assertEquals(AnkiquestCompanionFragment::class, getFragmentFromXmlRes(AnkiDroidR.xml.preferences_ankiquest_companion)!!::class)
    }

    @Test
    fun `manage account holds the account's devices, data and connection`() {
        val groups = layout(AnkiDroidR.xml.preferences_ankiquest_sign_in).toMap()
        assertEquals(
            keys(
                R.string.ankiquest_url_key,
                R.string.ankiquest_user_key,
                R.string.ankiquest_token_key,
                R.string.ankiquest_test_key,
                AnkiDroidR.string.ankiquest_debug_info_key,
            ),
            groups[targetContext.getString(R.string.ankiquest_connection_key)],
        )
        assertEquals(keys(R.string.ankiquest_sign_out_others_key), groups[targetContext.getString(R.string.ankiquest_devices_key)])
        assertEquals(
            keys(
                R.string.ankiquest_upload_all_key,
                R.string.ankiquest_export_key,
                R.string.aq_reports_key,
                R.string.ankiquest_delete_account_key,
            ),
            groups[""],
        )
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
    }
}
