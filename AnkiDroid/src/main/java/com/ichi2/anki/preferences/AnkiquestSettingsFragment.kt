// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.preferences

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.ichi2.anki.AnkiActivity
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CommonString
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.ioDispatcher
import com.ichi2.anki.launchCatchingTask
import com.ichi2.anki.servicelayer.DebugInfoService
import com.ichi2.anki.snackbar.showSnackbar
import com.ichi2.anki.utils.openUrl
import com.ichi2.anki.withProgressDialog
import com.ichi2.utils.Permissions.openAppSettingsScreen
import com.ichi2.utils.openInputStreamSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ankiquest.AndroidRwkvRam
import org.ankiquest.Ankiquest
import org.ankiquest.AnkiquestAccount
import org.ankiquest.AnkiquestAccountSettings
import org.ankiquest.AnkiquestAvatarEditor
import org.ankiquest.AnkiquestAvatars
import org.ankiquest.AnkiquestBoards
import org.ankiquest.AnkiquestChangelogActivity
import org.ankiquest.AnkiquestCommunity
import org.ankiquest.AnkiquestCommunity.Reminders
import org.ankiquest.AnkiquestCompanion
import org.ankiquest.AnkiquestCountdownsActivity
import org.ankiquest.AnkiquestDeckAdapter
import org.ankiquest.AnkiquestDeckSharing
import org.ankiquest.AnkiquestDeckTree
import org.ankiquest.AnkiquestDialogOwner
import org.ankiquest.AnkiquestDonation
import org.ankiquest.AnkiquestDonationCodeDialog
import org.ankiquest.AnkiquestDonationCodes
import org.ankiquest.AnkiquestDonationPrompt
import org.ankiquest.AnkiquestDonationPromptDialog
import org.ankiquest.AnkiquestDonationPublication
import org.ankiquest.AnkiquestDonationRule
import org.ankiquest.AnkiquestDonationRule.Recipient
import org.ankiquest.AnkiquestEcosystemActivity
import org.ankiquest.AnkiquestEndedSession
import org.ankiquest.AnkiquestHosts
import org.ankiquest.AnkiquestIcon
import org.ankiquest.AnkiquestNotificationHealth
import org.ankiquest.AnkiquestNotifier
import org.ankiquest.AnkiquestOptimizeReminder
import org.ankiquest.AnkiquestOptimizeRule
import org.ankiquest.AnkiquestPoll
import org.ankiquest.AnkiquestPreferences
import org.ankiquest.AnkiquestProfileChoice
import org.ankiquest.AnkiquestProviderSignIn
import org.ankiquest.AnkiquestRwkv
import org.ankiquest.AnkiquestSettingsSync
import org.ankiquest.AnkiquestSharing
import org.ankiquest.AnkiquestSubscriptions
import org.ankiquest.AnkiquestTerms
import org.ankiquest.AnkiquestTermsPrompt
import org.ankiquest.AnkiquestUndo
import org.ankiquest.AnkiquestUpdater
import org.ankiquest.HomeAccount
import org.ankiquest.HomeAccountChanged
import org.ankiquest.RwkvImport
import org.ankiquest.RwkvImportError
import org.ankiquest.RwkvLock
import org.ankiquest.RwkvLockEntry
import org.ankiquest.RwkvOfferAdapter
import org.ankiquest.RwkvOfferWords
import org.ankiquest.RwkvOffers
import org.ankiquest.RwkvPhase
import org.ankiquest.RwkvRam
import org.ankiquest.RwkvState
import org.ankiquest.RwkvSwitch
import org.ankiquest.message
import org.ankiquest.ui.R
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.Date
import java.util.TimeZone
import com.ichi2.anki.R as AnkiDroidR
import com.ichi2.anki.common.android.R as CommonR

/**
 * AnkiQuest settings on one short screen: the account, what to be notified about, what friends hear
 * about, and the app itself. A new account needs none of them. Settings the server keeps are read
 * for the signed-in account each time the screen shows, and change only once the server confirms;
 * the rest are this phone's own.
 *
 * The other controls live where they are used: the daily goal on Today, streak protection, muting
 * and deck alerts on a profile, and telling friends about one deck in that deck's menu.
 */
class AnkiquestSettingsFragment : SettingsFragment() {
    override val preferenceResource = AnkiDroidR.xml.preferences_ankiquest
    override val analyticsScreenNameConstant = "prefs.ankiquest"

    private var running = false
    private var deckUndo: AnkiquestUndo? = null

