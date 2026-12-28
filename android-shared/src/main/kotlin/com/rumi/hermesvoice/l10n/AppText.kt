package com.rumi.hermesvoice.l10n

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import com.rumi.hermesvoice.core.l10n.AppLanguage
import com.rumi.hermesvoice.core.l10n.L10n

/** The app language of this configuration: the system's, or the one chosen for this app in the system's per-app language setting. */
fun Configuration.appLanguage(): AppLanguage = AppLanguage.of(List(locales.size()) { locales[it].toLanguageTag() })

/** App text ([source] in English) as the screen shows it. Never for a title, message, transcript or other words of the user or Hermes. */
@Composable
fun tr(source: String, vararg args: Any?): String = L10n.text(source, LocalConfiguration.current.appLanguage(), *args)

/** App text for a notification, toast or share sheet. */
fun Context.tr(source: String, vararg args: Any?): String = L10n.text(source, resources.configuration.appLanguage(), *args)
