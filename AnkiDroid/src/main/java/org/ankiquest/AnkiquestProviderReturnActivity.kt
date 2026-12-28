// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.preferences.AnkiquestSettingsFragment
import com.ichi2.anki.preferences.PreferencesActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.ankiquest.ui.R
import timber.log.Timber

/**
 * Where the browser comes back to after signing in with a provider
 * ([AnkiquestProviderSignIn]): trades the code for a device token, saves it as a password
 * sign-in does, and returns to AnkiQuest's settings, which closes the Custom Tab.
 */
class AnkiquestProviderReturnActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreated activity has already handled its address; the code works once.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val answer = intent.data
        lifecycleScope.launch {
            val text =
                try {
                    val signed = AnkiquestProviderSignIn.finish(answer?.getQueryParameter("code"), answer?.getQueryParameter("state"))
                    AnkiquestProfileChoice.signIn(signed)
                    AnkiquestPoll.refreshNow(this@AnkiquestProviderReturnActivity)
                    getString(R.string.ankiquest_sign_in_done, signed.user)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AnkiquestProviderSignIn.Refused) {
                    Timber.w(e, "AnkiQuest provider sign-in refused")
                    getString(R.string.ankiquest_sign_in_provider_failed)
                } catch (e: Exception) {
                    Timber.w(e, "AnkiQuest provider sign-in failed")
                    // The server answers 400 for a code that expired or was used.
                    if (e is AnkiquestHttpException && e.code == BAD_REQUEST) {
                        getString(R.string.ankiquest_sign_in_provider_failed)
                    } else {
                        AnkiquestAccount.message(this@AnkiquestProviderReturnActivity, e, "")
                    }
                }
            showThemedToast(this@AnkiquestProviderReturnActivity, text, shortLength = false)
            startActivity(
                PreferencesActivity
                    .getIntent(this@AnkiquestProviderReturnActivity, AnkiquestSettingsFragment::class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
        }
    }

    private companion object {
        const val BAD_REQUEST = 400
    }
}