    /** Every server write from this screen, one at a time, so a write never overwrites another's answer. */
    private val serverWrites = Mutex()
    private val refreshServerSettings = mutableListOf<() -> Unit>()
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) AnkiquestPoll.refreshNow(requireContext())
            if (isAdded) showHealth()
        }

    private val rwkvModelPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> importRwkv(uris) }

    // Deliberately memory-only: a restored picker result is discarded after process recreation.
    private var pictureAccount: AnkiquestAvatars.Account? = null
    private var pictureEditor: AlertDialog? = null
    private val profilePicture =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            val account = pictureAccount
            pictureAccount = null
            if (uri == null || account == null) return@registerForActivityResult
            pictureAction {
                AnkiquestAvatars.requireCurrent(account)
                val bitmap = AnkiquestAvatars.prepare(requireContext(), uri)
                AnkiquestAvatars.requireCurrent(account)
                if (!isAdded || view == null) return@pictureAction
                pictureEditor?.dismiss()
                pictureEditor =
                    AnkiquestAvatarEditor.show(requireContext(), bitmap) { cropped ->
                        pictureAction {
                            AnkiquestAvatars.save(account, cropped)
                            AnkiquestPoll.refreshNow(requireContext())
                        }
                    }
            }
        }

    override fun initSubscreen() {
        refreshServerSettings.clear()
        val deckSettings = sharedRead { Ankiquest.notificationSwitches() }
        bindAccount()
        bindNotifications(deckSettings)
        bindSharing(deckSettings)
        bindApp()
        showAccount()
        openRequestedSignIn()
    }

    /** Opens the sign-in dialog once when the screen was opened for it, as by Aki's greeting. */
    private fun openRequestedSignIn() {
        val intent = requireActivity().intent
        if (!intent.getBooleanExtra(EXTRA_SIGN_IN, false)) {
            return
        }

        // Consumed here so a rotation or a return to the screen does not open it again.
        intent.removeExtra(EXTRA_SIGN_IN)
        if (signedIn() == null) {
            showSignIn()
        }
    }

    /** The signed-in account that server settings belong to, or null on a phone that is not signed in. */
    private fun signedIn(): HomeAccount? = HomeAccount.current()?.takeIf { it.token.isNotEmpty() }

    private fun requireSignedIn(): HomeAccount = signedIn() ?: throw HomeAccountChanged()

    /**
     * Without an account, the screen offers signing in and the app's own settings; the rest only
     * appear once there is an account for them to belong to.
     */
    private fun showAccount() {
        val account = signedIn()
        requirePreference<Preference>(R.string.ankiquest_sign_in_key).apply {
            if (account == null) {
                setTitle(R.string.ankiquest_sign_in_title)
                setSummary(
                    if (AnkiquestEndedSession.waiting() != null) {
                        R.string.aq_sign_in_again_body
                    } else {
                        R.string.ankiquest_sign_in_summary
                    },
                )
            } else {
                title = getString(R.string.ankiquest_signed_in_as, account.user)
                summary = account.server.toUri().host ?: account.server
            }
            isSelectable = account == null
        }
        for (key in listOf(R.string.ankiquest_avatar_key, R.string.ankiquest_companion_key, R.string.ankiquest_sign_out_key)) {
            requirePreference<Preference>(key).isVisible = account != null
        }
        // The companion screen saves the choice; this row names it.
        requirePreference<Preference>(
            R.string.ankiquest_companion_key,
        ).setSummary(AnkiquestCompanion.name(requireContext(), AnkiquestCompanion.choice()))
        requirePreference<PreferenceCategory>(R.string.ankiquest_notify_group_key).isVisible = account != null
        requirePreference<PreferenceCategory>(R.string.ankiquest_sharing_group_key).isVisible = account != null
    }

    private fun bindAccount() {
        requirePreference<Preference>(R.string.ankiquest_sign_in_key).setOnPreferenceClickListener {
            if (signedIn() == null) showSignIn()
            true
        }
        requirePreference<Preference>(R.string.ankiquest_avatar_key).setOnPreferenceClickListener {
            pictureAction {
                val account = checkNotNull(AnkiquestAvatars.account()) { getString(R.string.ankiquest_nudges_unavailable) }
                AlertDialog
                    .Builder(requireContext())
                    .setTitle(R.string.ankiquest_avatar_title)
                    .setItems(
                        arrayOf(getString(R.string.ankiquest_avatar_choose), getString(R.string.ankiquest_avatar_remove)),
                    ) { _, option ->
                        if (option == 0) {
                            pictureAction {
                                AnkiquestAvatars.requireCurrent(account)
                                pictureAccount = account
                                try {
                                    profilePicture.launch("image/*")
                                } catch (e: Exception) {
                                    pictureAccount = null
                                    throw e
                                }
                            }
                        } else {
                            AlertDialog
                                .Builder(requireContext())
                                .setMessage(R.string.ankiquest_avatar_remove_confirm)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.ankiquest_avatar_remove) { _, _ ->
                                    pictureAction {
                                        AnkiquestAvatars.remove(account)
                                        AnkiquestPoll.refreshNow(requireContext())
                                    }
                                }.show()
                        }
                    }.show()
            }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_sign_out_key).setOnPreferenceClickListener {
            val account = signedIn() ?: return@setOnPreferenceClickListener true
            AlertDialog
                .Builder(requireContext())
                .setMessage(R.string.ankiquest_sign_out_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.ankiquest_device_sign_out) { _, _ ->
                    lifecycleScope.launch {
                        val result =
                            try {
                                AnkiquestAccountSettings.signOutHere(account)
                                R.string.ankiquest_signed_out
                            } catch (e: IOException) {
                                Timber.w(e, "AnkiQuest sign-out could not be saved")
                                CommonString.something_wrong
                            }
                        if (isAdded) showSnackbar(result)
                    }
                }.show()
            true
        }
    }

    /** Asks for a username and password, and fills in the server, player and token from the answer. */
    private fun showSignIn() {
        val view = layoutInflater.inflate(R.layout.dialog_ankiquest_sign_in, null)
        val server = view.findViewById<EditText>(R.id.ankiquest_sign_in_server)
        val user = view.findViewById<EditText>(R.id.ankiquest_sign_in_user)
        val password = view.findViewById<EditText>(R.id.ankiquest_sign_in_password)
        val code = view.findViewById<EditText>(R.id.ankiquest_sign_in_code)
        val create = view.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)
        val display = view.findViewById<EditText>(R.id.ankiquest_sign_in_display)
        val hint = view.findViewById<TextView>(R.id.ankiquest_sign_in_hint)
        val public = view.findViewById<CheckBox>(R.id.ankiquest_sign_in_public)
        val publicHint = view.findViewById<TextView>(R.id.ankiquest_sign_in_public_hint)
        val status = view.findViewById<TextView>(R.id.ankiquest_sign_in_status)
        val prefs = AnkiDroidApp.sharedPrefs()
        server.setText(prefs.getString(AnkiquestPreferences.PREF_URL, null)?.takeIf { it.isNotBlank() } ?: AnkiquestAccount.DEFAULT_SERVER)
        user.setText(AnkiquestAccountSettings.signInUsername(server.text.toString()))
        var usernameEdited = false
        var updatingSuggestion = false

        // A second-factor code belongs to the account the server asked about; any change drops it.
        val dropCode = {
            code.visibility = View.GONE
            code.text.clear()
        }
        user.doAfterTextChanged {
            dropCode()
            if (!updatingSuggestion) {
                usernameEdited = true
            }
        }
        server.doAfterTextChanged {
            dropCode()
            if (!usernameEdited) {
                updatingSuggestion = true
                user.setText(AnkiquestAccountSettings.signInUsername(it.toString()))
                updatingSuggestion = false
            }
        }
        val dialog =
            AlertDialog
                .Builder(requireContext())
                .setTitle(R.string.ankiquest_sign_in_title)
                .setView(view)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.ankiquest_sign_in_submit, null)
                .show()
        val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        create.setOnCheckedChangeListener { _, creating ->
            dropCode()
            val shown = if (creating) View.VISIBLE else View.GONE
            listOf(display, public, publicHint, hint).forEach { it.visibility = shown }
            submit.setText(if (creating) R.string.ankiquest_sign_in_submit_create else R.string.ankiquest_sign_in_submit)
        }

        fun readForm() =
            AnkiquestAccount.Credentials(
                url =
                    server.text
                        .toString()
                        .trim()
                        .trimEnd('/'),
                user =
                    user.text
                        .toString()
                        .trim()
                        .lowercase(),
                password = password.text.toString(),
                display = display.text.toString().trim(),
                create = create.isChecked,
                code = if (code.isShown) code.text.toString().trim() else "",
                profile = if (public.isChecked) AnkiquestAccount.Profile.PUBLIC else AnkiquestAccount.Profile.PRIVATE,
            )

        fun submitForm(terms: Int? = null) {
            val credentials = readForm()
            if (credentials.url.isEmpty() || credentials.user.isEmpty() || credentials.password.isEmpty()) {
                status.setText(R.string.ankiquest_sign_in_missing)
                return
            }
            submit.isEnabled = false
            status.setText(R.string.ankiquest_sign_in_connecting)
            lifecycleScope.launch {
                try {
                    val signed = AnkiquestAccount.submit(credentials.copy(terms = terms))
                    if (!isAdded) return@launch
                    AnkiquestProfileChoice.signIn(signed)
                    dialog.dismiss()
                    if (signed.pendingProfile == null) {
                        showSnackbar(getString(R.string.ankiquest_sign_in_done, signed.user))
                    } else {
                        signedIn()?.let(::askProfileRetry)
                    }
                    AnkiquestPoll.refreshNow(requireContext())
                    bindDonation()
                    if (AnkiquestDonation.movable()) {
                        askToMove()
                    } else if (credentials.create) {
                        askForDonation(AnkiquestDonationRule.Moment.SIGN_UP)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isAdded) return@launch
                    submit.isEnabled = true
                    status.text = AnkiquestAccount.message(requireContext(), e, credentials.url)
                    // A right password for an account with two-factor: ask for the code next.
                    if (e is AnkiquestAccount.SecondFactorNeeded) {
                        code.visibility = View.VISIBLE
                        code.text.clear()
                        code.requestFocus()
                    }
                    if (e is AnkiquestAccount.TermsNeeded) {
                        // A reply and its confirmation belong to the same server and signup form.
                        fun unchanged() = isAdded && dialog.isShowing && readForm() == credentials

                        if (!unchanged()) {
                            return@launch
                        }
                        AnkiquestTermsPrompt.show(requireActivity() as AnkiActivity, AnkiquestTerms.page(credentials.url)) {
                            if (unchanged()) {
                                submitForm(e.version)
                            }
                        }
                    }
                }
            }
        }

        submit.setOnClickListener { submitForm() }
        bindProviders(view.findViewById(R.id.ankiquest_sign_in_providers), server, dialog)
    }

    /**
     * Shows a button per provider the server in [server] signs the app in with, and opens the
     * sign-in in the browser from it. The answer comes back to AnkiquestProviderReturnActivity.
     */
    private fun bindProviders(
        buttons: LinearLayout,
        server: EditText,
        dialog: AlertDialog,
    ) {
        var loading: Job? = null

        fun show(
            address: String,
            offered: List<String>,
        ) {
            buttons.removeAllViews()
            for (key in offered) {
                buttons.addView(
                    MaterialButton(requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = getString(R.string.ankiquest_sign_in_with, AnkiquestProviderSignIn.NAMES.getValue(key))
                        tag = key
                        setOnClickListener {
                            val redirect = AnkiquestProviderSignIn.redirect(requireContext().packageName)
                            val url = AnkiquestProviderSignIn.start(address, key, redirect)
                            dialog.dismiss()
                            (requireActivity() as? AnkiActivity)?.openUrl(url.toUri()) ?: openUrl(url.toUri())
                            showSnackbar(R.string.ankiquest_sign_in_browser)
                        }
                    },
                )
            }
            buttons.isVisible = offered.isNotEmpty()
        }

        // Asked again once the address has stopped changing for a moment.
        fun load() {
            loading?.cancel()
            buttons.isVisible = false
            val address =
                server.text
                    .toString()
                    .trim()
                    .trimEnd('/')
            if (address.isEmpty() || AnkiquestHosts.insecure(address)) return
            loading =
                lifecycleScope.launch {
                    delay(PROVIDER_LOOKUP_DELAY_MS)
                    val offered = AnkiquestProviderSignIn.providers(address)
                    if (isAdded && dialog.isShowing) show(address, offered)
                }
        }
        server.doAfterTextChanged { load() }
        dialog.setOnDismissListener { loading?.cancel() }
        load()
    }

    private fun askProfileRetry(account: HomeAccount) {
        if (!isAdded || signedIn()?.scope != account.scope) return
        val choice = AnkiquestProfileChoice.pending(account) ?: return
        val publish = choice == AnkiquestAccount.Profile.PUBLIC
        AlertDialog
            .Builder(requireContext())
            .setMessage(if (publish) R.string.ankiquest_profile_public_pending else R.string.ankiquest_profile_pending)
            .setNegativeButton(R.string.ankiquest_greeting_later, null)
            .setPositiveButton(if (publish) R.string.ankiquest_profile_publish else R.string.ankiquest_profile_retry) { _, _ ->
                lifecycleScope.launch {
                    AnkiquestProfileChoice.retry(account, confirmed = choice)
                    askProfileRetry(account)
                }
            }.show()
    }

    /**
     * Three switches and the reminder timing. Each switch stands for a few underlying settings, on
     * the server and on this phone, and shows on while any of them is on.
     */
    private fun bindNotifications(switches: suspend () -> JSONObject) {
        bindServerToggle(
            R.string.ankiquest_notify_friends_key,
            read = { AnkiquestSubscriptions.repository.load(requireSignedIn()).enabled },
            save = { AnkiquestSubscriptions.repository.setEnabled(requireSignedIn(), it).enabled },
            notify = true,
        )
        val reminders = sharedRead { AnkiquestCommunity.reminders(requireSignedIn()) }
        bindServerToggle(
            R.string.ankiquest_notify_reminders_key,
            read = { reminders().enabled.isNotEmpty() || AnkiquestNotifier.streakReminder() },
            save = { on ->
                val saved = saveReminders { it.copy(enabled = if (on) AnkiquestCommunity.Reminder.entries.toSet() else emptySet()) }
                AnkiquestNotifier.setStreakReminder(on)
                saved.enabled.isNotEmpty() || AnkiquestNotifier.streakReminder()
            },
            notify = true,
        )
        bindReminderTiming(reminders)
        bindServerToggle(
            R.string.ankiquest_notify_moments_key,
            read = {
                val read = switches()
                read.optBoolean(Ankiquest.NUDGES) || Ankiquest.celebrations(read) || AnkiquestNotifier.rankAlerts()
            },
            save = { on ->
                val saved =
                    serverWrites.withLock {
                        Ankiquest.setNotificationSwitch(Ankiquest.NUDGES, on)
                        Ankiquest.setNotificationSwitch(Ankiquest.CELEBRATIONS, on)
                    }
                AnkiquestNotifier.setRankAlerts(on)
                saved.optBoolean(Ankiquest.NUDGES) || Ankiquest.celebrations(saved) || AnkiquestNotifier.rankAlerts()
            },
            notify = true,
        )
        requirePreference<Preference>(R.string.ankiquest_health_key).setOnPreferenceClickListener {
            showNotificationHealth()
            true
        }
    }

    /** Saves the reminders [change] makes of the server's current ones, read again first so nothing else is overwritten. */
    private suspend fun saveReminders(change: (Reminders) -> Reminders): Reminders =
        serverWrites.withLock {
            val account = requireSignedIn()
            AnkiquestCommunity.saveReminders(account, change(AnkiquestCommunity.reminders(account)))
        }

    /** When the daily reminder comes, and the quiet hours that hold back every reminder. */
    private fun bindReminderTiming(read: suspend () -> Reminders) {
        val time = requirePreference<ListPreference>(R.string.ankiquest_reminder_time_key)
        val quiet = requirePreference<Preference>(R.string.ankiquest_quiet_hours_key)
        time.entries = Reminders.HOURS.map(::hourLabel).toTypedArray()
        time.entryValues = Reminders.HOURS.map { it.toString() }.toTypedArray()
        time.dialogTitle = time.title
        var loaded: Reminders? = null
        var generation = 0

        fun show(reminders: Reminders?) {
            loaded = reminders
            time.isEnabled = reminders != null
            quiet.isEnabled = reminders != null
            if (reminders == null) {
                time.setSummary(R.string.ankiquest_check_running)
                quiet.setSummary(R.string.ankiquest_check_running)
                return
            }
            time.value = reminders.hour.toString()
            time.summary = time.entry
            quiet.summary =
                if (reminders.quiet) {
                    getString(R.string.ankiquest_quiet_hours_range, hourLabel(reminders.quietStart), hourLabel(reminders.quietEnd))
                } else {
                    getString(R.string.ankiquest_quiet_hours_none)
                }
        }

        fun run(action: suspend () -> Reminders) {
            val request = ++generation
            val account = signedIn()
            show(null)
            lifecycleScope.launch {
                try {
                    val reminders = action()
                    if (request != generation || signedIn()?.scope != account?.scope || !isAdded) return@launch
                    show(reminders)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (request != generation || !isAdded) return@launch
                    val message = getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName)
                    time.summary = message
                    quiet.summary = message
                }
            }
        }
        refreshServerSettings.add { run(read) }
        time.setOnPreferenceChangeListener { _, value ->
            val hour = (value as? String)?.toIntOrNull()
            if (hour != null && loaded != null) run { saveReminders { it.copy(hour = hour) } }
            false
        }
        quiet.setOnPreferenceClickListener {
            val current = loaded ?: return@setOnPreferenceClickListener true
            chooseQuietHours(current) { start, end -> run { saveReminders { it.copy(quietStart = start, quietEnd = end) } } }
            true
        }
    }

    /** Asks for the hours reminders stay silent; the same hour for both ends turns quiet hours off. */
    private fun chooseQuietHours(
        current: Reminders,
        save: (start: Int, end: Int) -> Unit,
    ) {
        val context = requireContext()
        val hours = Reminders.HOURS.map(::hourLabel)

        fun picker(
            label: Int,
            hour: Int,
        ): Pair<TextView, Spinner> =
            TextView(context).apply { setText(label) } to
                Spinner(context).apply {
                    adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, hours)
                    setSelection(hour)
                }
        val (fromLabel, from) = picker(R.string.ankiquest_quiet_hours_from, current.quietStart)
        val (untilLabel, until) = picker(R.string.ankiquest_quiet_hours_until, current.quietEnd)
        val padding = (20 * resources.displayMetrics.density).toInt()
        val content =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding / 2, padding, 0)
                listOf(fromLabel, from, untilLabel, until).forEach(::addView)
            }
        AlertDialog
            .Builder(context)
            .setTitle(R.string.ankiquest_quiet_hours_title)
            .setView(content)
            .setPositiveButton(R.string.ankiquest_deck_notifications_save) { _, _ ->
                save(from.selectedItemPosition, until.selectedItemPosition)
            }.setNeutralButton(R.string.ankiquest_quiet_hours_turn_off) { _, _ ->
                save(current.quietStart, current.quietStart)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** An hour of the day as this device writes times, such as "20:00" or "8:00 PM". */
    private fun hourLabel(hour: Int): String =
        DateFormat
            .getTimeFormat(requireContext())
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(hour * 3_600_000L))

    private fun bindSharing(switches: suspend () -> JSONObject) {
        bindServerToggle(
            R.string.ankiquest_share_moments_key,
            read = { AnkiquestSharing.settings(requireSignedIn()).shared },
            save = { on ->
                serverWrites.withLock {
                    val account = requireSignedIn()
                    AnkiquestSharing.saveSettings(account, AnkiquestSharing.settings(account).switched(on), dailyCap = null).shared
                }
            },
        )
        val global = AnkiquestBoards.GLOBAL_SETTING
        bindServerToggle(
            R.string.ankiquest_show_global_key,
            read = { switches().opt(global) as? Boolean },
            save = { Ankiquest.setNotificationSwitch(global, it).getBoolean(global) },
        )
        bindAction(R.string.ankiquest_moments_decks_key) { account ->
            if (account == null || account.token.isEmpty()) {
                return@bindAction null
            }
            deckUndo?.clear()
            val owner = AnkiquestDialogOwner(requireActivity(), account, viewLifecycleOwner.lifecycle)
            try {
                if (!owner.isCurrent()) {
                    owner.close()
                    return@bindAction null
                }
                val settings = Ankiquest.deckNotificationSettings(account)
                if (!owner.isCurrent()) {
                    owner.close()
                    return@bindAction null
                }
                showDeckNotifications(account, owner, settings)
                null
            } catch (e: CancellationException) {
                owner.close()
                throw e
            } catch (e: Exception) {
                if (owner.isCurrent()) {
                    val failed =
                        AlertDialog
                            .Builder(requireContext())
                            .setTitle(requirePreference<Preference>(R.string.ankiquest_moments_decks_key).title)
                            .setMessage(getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName))
                            .setPositiveButton(android.R.string.ok, null)
                            .create()
                    owner.show(failed)
                } else {
                    owner.close()
                }
                null
            }
        }
    }

    private fun bindApp() {
        val moodIcon = requirePreference<SwitchPreferenceCompat>(R.string.ankiquest_mood_icon_key)
        moodIcon.isVisible = AnkiquestIcon.available(requireContext())
        moodIcon.setOnPreferenceChangeListener { _, enabled ->
            if (enabled == true) {
                // Queue the last known mood before the poll refreshes it.
                AnkiquestIcon.showLastKnown(requireContext(), TimeManager.time.intTimeMS())
                AnkiquestPoll.refreshNow(requireContext())
            } else {
                AnkiquestIcon.show(requireContext(), AnkiquestIcon.Mood.DEFAULT)
            }
            true
        }
        // Builds without a self-updater hide its settings; their store updates them.
        val updates = AnkiquestUpdater.source() == AnkiquestUpdater.Source.GITHUB
        requirePreference<Preference>(R.string.ankiquest_update_channel_key).isVisible = updates
        requirePreference<Preference>(R.string.ankiquest_check_updates_key).isVisible = updates
        requirePreference<Preference>(R.string.ankiquest_check_updates_key).summary =
            getString(
                R.string.ankiquest_check_updates_summary,
                AnkiquestUpdater.installed() ?: getString(R.string.ankiquest_local_build),
            )
        bindAction(R.string.ankiquest_check_updates_key) { AnkiquestUpdater.checkNow(requireActivity()) }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_ecosystem_key).setOnPreferenceClickListener {
            startActivity(AnkiquestEcosystemActivity.intent(requireContext()))
            true
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_countdowns_key).setOnPreferenceClickListener {
            startActivity(AnkiquestCountdownsActivity.intent(requireContext()))
            true
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_debug_info_key).setOnPreferenceClickListener {
            launchCatchingTask { DebugInfoService.copyReport(requireContext()) }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_update_channel_key).setOnPreferenceChangeListener { _, _ ->
            AnkiquestUpdater.checkSoon()
            true
        }
        requirePreference<Preference>(R.string.aq_privacy_key).setOnPreferenceClickListener {
            openPrivacyNotice()
            true
        }
        bindRwkv()
        bindOptimizeReminder()
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_page_key).setOnPreferenceClickListener {
            requireContext().openUrl(AnkiDroidR.string.link_donation_campaign)
            true
        }
        bindDonation()
    }

    /** The switch is the reminder's off state; turning it on keeps a snooze or dismissal. */
    private fun bindOptimizeReminder() {
        val reminder = requirePreference<SwitchPreferenceCompat>(AnkiDroidR.string.ankiquest_optimize_reminder_key)
        reminder.isChecked = AnkiquestOptimizeReminder.state() != AnkiquestOptimizeRule.State.Off
        reminder.setOnPreferenceChangeListener { _, enabled ->
            val event = if (enabled == true) AnkiquestOptimizeRule.Event.TURN_ON else AnkiquestOptimizeRule.Event.TURN_OFF
            launchCatchingTask {
                AnkiquestOptimizeReminder.record(event)
                reminder.isChecked = AnkiquestOptimizeReminder.state() != AnkiquestOptimizeRule.State.Off
            }
            false
        }
    }

    /** Asks only after [moment] is complete, so no answer can change it. */
    private fun askForDonation(moment: AnkiquestDonationRule.Moment) {
        launchCatchingTask { AnkiquestDonation.ask(requireActivity(), moment) }
    }

    /** Both switches show the server's record for this collection, and stay off and disabled without it. */
    private fun bindDonation() {
        showDonation(null)
        showPublication(null, null)
        launchCatchingTask {
            val decision = AnkiquestDonation.check()
            val publication = decision?.let { AnkiquestDonation.publication(it) }
            val id = AnkiquestDonation.campaignId()
            val earlier = AnkiquestDonation.earlierIds()
            val code = AnkiquestDonation.code()
            val movable = AnkiquestDonation.movable()
            val lost = AnkiquestDonation.lost()
            val elsewhere = decision == null && AnkiquestDonation.elsewhere()
            val unverified = if (decision == null && !elsewhere) AnkiquestDonation.unverified() else null
            val offered = decision != null || AnkiquestDonation.offered()
            if (isAdded) {
                showDonation(decision, offered, elsewhere)
                showPublication(decision, publication)
                bindCampaignId(AnkiDroidR.string.ankiquest_donation_id_key, id)
                bindCampaignId(AnkiDroidR.string.ankiquest_donation_earlier_key, earlier.joinToString("\n").ifEmpty { null })
                bindDonationCode(code?.id, movable, offered)
                bindLostDonation(unverified ?: lost.firstOrNull(), unverified != null)

                // Keep withdrawal and ID rows reachable even when enrollment is unavailable.
                val group = requirePreference<PreferenceCategory>(AnkiDroidR.string.ankiquest_donation_group_key)
                group.isVisible = (0 until group.preferenceCount).any { group.getPreference(it).isVisible }
            }
        }
    }

    /** IDs stay after a withdrawal: the campaign needs them to delete what it already has. */
    private fun bindCampaignId(
        key: Int,
        id: String?,
    ) {
        requirePreference<Preference>(key).apply {
            isVisible = id != null
            summary = id
            setOnPreferenceClickListener {
                val clip = ClipData.newPlainText(title, id)
                requireContext().getSystemService<ClipboardManager>()?.setPrimaryClip(clip)
                showSnackbar(AnkiDroidR.string.aq_donation_copied)
                true
            }
        }
    }

    /** What a donation without an account needs: its code, or a field for a code saved elsewhere. */
    private fun bindDonationCode(
        id: String?,
        movable: Boolean,
        offered: Boolean,
    ) {
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_code_key).apply {
            isVisible = id != null
            setOnPreferenceClickListener {
                id?.let { AnkiquestDonationCodeDialog.show(requireActivity(), it) }
                true
            }
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_move_key).apply {
            isVisible = movable
            setOnPreferenceClickListener {
                askToMove()
                true
            }
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_saved_code_key).apply {
            isVisible = offered
            setOnPreferenceClickListener {
                askForSavedCode()
                true
            }
        }
    }

    /**
     * A donation the switches cannot stop: a sync removed its ID, or the server doesn't answer
     * ([unverified]). Only this row leads to it.
     */
    private fun bindLostDonation(
        id: String?,
        unverified: Boolean,
    ) {
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_lost_key).apply {
            isVisible = id != null
            setTitle(if (unverified) AnkiDroidR.string.aq_donation_withdraw else AnkiDroidR.string.aq_donation_lost)
            setSummary(if (unverified) AnkiDroidR.string.aq_donation_setting_unverified else AnkiDroidR.string.aq_donation_lost_summary)
            setOnPreferenceClickListener {
                id?.let { askAboutLost(it, unverified) }
                true
            }
        }
    }

    private fun askAboutLost(
        id: String,
        unverified: Boolean,
    ) {
        val body = if (unverified) AnkiDroidR.string.aq_donation_unverified_body else AnkiDroidR.string.aq_donation_lost_body
        val dialog =
            AlertDialog
                .Builder(requireContext())
                .setTitle(if (unverified) AnkiDroidR.string.aq_donation_withdraw else AnkiDroidR.string.aq_donation_lost)
                .setMessage(getString(body, id))
                .setPositiveButton(AnkiDroidR.string.aq_donation_withdraw) { _, _ ->
                    launchCatchingTask {
                        val done = AnkiquestDonation.withdrawLost(requireContext().applicationContext, id)
                        if (isAdded) {
                            val result = if (done) AnkiDroidR.string.aq_donation_withdrawn else AnkiDroidR.string.aq_donation_withdraw_later
                            showSnackbar(result)
                            bindDonation()
                        }
                    }
                }.setNegativeButton(android.R.string.cancel, null)
        if (AnkiquestDonationCodes.find(id) != null) {
            dialog.setNeutralButton(AnkiDroidR.string.aq_donation_code) { _, _ -> AnkiquestDonationCodeDialog.show(requireActivity(), id) }
        }
        dialog.show()
    }

    /** Signing in never moves a donation by itself. */
    private fun askToMove() {
        AlertDialog
            .Builder(requireContext())
            .setTitle(AnkiDroidR.string.aq_donation_move)
            .setMessage(AnkiDroidR.string.aq_donation_move_body)
            .setPositiveButton(AnkiDroidR.string.aq_donation_move_yes) { _, _ ->
                launchCatchingTask {
                    val moved = AnkiquestDonation.move()
                    if (isAdded) {
                        showSnackbar(if (moved == null) AnkiDroidR.string.aq_donation_move_failed else AnkiDroidR.string.aq_donation_moved)
                        bindDonation()
                    }
                }
            }.setNegativeButton(AnkiDroidR.string.aq_donation_move_no, null)
            .show()
    }

    /** Withdraws, with a saved ID and code, a donation this device does not know. */
    private fun askForSavedCode() {
        val field =
            EditText(requireContext()).apply {
                setHint(AnkiDroidR.string.aq_donation_saved_code_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                minLines = 2
            }
        val recipients = Recipient.entries.toMutableSet()
        val names = arrayOf(getString(AnkiDroidR.string.aq_donation_code_server), getString(AnkiDroidR.string.aq_donation_code_campaign))
        AlertDialog
            .Builder(requireContext())
            .setTitle(AnkiDroidR.string.aq_donation_saved_code)
            .setMultiChoiceItems(names, booleanArrayOf(true, true)) { _, which, checked ->
                val recipient = listOf(Recipient.SERVER, Recipient.CAMPAIGN)[which]
                if (checked) recipients += recipient else recipients -= recipient
            }.setView(field)
            .setPositiveButton(AnkiDroidR.string.aq_donation_withdraw) { _, _ ->
                val saved = AnkiquestDonationCodes.parse(field.text.toString())
                if (saved == null || recipients.isEmpty()) {
                    showSnackbar(AnkiDroidR.string.aq_donation_withdraw_failed)
                    return@setPositiveButton
                }
                launchCatchingTask {
                    val done = AnkiquestDonation.withdrawSaved(saved.first, saved.second, recipients)
                    if (isAdded) {
                        showSnackbar(if (done) AnkiDroidR.string.aq_donation_withdrawn else AnkiDroidR.string.aq_donation_withdraw_failed)
                        bindDonation()
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDonation(
        decision: AnkiquestDonationPrompt.Decision?,
        offered: Boolean = true,
        elsewhere: Boolean = false,
    ) {
        val consent = decision?.current()
        val available = AnkiquestDonationPrompt.export() == AnkiquestDonationRule.Export.AVAILABLE
        val campaign = AnkiquestDonation.campaign != null
        // Export is needed to enroll, but never to withdraw or recover an earlier donation.
        val canEnroll = available && offered
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_page_key).isVisible = canEnroll && campaign
        for ((key, recipient) in DONATION_SWITCHES) {
            val donation = requirePreference<SwitchPreferenceCompat>(key)
            donation.isVisible = canEnroll && (campaign || recipient == Recipient.SERVER)
            if (decision == null || consent == null) {
                donation.isEnabled = false
                donation.isChecked = false
                donation.onPreferenceChangeListener = null
                donation.setSummary(
                    when {
                        !available -> AnkiDroidR.string.aq_donation_setting_unavailable
                        elsewhere -> AnkiDroidR.string.aq_donation_setting_elsewhere
                        else -> AnkiDroidR.string.aq_donation_setting_unverified
                    },
                )
                continue
            }
            // A withdrawal the server has not confirmed yet already counts here, and so does a yes that waits for reviews.
            val donating = { of: Recipient -> AnkiquestDonation.donating(decision, of) }
            donation.isChecked = donating(recipient)
            // Another device can have enrolled the campaign too: then it can be withdrawn here.
            donation.isVisible = donation.isVisible || donating(recipient)
            // Enrolling covers both recipients, so one alone cannot be turned on again.
            donation.isEnabled = donating(recipient) || Recipient.entries.none(donating)
            val tooLarge = donating(recipient) && AnkiquestDonation.tooLarge(decision, recipient)
            donation.setSummary(
                when {
                    tooLarge -> AnkiDroidR.string.aq_donation_too_large
                    campaign || recipient == Recipient.CAMPAIGN -> AnkiDroidR.string.aq_donation_setting_summary
                    else -> AnkiDroidR.string.aq_donation_setting_summary_server
                },
            )
            donation.setOnPreferenceChangeListener { _, enabled ->
                if (enabled == true) {
                    askToDonate(decision)
                } else {
                    showDonation(null)
                    launchCatchingTask {
                        AnkiquestDonation.withdraw(requireContext().applicationContext, decision, recipient)
                        bindDonation()
                    }
                }
                false
            }
        }
    }

    /** Shows only while the campaign gets this collection's donation. */
    private fun showPublication(
        decision: AnkiquestDonationPrompt.Decision?,
        choice: AnkiquestDonationPublication.Choice?,
    ) {
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_donation_public_key).apply {
            isVisible = decision != null && choice != null
            // Another device's yes can only be taken back there, or by withdrawing.
            isEnabled = choice != AnkiquestDonationPublication.Choice.ELSEWHERE
            setSummary(
                when (choice) {
                    AnkiquestDonationPublication.Choice.YES -> AnkiDroidR.string.aq_donation_public_yes
                    AnkiquestDonationPublication.Choice.ELSEWHERE -> AnkiDroidR.string.aq_donation_public_elsewhere
                    else -> AnkiDroidR.string.aq_donation_public_no
                },
            )
            setOnPreferenceClickListener {
                decision?.let { askToPublish(it, choice == AnkiquestDonationPublication.Choice.YES) }
                true
            }
        }
    }

    private fun askToPublish(
        decision: AnkiquestDonationPrompt.Decision,
        ticked: Boolean,
    ) {
        AlertDialog
            .Builder(requireContext())
            .setView(AnkiquestDonationPublication.box(requireContext(), AnkiDroidR.string.aq_donation_public_device, ticked))
            .setPositiveButton(CommonR.string.save) { dialog, _ ->
                val publish = AnkiquestDonationPublication.ticked(dialog as? AlertDialog)
                launchCatchingTask {
                    AnkiquestDonation.publish(decision, publish)
                    if (isAdded) {
                        bindDonation()
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .create()
            .apply { window?.setTitle(getString(AnkiDroidR.string.aq_donation_public_setting)) }
            .show()
    }

    /** Turning a switch on enrolls both recipients, so the player gets the same question as at the prompt's moments. */
    private fun askToDonate(decision: AnkiquestDonationPrompt.Decision) {
        val context = requireContext().applicationContext
        AnkiquestDonationPromptDialog
            .forSettings(decision) { publish ->
                if (isAdded) {
                    showDonation(null)
                }
                AnkiquestDonation.accept(context, decision, AnkiquestDonationRule.Event.TURN_ON, publish) { confirmed ->
                    if (isAdded) {
                        bindDonation()
                        AnkiquestDonationCodeDialog.offer(requireActivity(), confirmed)
                    }
                }
            }.showNow(parentFragmentManager, "AnkiquestDonationSettings")
    }

    /**
     * Turning the RWKV switch on runs the checks first: it stays on only if they pass and the
     * backend takes the models, otherwise it stays off and says why (#433, #442). [AnkiquestRwkv]
     * saves the switch, so the listener never lets the preference change itself.
     */
    private fun bindRwkv() {
        requirePreference<SwitchPreferenceCompat>(AnkiDroidR.string.ankiquest_rwkv_key).setOnPreferenceChangeListener { _, enabled ->
            if (enabled == true) {
                runRwkv({ context, ram -> AnkiquestRwkv.enable(context, ram) }) { state ->
                    if (state is RwkvState.Refused) {
                        showSnackbar(AnkiquestRwkv.summary(state))
                    }
                    if (state.switch == RwkvSwitch.ON) {
                        askForDonation(AnkiquestDonationRule.Moment.RWKV_ON)
                    }
                }
            } else {
                runRwkv({ context, _ -> AnkiquestRwkv.disable(context) }) { }
            }
            false
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_rwkv_models_key).setOnPreferenceClickListener {
            showRwkvImport()
            true
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_rwkv_guide_key).setOnPreferenceClickListener {
            startActivity(AnkiquestChangelogActivity.guideIntent(requireContext()))
            true
        }
        runRwkv({ context, ram -> AnkiquestRwkv.restore(context, ram) }) { }

        // A model allowed past the memory limit may fail after it started: show why RWKV turned off.
        lifecycleScope.launch {
            AnkiquestRwkv.refused.collect { state ->
                if (!isAdded) {
                    return@collect
                }
                showRwkv(state)
                showSnackbar(AnkiquestRwkv.summary(state))
            }
        }
    }

    /** Runs a transition that reads the phone and collection, then shows its state. */
    private fun runRwkv(
        transition: suspend (Context, RwkvRam) -> RwkvState,
        after: (RwkvState) -> Unit,
    ) {
        val context = requireContext().applicationContext
        val ram = AndroidRwkvRam(context)
        launchCatchingTask {
            val state = transition(context, ram)
            if (!isAdded) {
                return@launchCatchingTask
            }
            showRwkv(state)
            after(state)
        }
    }

    private fun showRwkv(state: RwkvState) {
        val rwkv = findPreference<SwitchPreferenceCompat>(getString(AnkiDroidR.string.ankiquest_rwkv_key)) ?: return
        rwkv.isChecked = state.switch == RwkvSwitch.ON
        rwkv.setSummary(AnkiquestRwkv.summary(state))
        showRwkvModels()
    }

    /** The imported models, as the lock file names them. */
    private fun showRwkvModels() {
        val models = findPreference<Preference>(getString(AnkiDroidR.string.ankiquest_rwkv_models_key)) ?: return
        val stored = AnkiquestRwkv.store(requireContext()).stored()
        models.summary =
            if (stored.isEmpty()) {
                getString(AnkiDroidR.string.ankiquest_rwkv_models_none)
            } else {
                val words = RwkvOfferWords(requireContext())
                stored.joinToString { words.name(it) }
            }
    }

    /** The weights are not ours to ship: the player downloads them and picks the files. */
    private fun showRwkvImport() {
        AlertDialog
            .Builder(requireContext())
            .setTitle(AnkiDroidR.string.ankiquest_rwkv_models_title)
            .setMessage(getString(AnkiDroidR.string.ankiquest_rwkv_import_message, RwkvLock.RELEASE))
            .setPositiveButton(AnkiDroidR.string.ankiquest_rwkv_import_download) { _, _ -> showRwkvDownload() }
            .setNeutralButton(AnkiDroidR.string.ankiquest_rwkv_import_choose) { _, _ -> rwkvModelPicker.launch(arrayOf(ANY_FILE)) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Every model of the release, with its download size and the memory it needs for this
     * collection. A model that does not fit is greyed out with the reason; picking one downloads it.
     */
    private fun showRwkvDownload() {
        val context = requireContext().applicationContext
        launchCatchingTask {
            val list = AnkiquestRwkv.offers(context, AndroidRwkvRam(context))
            if (!isAdded) {
                return@launchCatchingTask
            }
            val adapter = RwkvOfferAdapter(requireContext(), list) { entry, override -> AnkiquestRwkv.override(entry, override) }
            AlertDialog
                .Builder(requireContext())
                .setTitle(AnkiDroidR.string.ankiquest_rwkv_import_download)
                .setAdapter(adapter) { _, which -> downloadRwkv(adapter.list.offers[which].entry) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** Downloads [entry], and its two-head model if it needs one, saying which file is fetched or checked. */
    @Suppress("Deprecation") // ProgressDialog, as withProgressDialog shows it
    private fun downloadRwkv(entry: RwkvLockEntry) {
        val activity = requireActivity()
        val context = activity.applicationContext
        // Named here, on the main thread: the progress is reported from the download's thread.
        val words = RwkvOfferWords(activity)
        val names = RwkvOffers.runsWith(entry).associateWith { words.name(it) }
        launchCatchingTask {
            val results =
                withProgressDialog(activity, onCancel = null) { dialog ->
                    AnkiquestRwkv.download(context, entry) { file, phase ->
                        val text =
                            when (phase) {
                                RwkvPhase.DOWNLOADING ->
                                    context.getString(
                                        AnkiDroidR.string.ankiquest_rwkv_downloading,
                                        names.getValue(file),
                                    )
                                RwkvPhase.VERIFYING -> context.getString(AnkiDroidR.string.ankiquest_rwkv_verifying)
                            }
                        activity.runOnUiThread { dialog.setMessage(text) }
                    }
                }
            if (!isAdded) {
                return@launchCatchingTask
            }
            showSnackbar(rwkvImportText(results))
            runRwkv({ appContext, ram -> AnkiquestRwkv.restore(appContext, ram) }) { }
        }
    }

    private fun importRwkv(uris: List<Uri>) {
        if (uris.isEmpty()) {
            return
        }
        val context = requireContext().applicationContext
        launchCatchingTask {
            val results =
                withContext(ioDispatcher) {
                    val inputs = uris.map { uri -> { context.contentResolver.openInputStreamSafe(uri) ?: throw IOException(NO_STREAM) } }
                    AnkiquestRwkv.import(context, inputs)
                }
            if (!isAdded) {
                return@launchCatchingTask
            }
            showSnackbar(rwkvImportText(results))
            runRwkv({ appContext, ram -> AnkiquestRwkv.restore(appContext, ram) }) { }
        }
    }

    private fun rwkvImportText(results: List<RwkvImport>): String {
        val imported = results.filterIsInstance<RwkvImport.Imported>().flatMap { it.entries }
        if (imported.isNotEmpty()) {
            return getString(AnkiDroidR.string.ankiquest_rwkv_imported, imported.joinToString { it.id.uppercase() })
        }
        val errors = results.filterIsInstance<RwkvImport.Rejected>().map { it.error }.toSet()
        // The most specific reason: an unknown file only when nothing else went wrong.
        val error = errors.firstOrNull { it != RwkvImportError.UNKNOWN_FILE } ?: RwkvImportError.UNKNOWN_FILE
        return getString(AnkiquestRwkv.importError(error))
    }

    /**
     * The server's privacy notice opens in the browser: it is the operator's own legal text, filled
     * in with their details and only published as a web page, so the app shows exactly that page.
     */
    private fun openPrivacyNotice() {
        val url = Ankiquest.privacyUrl()
        if (url == null) {
            AlertDialog
                .Builder(requireContext())
                .setMessage(Ankiquest.unconfigured(requireContext()))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        (requireActivity() as AnkiActivity).openUrl(url.toUri())
    }

    private fun pictureAction(action: suspend () -> Unit) {
        val preference = requirePreference<Preference>(R.string.ankiquest_avatar_key)
        if (!preference.isEnabled) return
        preference.isEnabled = false
        lifecycleScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAdded) {
                    AlertDialog
                        .Builder(requireContext())
                        .setTitle(R.string.ankiquest_avatar_title)
                        .setMessage(getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } finally {
                preference.isEnabled = true
            }
        }
    }

    private fun openAlertSettings(nudge: Boolean) {
        try {
            startActivity(AnkiquestNotifier.alertSettingsIntent(requireContext(), nudge))
        } catch (_: ActivityNotFoundException) {
            openAppSettingsScreen()
        }
    }

    /** The warning at the top of the screen, there only while a signed-in player's alerts cannot reach them. */
    private fun showHealth() {
        requirePreference<Preference>(R.string.ankiquest_health_key).isVisible =
            signedIn() != null && !AnkiquestNotifier.deliverable(requireContext())
    }

    /** What stops alerts, and the way to each Android setting that can fix it. */
    @VisibleForTesting
    internal fun showNotificationHealth() {
        val context = requireContext()
        val permissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val state = { enabled: Boolean -> getString(if (enabled) R.string.ankiquest_health_allowed else R.string.ankiquest_health_blocked) }
        val lastSync =
            AnkiquestNotificationHealth.lastSuccessfulSync()?.let { at ->
                val date = Date(at)
                "${DateFormat.getDateFormat(context).format(date)} ${DateFormat.getTimeFormat(context).format(date)}"
            } ?: getString(R.string.ankiquest_health_never)
        val details =
            listOf(
                getString(R.string.ankiquest_health_permission, state(permissionGranted)),
                getString(R.string.ankiquest_health_messages, state(AnkiquestNotifier.alertsEnabled(context, false))),
                getString(R.string.ankiquest_health_nudges, state(AnkiquestNotifier.alertsEnabled(context, true))),
                getString(R.string.ankiquest_health_last_sync, lastSync),
            ).joinToString("\n")
        AlertDialog
            .Builder(context)
            .setTitle(R.string.ankiquest_health_title)
            .setMessage(details)
            .setPositiveButton(CommonString.settings) { _, _ ->
                AlertDialog
                    .Builder(context)
                    .setTitle(CommonString.settings)
                    .setItems(
                        arrayOf(
                            getString(R.string.ankiquest_health_permission_settings),
                            getString(R.string.ankiquest_message_alerts_title),
                            getString(R.string.ankiquest_nudge_alerts_title),
                        ),
                    ) { _, choice ->
                        when (choice) {
                            0 ->
                                if (!permissionGranted) {
                                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    openAppSettingsScreen()
                                }
                            1 -> openAlertSettings(nudge = false)
                            2 -> openAlertSettings(nudge = true)
                        }
                    }.setNegativeButton(android.R.string.cancel, null)
                    .show()
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Lets settings refreshed together share one in-flight [read] instead of each asking the server. */
    private fun <T> sharedRead(read: suspend () -> T): suspend () -> T {
        var running: Pair<HomeAccount?, Deferred<T>>? = null
        return {
            val account = signedIn()
            val shared =
                running?.takeIf { it.first == account && it.second.isActive }?.second
                    ?: lifecycleScope.async { read() }.also { running = account to it }
            shared.await()
        }
    }

    /** Server switches are refreshed for the current account and change only after the server confirms. */
    private fun bindServerToggle(
        key: Int,
        read: suspend () -> Boolean?,
        save: suspend (Boolean) -> Boolean,
        notify: Boolean = false,
    ) {
        val preference = requirePreference<SwitchPreferenceCompat>(key)
        val summary = preference.summary
        var generation = 0
        var saving = false
        var refreshPending = false
        preference.isPersistent = false
        preference.isEnabled = false
        val refresh = refresh@{
            val request = ++generation
            preference.isEnabled = false
            preference.summary = getString(R.string.ankiquest_check_running)
            // Returning to settings during a write must read the state after that write completes.
            if (saving) {
                refreshPending = true
                return@refresh
            }
            val account = HomeAccount.current()
            lifecycleScope.launch {
                try {
                    val enabled = read()
                    if (request != generation || account != HomeAccount.current() || !isAdded) return@launch
                    preference.isVisible = enabled != null
                    preference.isChecked = enabled == true
                    preference.isEnabled = enabled != null
                    preference.summary = summary
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (request != generation || account != HomeAccount.current() || !isAdded) return@launch
                    preference.summary = getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName)
                }
            }
        }
        refreshServerSettings.add { refresh() }
        preference.setOnPreferenceChangeListener { _, value ->
            val wanted = value == true
            val request = ++generation
            val account = HomeAccount.current()
            preference.isEnabled = false
            saving = true
            lifecycleScope.launch {
                try {
                    if (account != HomeAccount.current()) return@launch
                    val enabled = save(wanted)
                    if (request != generation || account != HomeAccount.current() || !isAdded) return@launch
                    preference.isChecked = enabled
                    preference.isEnabled = true
                    if (wanted && enabled && notify) {
                        askForNotifications()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (request != generation || account != HomeAccount.current() || !isAdded) return@launch
                    AlertDialog
                        .Builder(requireContext())
                        .setTitle(preference.title)
                        .setMessage(getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    refresh()
                } finally {
                    saving = false
                    if (refreshPending && isAdded) {
                        refreshPending = false
                        refresh()
                    }
                }
            }
            false
        }
    }

    /** Shows the account, then reads every server setting again for it; without an account there are none to read. */
    private fun refreshAll() {
        showAccount()
        showHealth()
        if (signedIn() != null) refreshServerSettings.forEach { it() }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences,
        key: String?,
    ) {
        super.onSharedPreferenceChanged(sharedPreferences, key)

        // A settings sync can change a switch shown here while the screen is open.
        if (key != null && AnkiquestSettingsSync.Setting.entries.any { it.pref == key }) {
            findPreference<SwitchPreferenceCompat>(key)?.let { it.isChecked = sharedPreferences.getBoolean(key, it.isChecked) }
        }
        if (key in AnkiquestPreferences.IDENTITY) {
            pictureAccount = null
            pictureEditor?.dismiss()
            pictureEditor = null
            refreshAll()
        }
    }

    private fun bindAction(
        key: Int,
        action: suspend (HomeAccount?) -> String?,
    ) {
        val preference = requirePreference<Preference>(key)
        val idleSummary = preference.summary
        preference.setOnPreferenceClickListener {
            if (running) return@setOnPreferenceClickListener true
            running = true
            preference.summary = getString(R.string.ankiquest_check_running)
            val context = requireContext()
            val account = HomeAccount.current()
            lifecycleScope.launch {
                val message =
                    try {
                        action(account)
                    } finally {
                        running = false
                        preference.summary = idleSummary
                    }
                if (message == null) return@launch
                AlertDialog
                    .Builder(context)
                    .setTitle(preference.title)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            true
        }
    }

    private fun showDeckNotifications(
        account: HomeAccount,
        owner: AnkiquestDialogOwner,
        settings: JSONObject,
    ) {
        val context = requireContext()
        val rows = settings.getJSONArray("decks")
        if (rows.length() == 0) {
            val empty =
                AlertDialog
                    .Builder(context)
                    .setMessage(R.string.ankiquest_deck_notifications_empty)
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
            owner.show(empty)
            return
        }
        val tree = AnkiquestDeckTree((0 until rows.length()).map { rows.getJSONObject(it) })
        val list = RecyclerView(context)
        list.layoutManager = LinearLayoutManager(context)
        val adapter =
            AnkiquestDeckAdapter(
                tree,
                BooleanArray(tree.size) { tree.rows[it].deck.getBoolean("enabled") },
            ) {}
        list.adapter = adapter
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(R.string.ankiquest_deck_notifications_title)
                .setView(list)
                .setPositiveButton(R.string.ankiquest_deck_notifications_next, null)
                .setNeutralButton(R.string.ankiquest_deck_notifications_select_all, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                adapter.setAll(adapter.anyUnchecked())
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!owner.take(dialog)) {
                    return@setOnClickListener
                }
                val shared = tree.rows.filterIndexed { index, _ -> adapter.checked[index] }.map { it.deck }
                val unshared = tree.rows.filterIndexed { index, _ -> !adapter.checked[index] }.map { it.deck }
                chooseRecipients(account, owner, settings, shared, unshared)
            }
        }
        owner.show(dialog)
    }

    /** Asks once who should hear about every newly shared deck. */
    private fun chooseRecipients(
        account: HomeAccount,
        owner: AnkiquestDialogOwner,
        settings: JSONObject,
        shared: List<JSONObject>,
        unshared: List<JSONObject>,
    ) {
        val context = requireContext()
        val ids = { decks: List<JSONObject> -> decks.map { it.getString("id") } }
        val previous = AnkiquestDeckSharing.snapshot(shared + unshared)
        if (shared.isEmpty()) {
            saveDeckSharing(account, owner, emptyList(), ids(unshared), emptyList(), previous)
            return
        }
        val rows = settings.getJSONArray("recipients")
        val people = (0 until rows.length()).map { rows.getJSONObject(it) }
        if (people.isEmpty()) {
            val empty =
                AlertDialog
                    .Builder(context)
                    .setMessage(R.string.ankiquest_deck_notifications_no_people)
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
            owner.show(empty)
            return
        }
        val chosen =
            shared
                .flatMap { deck ->
                    deck.getJSONArray("recipients").let { list -> (0 until list.length()).map { list.getString(it) } }
                }.toSet()
        val checked = people.map { it.getString("user") in chosen }.toBooleanArray()
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(R.string.ankiquest_deck_notifications_people_title)
                .setMultiChoiceItems(
                    people.map { "${it.getString("display")} (${it.getString("user")})" }.toTypedArray(),
                    checked,
                ) { _, index, value -> checked[index] = value }
                .setPositiveButton(R.string.ankiquest_deck_notifications_save, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!owner.isCurrent()) {
                    owner.close()
                    return@setOnClickListener
                }
                val recipients = people.filterIndexed { index, _ -> checked[index] }.map { it.getString("user") }
                if (recipients.isEmpty()) {
                    val validation =
                        AlertDialog
                            .Builder(context)
                            .setMessage(R.string.ankiquest_deck_notifications_choose_people)
                            .setPositiveButton(android.R.string.ok, null)
                            .create()
                    owner.explain(validation)
                    return@setOnClickListener
                }
                if (!owner.take(dialog)) {
                    return@setOnClickListener
                }
                saveDeckSharing(account, owner, ids(shared), ids(unshared), recipients, previous)
            }
        }
        owner.show(dialog)
    }

    private fun saveDeckSharing(
        account: HomeAccount,
        owner: AnkiquestDialogOwner,
        shared: List<String>,
        unshared: List<String>,
        recipients: List<String>,
        previous: List<AnkiquestDeckSharing.Setting>,
    ) {
        val activity = requireActivity() as AnkiActivity
        val undo = deckUndo ?: AnkiquestUndo(activity).also { deckUndo = it }
        val message = resources.getQuantityString(R.plurals.ankiquest_deck_notifications_saved, shared.size, shared.size)
        undo.apply(
            account,
            message,
            perform = { done ->
                deckWrite(owner, done) { Ankiquest.saveDeckNotificationSettings(shared, unshared, recipients, account) }
            },
            inverse = {
                val restoreOwner = AnkiquestDialogOwner(activity, account, viewLifecycleOwner.lifecycle)
                deckWrite(restoreOwner, { view?.showSnackbar(getString(R.string.ankiquest_deck_sharing_restored)) }) {
                    AnkiquestDeckSharing.restore(account, previous)
                }
            },
        )
    }

    /** Keep success, failure and Undo with the same foreground visit as the picker. */
    private fun deckWrite(
        owner: AnkiquestDialogOwner,
        saved: () -> Unit,
        write: suspend () -> Unit,
    ) {
        val context = requireContext()
        lifecycleScope.launch {
            try {
                write()
                if (owner.isCurrent()) {
                    saved()
                }
                owner.close()
            } catch (e: CancellationException) {
                owner.close()
                throw e
            } catch (e: Exception) {
                if (!owner.isCurrent()) {
                    owner.close()
                    return@launch
                }
                val failed =
                    AlertDialog
                        .Builder(context)
                        .setMessage(getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName))
                        .setPositiveButton(android.R.string.ok, null)
                        .create()
                owner.show(failed)
            }
        }
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted =
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
        // Deliver pending messages promptly after returning from Android alert settings.
        AnkiquestPoll.refreshNow(requireContext())
    }

    override fun onDestroyView() {
        deckUndo?.clear()
        deckUndo = null
        pictureEditor?.dismiss()
        pictureEditor = null
        super.onDestroyView()
    }

    override fun onStop() {
        deckUndo?.clear()
        super.onStop()
    }

    companion object {
        private const val EXTRA_SIGN_IN = "ankiquest.sign_in"

        /** How long the server address must stay the same before its providers are asked for. */
        private const val PROVIDER_LOOKUP_DELAY_MS = 500L

        private val DONATION_SWITCHES =
            mapOf(
                AnkiDroidR.string.ankiquest_donation_key to Recipient.SERVER,
                AnkiDroidR.string.ankiquest_donation_campaign_key to Recipient.CAMPAIGN,
            )

        /** Any file: a release zip or a `.bin`; the lock file decides what is kept. */
        private const val ANY_FILE = "*/*"
        private const val NO_STREAM = "the provider returned no stream"

        /** This screen with the sign-in dialog open. */
        fun signInIntent(context: Context): Intent =
            PreferencesActivity.getIntent(context, AnkiquestSettingsFragment::class).putExtra(EXTRA_SIGN_IN, true)
    }
}
