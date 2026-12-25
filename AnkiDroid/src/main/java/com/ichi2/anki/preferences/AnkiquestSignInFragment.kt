// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.preferences

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CommonString
import com.ichi2.anki.ankiquest.Ankiquest
import com.ichi2.anki.ankiquest.AnkiquestAccount
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings.Device
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings.Methods
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings.Purpose
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings.SignIn
import com.ichi2.anki.ankiquest.AnkiquestAccountSettings.Summary
import com.ichi2.anki.ankiquest.AnkiquestCapabilities
import com.ichi2.anki.ankiquest.AnkiquestHosts
import com.ichi2.anki.ankiquest.AnkiquestHttpException
import com.ichi2.anki.ankiquest.AnkiquestPasswordPrompt
import com.ichi2.anki.ankiquest.AnkiquestPoll
import com.ichi2.anki.ankiquest.AnkiquestPreferences
import com.ichi2.anki.ankiquest.AnkiquestReportDialog
import com.ichi2.anki.ankiquest.AnkiquestReports
import com.ichi2.anki.ankiquest.AnkiquestServerUpdate
import com.ichi2.anki.ankiquest.AnkiquestSessions
import com.ichi2.anki.ankiquest.HomeAccount
import com.ichi2.anki.ankiquest.HomeAccountChanged
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.launchCatchingTask
import com.ichi2.anki.servicelayer.DebugInfoService
import com.ichi2.anki.snackbar.showSnackbar
import com.ichi2.preferences.VersatileTextPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.Date
import com.ichi2.anki.R as AnkiDroidR

/**
 * The player's password, linked Google/GitHub sign-ins, signed-in devices, data download and account
 * deletion, all read from and saved to the server. A provider is linked, or signed in with again, in
 * the browser, since the provider's own page has to be shown; everything else stays in the app.
 */
class AnkiquestSignInFragment : SettingsFragment() {
    override val preferenceResource = AnkiDroidR.xml.preferences_ankiquest_sign_in
    override val analyticsScreenNameConstant = "prefs.ankiquest.signin"

    private var methods: Methods? = null
    private var devices: List<Device>? = null

    private var canRename = false
    private var displayName: String? = null
    private var nameEditor: AlertDialog? = null
    private var reports: AnkiquestReportDialog? = null
    private var status: String? = null
    private var generation = 0
    private var busy = false

    /** What to carry on with once the player has signed in again in the browser. Memory only. */
    @VisibleForTesting
    internal var afterReauth: (() -> Unit)? = null

