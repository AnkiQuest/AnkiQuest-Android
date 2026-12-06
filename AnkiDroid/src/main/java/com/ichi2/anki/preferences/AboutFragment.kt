// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.preferences

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.format.DateFormat
import android.text.method.LinkMovementMethod
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.text.parseAsHtml
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.ichi2.anki.BuildConfig
import com.ichi2.anki.CollectionManager.TR
import com.ichi2.anki.CommonString
import com.ichi2.anki.R
import com.ichi2.anki.ankiquest.AnkiquestChangelogActivity
import com.ichi2.anki.ankiquest.AnkiquestIcon
import com.ichi2.anki.ankiquest.AnkiquestLinks
import com.ichi2.anki.ankiquest.AnkiquestUpdater
import com.ichi2.anki.ankiquest.openAnkiquestLink
import com.ichi2.anki.common.destinations.ChangelogDestination
import com.ichi2.anki.common.destinations.navigate
import com.ichi2.anki.common.utils.android.showThemedToast
import com.ichi2.anki.databinding.FragmentAboutBinding
import com.ichi2.anki.launchCatchingTask
import com.ichi2.anki.scheduling.Fsrs
import com.ichi2.anki.servicelayer.DebugInfoService
import com.ichi2.anki.settings.Prefs
import com.ichi2.anki.ui.internationalization.sentenceCase
import com.ichi2.utils.VersionUtils.pkgVersionName
import com.ichi2.utils.show
import dev.androidbroadcast.vbpd.viewBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.ichi2.anki.ankiquest.ui.R as AnkiquestR
import net.ankiweb.rsdroid.BuildConfig as BackendBuildConfig

class AboutFragment : Fragment(R.layout.fragment_about) {
    @VisibleForTesting
    val binding by viewBinding(FragmentAboutBinding::bind)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        binding.toolbar.setNavigationOnClickListener { requireActivity().onBackPressedDispatcher.onBackPressed() }

        binding.buildDate.text =
            SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "d MMM yyyy"))
                .format(Date(BuildConfig.BUILD_TIME))

        binding.version.text = AnkiquestUpdater.installed() ?: getString(AnkiquestR.string.ankiquest_local_build)
        val entries = resources.getStringArray(AnkiquestR.array.ankiquest_update_channel_entries)
        val values = resources.getStringArray(AnkiquestR.array.ankiquest_update_channel_values)
        val channel = AnkiquestUpdater.channel().name.lowercase()
        val channelLabel = entries.getOrNull(values.indexOf(channel)) ?: channel
        binding.updateChannel.text = getString(R.string.ankiquest_about_channel, channelLabel)
        binding.updateChannel.isVisible = AnkiquestUpdater.source() == AnkiquestUpdater.Source.GITHUB
        binding.ankidroidVersion.text = getString(R.string.ankiquest_about_based_on, pkgVersionName)
        binding.backendVersion.text =
            "(anki " + BackendBuildConfig.ANKI_DESKTOP_VERSION + " / " + BackendBuildConfig.ANKI_COMMIT_HASH.subSequence(0, 8) + ")"
        binding.fsrsVersion.text = Fsrs.displayVersion ?.let { version ->
            "($version)"
        } ?: ""

        // Logo secret
        binding.appLogo.setOnClickListener(DeveloperOptionsSecretClickListener(this))

        // Contributors text: this app, the server and the desktop add-on each have a repository
        val repository = AnkiquestLinks.REPOSITORY
        binding.contributorsDescription.apply {
            text =
                getString(
                    R.string.ankiquest_about_credits,
                    getString(R.string.link_contributors),
                    repository,
                    AnkiquestLinks.SERVER_REPOSITORY,
                    AnkiquestLinks.DESKTOP_REPOSITORY,
                ).parseAsHtml()
            movementMethod = LinkMovementMethod.getInstance()
        }

        // License text, with the credit Anki-tan's CC BY-SA licence asks for
        val gplLicenseLink = getString(R.string.licence_wiki)
        val agplLicenseLink = getString(R.string.link_agpl_wiki)
        val sourceCodeLink = sourceLink(repository)
        val dependencyLicenseLink = getString(R.string.dependency_license_wiki)
        val ankiTan =
            getString(
                R.string.ankiquest_about_anki_tan,
                getString(R.string.ankiquest_link_anki_tan),
                getString(R.string.ankiquest_link_shigeyuki),
                getString(R.string.ankiquest_link_cc_by_sa),
            )
        binding.licenseDescription.apply {
            text =
                (
                    getString(R.string.ankiquest_about_license, gplLicenseLink, agplLicenseLink, sourceCodeLink) + "<br>" +
                        ankiTan + "<br>" +
                        getString(CommonString.other_licenses, dependencyLicenseLink)
                ).parseAsHtml()
            movementMethod = LinkMovementMethod.getInstance()
        }

        // Donate text
        if (BuildConfig.SHOW_DONATE_LINKS) {
            val donateLink = getString(R.string.link_opencollective_donate)
            binding.donateDescription.apply {
                text = getString(CommonString.donate_description, donateLink).parseAsHtml()
                movementMethod = LinkMovementMethod.getInstance()
            }
        } else {
            binding.aboutDonateTitle.isVisible = false
            binding.donateDescription.isVisible = false
        }

        // Rate AnkiQuest and the bug form open in a browser; both changelogs are in the app
        binding.rateAnkiquest.setOnClickListener {
            requireActivity().openAnkiquestLink(AnkiquestLinks.rateUrl(requireContext()))
        }
        binding.ankiquestChangelog.setOnClickListener {
            startActivity(AnkiquestChangelogActivity.intent(requireContext()))
        }
        binding.openChangelog.setOnClickListener {
            navigate(ChangelogDestination)
        }
        binding.reportBug.setOnClickListener {
            requireActivity().openAnkiquestLink(AnkiquestLinks.BUG_FORM)
        }

        binding.copyDebugInfo.text = TR.sentenceCase.copyDebugInfo
        binding.copyDebugInfo.setOnClickListener {
            launchCatchingTask { DebugInfoService.copyReport(requireContext()) }
        }
    }

    override fun onResume() {
        super.onResume()
        val context = requireContext()
        val manager = context.packageManager
        // The launcher icon can change while this screen is in the background.
        val icon =
            if (AnkiquestIcon.available(context)) {
                val component = manager.getLaunchIntentForPackage(context.packageName)?.component
                try {
                    component?.let(manager::getActivityIcon)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                }
            } else {
                null
            }
        if (icon != null) {
            binding.appLogo.setImageDrawable(icon)
        } else {
            binding.appLogo.setImageResource(AnkiquestR.drawable.aki_face)
        }
    }

    private fun sourceLink(repository: String): String {
        val commit = BuildConfig.GIT_COMMIT_HASH
        return if (commit.matches(Regex("[0-9a-f]{7,64}"))) "$repository/tree/$commit" else repository
    }

    /**
     * Click listener which enables developer options on release builds
     * if the user clicks it a minimum number of times
     */
    private class DeveloperOptionsSecretClickListener(
        val fragment: Fragment,
    ) : View.OnClickListener {
        private var clickCount = 0
        private val clickLimit = 6

        override fun onClick(view: View) {
            if (Prefs.isDeveloperOptionsEnabled) {
                return
            }
            if (++clickCount == clickLimit) {
                showEnableDeveloperOptionsDialog(view.context)
            }
        }

        /**
         * Shows a dialog to confirm if developer options should be enabled or not
         */
        fun showEnableDeveloperOptionsDialog(context: Context) {
            AlertDialog.Builder(context).show {
                setTitle(CommonString.dev_options_enabled_pref)
                setIcon(R.drawable.ic_warning)
                setMessage(CommonString.dev_options_warning)
                setPositiveButton(CommonString.dialog_ok) { _, _ -> enableDeveloperOptions(context) }
                setNegativeButton(CommonString.dialog_cancel) { _, _ -> clickCount = 0 }
                setCancelable(false)
            }
        }

        fun enableDeveloperOptions(context: Context) {
            Prefs.isDeveloperOptionsEnabled = true
            fragment.requireActivity().recreate()
            showThemedToast(context, R.string.dev_options_enabled_msg, shortLength = true)
        }
    }
}