    private var exporting: HomeAccount? = null
    private val exportFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val account = exporting
            exporting = null
            if (uri != null && account != null) saveExport(account, uri)
        }

    override fun initSubscreen() {
        requirePreference<Preference>(R.string.ankiquest_account_status_key).setOnPreferenceClickListener {
            refresh()
            true
        }
        requirePreference<Preference>(R.string.aq_reports_key).setOnPreferenceClickListener {
            val account = current() ?: return@setOnPreferenceClickListener true
            val host = activity as? AppCompatActivity ?: return@setOnPreferenceClickListener true
            reports?.close()
            reports = AnkiquestReportDialog(host, account).also { it.show() }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_change_username_key).setOnPreferenceClickListener {
            if (canRename) startRename()
            true
        }
        requirePreference<Preference>(R.string.ankiquest_display_name_key).setOnPreferenceClickListener {
            val account = current() ?: return@setOnPreferenceClickListener true
            displayName?.let { editName(account, it) }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_password_key).setOnPreferenceClickListener {
            methods?.let(::startPassword)
            true
        }
        requirePreference<Preference>(R.string.ankiquest_two_factor_key).setOnPreferenceClickListener {
            current()?.takeUnless { AnkiquestServerUpdate.refuse(requireContext(), it) }?.let(::openTwoFactor)
            true
        }
        requirePreference<Preference>(R.string.ankiquest_sign_out_others_key).setOnPreferenceClickListener {
            confirm(getString(R.string.ankiquest_sign_out_others_confirm), getString(R.string.ankiquest_device_sign_out)) {
                act { account ->
                    devices = AnkiquestAccountSettings.signOutOthers(account)
                    showSnackbar(R.string.ankiquest_signed_out_others)
                }
            }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_export_key).setOnPreferenceClickListener {
            val account = signedIn() ?: return@setOnPreferenceClickListener true
            exporting = account
            try {
                exportFile.launch("ankiquest-${account.user}.json")
            } catch (e: ActivityNotFoundException) {
                exporting = null
                alert(failure(e))
            }
            true
        }
        requirePreference<Preference>(R.string.ankiquest_delete_account_key).setOnPreferenceClickListener {
            startDeletion()
            true
        }
        bindUploadAll()
        bindConnection()
        render()
    }

    /**
     * Sends the whole review history again, in batches the server accepts, for reviews it lacks. The
     * server keeps one copy of each, so nothing is counted twice. Progress shows in the summary.
     */
    private fun bindUploadAll() {
        val upload = requirePreference<Preference>(R.string.ankiquest_upload_all_key)
        val idle = upload.summary
        upload.setOnPreferenceClickListener {
            if (signedIn() == null) return@setOnPreferenceClickListener true
            if (Ankiquest.uploadingAll()) {
                alert(getString(R.string.ankiquest_upload_all_busy))
                return@setOnPreferenceClickListener true
            }
            upload.isEnabled = false
            upload.setSummary(R.string.ankiquest_check_running)
            val context = requireContext()
            lifecycleScope.launch {
                val message =
                    try {
                        Ankiquest.runFromSettings(context, uploadAll = true) { sent, total ->
                            lifecycleScope.launch {
                                if (!upload.isEnabled) upload.summary = getString(R.string.ankiquest_upload_all_progress, sent, total)
                            }
                        }
                    } finally {
                        upload.isEnabled = true
                        upload.summary = idle
                    }
                if (isAdded) alert(message)
            }
            true
        }
    }

    /** The server, player and token behind the account, for servers set up by hand; signing in fills them in. */
    private fun bindConnection() {
        val url = requirePreference<VersatileTextPreference>(R.string.ankiquest_url_key)
        url.continuousValidator =
            VersatileTextPreference.Validator { value ->
                if (value.isNotEmpty()) value.toHttpUrl()
            }
        val plain = EditTextPreference.SimpleSummaryProvider.getInstance()
        url.summaryProvider =
            Preference.SummaryProvider<EditTextPreference> { preference ->
                val summary = plain.provideSummary(preference)
                val typed = preference.text.orEmpty()
                if (AnkiquestHosts.insecure(typed)) "$summary\n${getString(R.string.ankiquest_check_insecure, typed.trim())}" else summary
            }
        url.setOnPreferenceChangeListener { _, value -> saveSignIn { AnkiquestSessions.rebind(it, url = value as String) } }
        requirePreference<Preference>(R.string.ankiquest_user_key).setOnPreferenceChangeListener { _, value ->
            saveSignIn { AnkiquestSessions.rebind(it, player = value as String) }
        }
        // The token is never shown again or kept with the other settings, so an empty field means no change.
        requirePreference<Preference>(R.string.ankiquest_token_key).setOnPreferenceChangeListener { _, value ->
            (value as String).takeIf { it.isNotBlank() }?.let { token -> saveSignIn { AnkiquestSessions.enter(it, token) } }
            false
        }
        requirePreference<Preference>(AnkiDroidR.string.ankiquest_debug_info_key).setOnPreferenceClickListener {
            launchCatchingTask { DebugInfoService.copyReport(requireContext()) }
            true
        }
        val test = requirePreference<Preference>(R.string.ankiquest_test_key)
        val idle = test.summary
        test.setOnPreferenceClickListener {
            if (!test.isEnabled) return@setOnPreferenceClickListener true
            test.isEnabled = false
            test.setSummary(R.string.ankiquest_check_running)
            val context = requireContext()
            lifecycleScope.launch {
                val message =
                    try {
                        Ankiquest.runFromSettings(context, uploadAll = false)
                    } finally {
                        test.isEnabled = true
                        test.summary = idle
                    }
                if (isAdded) alert(message)
            }
            true
        }
    }

    /** Runs [save]; answers whether it worked and says so when it did not. */
    private fun saveSignIn(save: (SharedPreferences) -> Unit): Boolean =
        try {
            save(AnkiDroidApp.sharedPrefs())
            true
        } catch (e: IOException) {
            alert(failure(e))
            false
        }

    override fun onDestroyView() {
        reports?.close()
        reports = null
        nameEditor?.dismiss()
        nameEditor = null
        super.onDestroyView()
    }

    override fun onStart() {
        super.onStart()
        refresh()
        val then = afterReauth ?: return
        afterReauth = null
        val account = current() ?: return
        lifecycleScope.launch {
            val confirmed =
                try {
                    val until = AnkiquestAccountSettings.summary(account).confirmedUntil
                    until != null && until > TimeManager.time.intTimeMS()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isAdded) alert(failure(e))
                    return@launch
                }
            if (!isAdded || current()?.scope != account.scope) return@launch
            if (confirmed) then() else alert(getString(R.string.ankiquest_reauth_pending))
        }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences,
        key: String?,
    ) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        if (key in AnkiquestPreferences.IDENTITY) {
            afterReauth = null
            reports?.close()
            reports = null
            nameEditor?.dismiss()
            refresh()
        }
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean =
        // Device ids and provider rows are not settings; keep them out of analytics.
        if (preference.key?.startsWith(DYNAMIC_PREFIX) == true) false else super.onPreferenceTreeClick(preference)

    private fun current(): HomeAccount? = HomeAccount.current()?.takeIf { it.token.isNotEmpty() }

    /** The signed-in account, or null after saying that there is none. */
    private fun signedIn(): HomeAccount? = current() ?: null.also { alert(getString(R.string.ankiquest_account_configure)) }

    private fun refresh() {
        val request = ++generation
        val account = current()
        methods = null
        devices = null
        displayName = null
        canRename = false
        if (account == null) {
            status = getString(R.string.ankiquest_account_configure)
            render()
            return
        }
        status = getString(R.string.ankiquest_check_running)
        render()
        lifecycleScope.launch {
            try {
                val (loaded, signedIn) =
                    coroutineScope {
                        val methods = async { AnkiquestAccountSettings.methods(account) }
                        val devices = async { AnkiquestAccountSettings.devices(account) }
                        methods.await() to devices.await()
                    }
                val offered = AnkiquestCapabilities.current(account)
                if (request != generation || !isAdded || current()?.scope != account.scope) return@launch
                methods = loaded
                devices = signedIn
                canRename = loaded.account && AnkiquestAccountSettings.USERNAME_CHANGE in offered
                status = null
                if (loaded.account && AnkiquestAccountSettings.DISPLAY_NAME in offered) {
                    render()
                    val summary = AnkiquestAccountSettings.summary(account)
                    if (request != generation || !isAdded || current()?.scope != account.scope) return@launch
                    displayName = summary.display
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request != generation || !isAdded || current()?.scope != account.scope) return@launch
                status = getString(R.string.ankiquest_account_failed, failure(e))
            }
            render()
        }
    }

    /**
     * Runs [action] for the signed-in account, one at a time. When the server wants a fresh provider
     * sign-in first, asks for one and then runs [retry].
     */
    private fun act(
        retry: (() -> Unit)? = null,
        action: suspend (HomeAccount) -> Unit,
    ) {
        if (busy) return
        val account = signedIn() ?: return
        busy = true
        render()
        lifecycleScope.launch {
            try {
                action(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isAdded) return@launch
                if (e is AnkiquestHttpException && e.reauth && retry != null) reauthenticate(account, retry) else alert(failure(e))
            } finally {
                busy = false
                if (isAdded) render()
            }
        }
    }

    private fun render() {
        if (!isAdded) return
        val methods = methods
        val devices = devices
        requirePreference<Preference>(R.string.ankiquest_account_status_key).apply {
            isVisible = status != null
            summary = status
        }
        // Only a signed-in account stores reviews on the server.
        requirePreference<Preference>(R.string.ankiquest_upload_all_key).isVisible = current() != null
        requirePreference<Preference>(R.string.ankiquest_change_username_key).apply {
            isVisible = canRename
            isEnabled = !busy
            summary = current()?.user
        }
        requirePreference<Preference>(R.string.ankiquest_display_name_key).apply {
            isVisible = displayName != null
            isEnabled = !busy
            summary = displayName
        }
        requirePreference<Preference>(R.string.ankiquest_password_key).apply {
            // A player from the server configuration has no account until their first password.
            isVisible = methods?.account == true || methods?.signIn == SignIn.TOKEN_ONLY
            isEnabled = !busy
            if (methods != null) {
                setTitle(if (methods.password) R.string.ankiquest_password_title else R.string.ankiquest_password_set_title)
                summary = passwordSummary(methods)
            }
        }
        requirePreference<Preference>(R.string.ankiquest_two_factor_key).isVisible = methods?.account == true
        requirePreference<PreferenceCategory>(R.string.ankiquest_providers_key).apply {
            removeAll()
            methods?.providers.orEmpty().forEach { provider ->
                addPreference(
                    Preference(requireContext()).apply {
                        key = "$DYNAMIC_PREFIX${provider.key}"
                        title = provider.name
                        summary =
                            getString(if (provider.linked) R.string.ankiquest_provider_linked else R.string.ankiquest_provider_unlinked)
                        isPersistent = false
                        isEnabled = !busy
                        setOnPreferenceClickListener {
                            if (provider.linked) unlink(provider) else link(provider.key)
                            true
                        }
                    },
                )
            }
            isVisible = preferenceCount > 0
        }
        requirePreference<PreferenceCategory>(R.string.ankiquest_devices_key).apply {
            val others = requirePreference<Preference>(R.string.ankiquest_sign_out_others_key)
            for (index in preferenceCount - 1 downTo 0) {
                val row = getPreference(index)
                if (row !== others) removePreference(row)
            }
            devices.orEmpty().forEachIndexed { index, device ->
                addPreference(
                    Preference(requireContext()).apply {
                        key = "${DYNAMIC_PREFIX}device:${device.id}"
                        order = index
                        title = describe(device)
                        summary = signedInAt(device)
                        isPersistent = false
                        isSelectable = !device.current
                        isEnabled = !busy || device.current
                        setOnPreferenceClickListener {
                            confirm(
                                getString(R.string.ankiquest_device_sign_out_confirm, describe(device)),
                                getString(R.string.ankiquest_device_sign_out),
                            ) {
                                act { account ->
                                    this@AnkiquestSignInFragment.devices =
                                        AnkiquestAccountSettings.signOutDevice(account, device.id)
                                }
                            }
                            true
                        }
                    },
                )
            }
            others.order = devices.orEmpty().size
            others.isEnabled = !busy && devices.orEmpty().any { !it.current }
            isVisible = devices != null
        }
        requirePreference<Preference>(R.string.aq_reports_key).apply {
            isVisible = current()?.let(AnkiquestReports::available) == true
            isEnabled = !busy
        }
        requirePreference<Preference>(R.string.ankiquest_export_key).isEnabled = !busy
        requirePreference<Preference>(R.string.ankiquest_delete_account_key).apply {
            isVisible = methods?.account != false
            isEnabled = !busy
        }
    }

    /**
     * What it takes to set a password: the current one, this device's token when it is the only way in,
     * signing in again with a linked provider, or, from servers that do not say `sign_in`, the server
     * operator.
     */
    private fun passwordSummary(methods: Methods): String {
        val linked = methods.linked
        return when {
            methods.password -> getString(R.string.ankiquest_password_change)
            methods.signIn == SignIn.TOKEN_ONLY -> getString(R.string.ankiquest_password_prompt_body)
            linked.size == 1 -> getString(R.string.ankiquest_password_set_with, linked.single().name)
            linked.isNotEmpty() -> getString(R.string.ankiquest_password_set)
            else -> getString(R.string.ankiquest_password_operator)
        }
    }

    private fun describe(device: Device): String {
        val name =
            when {
                device.kind == "web" -> getString(R.string.ankiquest_device_website)
                else -> device.name ?: getString(R.string.ankiquest_device_app)
            }
        return if (device.current) getString(R.string.ankiquest_device_this, name) else name
    }

    private fun signedInAt(device: Device): String {
        val date = { at: Long -> DateFormat.getDateFormat(requireContext()).format(Date(at)) }
        val lastUsed = device.lastUsedAt ?: return getString(R.string.ankiquest_device_signed_in, date(device.createdAt))
        return getString(R.string.ankiquest_device_used, date(device.createdAt), date(lastUsed))
    }

    private fun unlink(provider: AnkiquestAccountSettings.Provider) {
        confirm(getString(R.string.ankiquest_provider_unlink_confirm, provider.name), getString(R.string.ankiquest_provider_unlink)) {
            act { account -> methods = AnkiquestAccountSettings.unlink(account, provider.key) }
        }
    }

    private fun link(provider: String) {
        act(retry = { link(provider) }) { account -> openBrowser(account, provider, Purpose.LINK) }
    }

    /**
     * Has the player sign in with a provider they linked again, then carries on with [then]. Without
     * one the server offers, says who can help: an account that never linked one is not told it lost it.
     * Nothing happens once another account than [account] is signed in, as that player asked for nothing.
     */
    private fun reauthenticate(
        account: HomeAccount,
        then: () -> Unit,
    ) {
        if (current()?.scope != account.scope) {
            return
        }
        val linked = methods?.linked.orEmpty()
        if (linked.isEmpty()) {
            alert(
                getString(
                    if (methods?.linkedUnavailable == true) R.string.ankiquest_reauth_none else R.string.ankiquest_password_operator,
                ),
            )
            return
        }
        if (linked.size == 1) {
            lifecycleScope.launch {
                // A password or deletion request may still own act's busy slot until it returns.
                yield()
                if (isResumed) {
                    signInAgain(account, linked.single().key, then)
                }
            }
            return
        }
        AlertDialog
            .Builder(requireContext())
            .setTitle(R.string.ankiquest_reauth_title)
            .setItems(linked.map { getString(R.string.ankiquest_reauth_with, it.name) }.toTypedArray()) { _, index ->
                signInAgain(account, linked[index].key, then)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Opens [account]'s fresh sign-in with [provider], then carries on with [then]; nothing once another account is signed in. */
    private fun signInAgain(
        account: HomeAccount,
        provider: String,
        then: () -> Unit,
    ) {
        if (current()?.scope != account.scope) {
            return
        }
        act {
            if (openBrowser(account, provider, Purpose.REAUTH)) {
                afterReauth = then
            }
        }
    }

    /** Two-factor authentication is set up on the website, in its own Settings card. */
    private fun openTwoFactor(account: HomeAccount) {
        val url = (account.server.trimEnd('/') + AnkiquestAccount.TWO_FACTOR_PAGE).toUri()
        try {
            CustomTabsIntent.Builder().build().launchUrl(requireContext(), url)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, url))
        }
    }

    /**
     * Opens the server's sign-in with [provider] in the browser. False when its server is outdated,
     * or when the fragment or the signed-in account changed while the address loaded: the address
     * belongs to the account that asked for it.
     */
    private suspend fun openBrowser(
        account: HomeAccount,
        provider: String,
        purpose: Purpose,
    ): Boolean {
        if (AnkiquestServerUpdate.refuse(requireContext(), account)) {
            return false
        }
        val url = AnkiquestAccountSettings.browser(account, provider, purpose).toUri()
        if (!isAdded || current()?.scope != account.scope) {
            return false
        }
        try {
            CustomTabsIntent.Builder().build().launchUrl(requireContext(), url)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, url))
        }
        showThemedToast(requireContext(), getString(R.string.ankiquest_browser_opened), shortLength = false)
        return true
    }

    private fun startRename() {
        act { account ->
            val summary = AnkiquestAccountSettings.summary(account)
            if (!isAdded || current()?.scope != account.scope) return@act
            if (!summary.password && (summary.confirmedUntil ?: 0) <= TimeManager.time.intTimeMS()) {
                reauthenticate(account, ::startRename)
            } else {
                editName(account, account.user, summary)
            }
        }
    }

    private fun editName(
        account: HomeAccount,
        original: String,
        rename: Summary? = null,
    ) {
        val context = requireContext()
        val title = if (rename != null) R.string.ankiquest_change_username_title else R.string.ankiquest_display_name_title
        val field =
            EditText(context).apply {
                setSingleLine()
                setText(original)
                selectAll()
                setHint(title)
            }
        val hint =
            TextView(context).apply {
                setText(if (rename != null) R.string.ankiquest_change_username_hint else R.string.ankiquest_display_name_hint)
            }
        val password =
            if (rename?.password == true) {
                EditText(context).apply {
                    setHint(R.string.ankiquest_password_title)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            } else {
                null
            }
        val message = TextView(context)
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(title)
                .setView(column(*listOfNotNull(field, hint, password, message).toTypedArray()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(CommonString.save, null)
                .show()
        nameEditor = dialog
        dialog.setOnDismissListener { if (nameEditor === dialog) nameEditor = null }
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val typed = field.text.toString().trim()
            val value = if (rename == null) typed else typed.lowercase()
            val secret = password?.text?.toString()
            if (password != null && password.text.isEmpty()) {
                password.requestFocus()
                return@setOnClickListener
            }
            if (current()?.scope != account.scope || value == original) {
                dialog.dismiss()
                return@setOnClickListener
            }
            if (rename == null && (value.codePointCount(0, value.length) > MAX_DISPLAY_NAME || value.any(Char::isISOControl))) {
                message.setText(R.string.ankiquest_display_name_invalid)
                return@setOnClickListener
            }
            save.isEnabled = false
            field.isEnabled = false
            message.setText(R.string.ankiquest_check_running)
            busy = true
            render()
            lifecycleScope.launch {
                try {
                    password?.text?.clear()
                    if (rename == null) {
                        val confirmed = AnkiquestAccountSettings.setDisplayName(account, value)
                        if (!isAdded || current()?.scope != account.scope) return@launch
                        displayName = confirmed
                    } else {
                        val confirmed = AnkiquestAccountSettings.setUsername(account, value, secret)
                        if (!AnkiquestAccountSettings.adoptUsername(account, confirmed) || !isAdded) return@launch
                    }
                    dialog.dismiss()
                    AnkiquestPoll.refreshNow(requireContext())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isAdded || current()?.scope != account.scope) return@launch
                    if (rename != null && e is AnkiquestHttpException && e.reauth) {
                        dialog.dismiss()
                        reauthenticate(account, ::startRename)
                        return@launch
                    }
                    save.isEnabled = true
                    field.isEnabled = true
                    if (dialog.isShowing) message.text = failure(e) else alert(failure(e))
                } finally {
                    busy = false
                    if (isAdded) render()
                }
            }
        }
    }

    /**
     * Changes the password, or for an account without one, signs in again with a linked provider
     * first when that is not fresh, and then asks for the first one.
     */
    private fun startPassword(methods: Methods) {
        // A token-only player's token is all the proof there is, so the server takes it alone.
        if (methods.password || methods.signIn == SignIn.TOKEN_ONLY) {
            showPassword(methods)
            return
        }
        if (methods.linked.isEmpty()) {
            signedIn()?.let { reauthenticate(it) { } }
            return
        }
        act { account ->
            val until = AnkiquestAccountSettings.summary(account).confirmedUntil
            if (until != null && until > TimeManager.time.intTimeMS()) {
                showPassword(methods)
            } else {
                reauthenticate(account) { showPassword(methods) }
            }
        }
    }

    /**
     * Changes the password with the current one, or sets a first one: the new password twice, since
     * there is no other to fall back on when it was mistyped.
     */
    private fun showPassword(methods: Methods) {
        val context = requireContext()

        fun field(hint: Int) =
            EditText(context).apply {
                setHint(hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        val current = field(R.string.ankiquest_password_current)
        val password = field(R.string.ankiquest_password_new)
        val repeat = field(R.string.ankiquest_password_repeat)
        val others = CheckBox(context).apply { setText(R.string.ankiquest_password_sign_out_others) }
        val message = TextView(context)
        val fields = if (methods.password) arrayOf(current, password) else arrayOf(password, repeat)
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(if (methods.password) R.string.ankiquest_password_title else R.string.ankiquest_password_set_title)
                .setView(column(*fields, others, message))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(CommonString.save, null)
                .show()
        val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        submit.setOnClickListener {
            val typed = password.text.toString()
            val problem = AnkiquestPasswordPrompt.problem(typed, repeat.text.toString().takeIf { !methods.password })
            if (problem != null) {
                message.setText(problem)
                return@setOnClickListener
            }
            val account = signedIn() ?: return@setOnClickListener
            val old = current.text.toString().takeIf { methods.password }
            val signOutOthers = others.isChecked
            val save: suspend (HomeAccount) -> Unit = {
                this.methods = AnkiquestAccountSettings.setPassword(it, old, typed, signOutOthers)
                if (signOutOthers) devices = AnkiquestAccountSettings.devices(it)
                showSnackbar(R.string.ankiquest_password_saved)
            }
            submit.isEnabled = false
            message.setText(R.string.ankiquest_check_running)
            lifecycleScope.launch {
                try {
                    save(account)
                    dialog.dismiss()
                    render()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isAdded) return@launch
                    if (e is AnkiquestHttpException && e.reauth) {
                        dialog.dismiss()
                        reauthenticate(account) { act(action = save) }
                    } else {
                        submit.isEnabled = true
                        message.text = failure(e)
                    }
                }
            }
        }
    }

    private fun startDeletion() {
        act { account ->
            val summary = AnkiquestAccountSettings.summary(account)
            when {
                summary.password -> showDeletion(account, summary)
                (summary.confirmedUntil ?: 0) <= TimeManager.time.intTimeMS() -> reauthenticate(account, ::startDeletion)
                else -> showDeletion(account, summary)
            }
        }
    }

    /** Asks for the password, or for an account without one, for its username, before deleting it. */
    private fun showDeletion(
        account: HomeAccount,
        summary: Summary,
    ) {
        val context = requireContext()
        val typed =
            EditText(context).apply {
                if (summary.password) {
                    setHint(R.string.ankiquest_password_title)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    hint = summary.user
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
            }
        val message = TextView(context)
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle(R.string.ankiquest_delete_title)
                .setMessage(
                    if (summary.password) {
                        getString(R.string.ankiquest_delete_password_message)
                    } else {
                        getString(R.string.ankiquest_delete_username_message, summary.user)
                    },
                ).setView(column(typed, message))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.ankiquest_delete_button, null)
                .show()
        val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        submit.setOnClickListener {
            val text = typed.text.toString()
            if (!summary.password && text.trim() != summary.user) {
                message.text = getString(R.string.ankiquest_delete_type_username, summary.user)
                return@setOnClickListener
            }
            if (summary.password && text.isEmpty()) return@setOnClickListener
            submit.isEnabled = false
            message.setText(R.string.ankiquest_check_running)
            lifecycleScope.launch {
                try {
                    AnkiquestAccountSettings.delete(account, text.takeIf { summary.password })
                    dialog.dismiss()
                    if (isAdded) alert(getString(R.string.ankiquest_delete_done))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isAdded) return@launch
                    if (e is AnkiquestHttpException && e.reauth) {
                        dialog.dismiss()
                        reauthenticate(account, ::startDeletion)
                    } else {
                        submit.isEnabled = true
                        message.text = failure(e)
                    }
                }
            }
        }
    }

    /** Writes [account]'s data download to the document the player chose. */
    @VisibleForTesting
    internal fun saveExport(
        account: HomeAccount,
        uri: Uri,
    ) {
        act { _ ->
            val resolver = requireContext().contentResolver
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("The file could not be opened")
                out.use { AnkiquestAccountSettings.export(account, it) }
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                throw e
            }
            showSnackbar(R.string.ankiquest_export_saved)
        }
    }

    private fun column(vararg views: View): View =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            views.forEach(::addView)
        }

    private fun confirm(
        message: String,
        action: String,
        then: () -> Unit,
    ) {
        AlertDialog
            .Builder(requireContext())
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(action) { _, _ -> then() }
            .show()
    }

    private fun alert(message: String) {
        if (!isAdded) return
        AlertDialog
            .Builder(requireContext())
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** What went wrong, in the server's words when it gave some. */
    private fun failure(e: Exception): String =
        when (e) {
            is AnkiquestHttpException -> e.explanation ?: getString(R.string.ankiquest_check_http, e.code)
            is HomeAccountChanged -> getString(R.string.ankiquest_account_changed)
            is AnkiquestAccountSettings.ForeignAddress -> getString(R.string.ankiquest_browser_foreign)
            else -> getString(R.string.ankiquest_check_failed, e.message ?: e.javaClass.simpleName)
        }

    companion object {
        private const val MAX_DISPLAY_NAME = 40

        @VisibleForTesting
        internal const val DYNAMIC_PREFIX = "ankiquestSignIn:"
    }
}
