package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.rumi.hermesvoice.core.l10n.AppLanguage
import com.rumi.hermesvoice.core.l10n.L10n
import com.rumi.hermesvoice.core.l10n.L10nCatalog
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.notify.ReplyPreview
import com.rumi.hermesvoice.l10n.appLanguage
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * The Phone's screens and its reply notification in Korean, Japanese and Simplified Chinese, through the real MainActivity and notifier.
 * Every app text drawn has a catalog row and is shown translated; conversation titles and messages stay exactly as written, also when
 * they read like an app text.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class PhoneLanguageRoboTest : PhoneNavRoboBase() {
    private val missing = ConcurrentLinkedQueue<String>()

    @Before fun collectMissing() { L10n.onMissing = { missing += it } }
    @After fun stopCollecting() { L10n.onMissing = null }

    @Config(qualifiers = "ko-rKR-w411dp-h2400dp")
    @Test fun L01_theScreensAreKorean() = screens(AppLanguage.KOREAN)

    @Config(qualifiers = "ja-rJP-w411dp-h2400dp")
    @Test fun L02_theScreensAreJapanese() = screens(AppLanguage.JAPANESE)

    @Config(qualifiers = "zh-rCN-w411dp-h2400dp")
    @Test fun L03_theScreensAreSimplifiedChinese() = screens(AppLanguage.CHINESE_SIMPLIFIED)

    @Config(qualifiers = "ko-rKR-w411dp-h2400dp")
    @Test fun L04_theNotificationIsKorean() = notification(AppLanguage.KOREAN)

    @Config(qualifiers = "ja-rJP-w411dp-h2400dp")
    @Test fun L05_theNotificationIsJapanese() = notification(AppLanguage.JAPANESE)

    @Config(qualifiers = "zh-rCN-w411dp-h2400dp")
    @Test fun L06_theNotificationIsSimplifiedChinese() = notification(AppLanguage.CHINESE_SIMPLIFIED)

    /** Every text and content description on the screen. */
    private fun drawn(node: SemanticsNode = rule.onRoot(useUnmergedTree = true).fetchSemanticsNode(), out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
        node.children.forEach { drawn(it, out) }
        return out
    }

    private fun titleOf(id: String) = drawn(rule.onNodeWithTag("conversation_title_$id", useUnmergedTree = true).fetchSemanticsNode())

    /** [sources] are on the screen translated, and nothing else that has a translation is in English, except the user's own words in [written]. */
    private fun assertTranslated(language: AppLanguage, vararg sources: String, written: Set<String> = emptySet()) {
        for (source in sources) {
            val translated = L10n.text(source, language)
            assertNotEquals("a translation of '$source'", source, translated)
            waitFor("'$source' is shown as '$translated'") { translated in drawn() }
        }
        val english = L10nCatalog.rows.filter { it.of(language) != it.source }.map { it.source }.toSet()
        assertEquals("app texts left in English", emptyList<String>(), drawn().filter { it in english && it !in written }.distinct())
        assertEquals("texts without a row", emptyList<String>(), missing.distinct())
    }

    private fun screens(language: AppLanguage) {
        assertEquals(language, app.resources.configuration.appLanguage())
        val live = titled("Live", "live-notes")
        val settings = titled("Settings", "settings-notes")
        fake.injectRow(live, "user", "Stopped")
        fake.injectRow(live, "assistant", "Cancelled")

        val model = showWith(live, settings)
        assertTranslated(language, "Active", "Archived", "Refresh", "New conversation", "Settings", "Talk", "Routing", written = setOf("Settings"))
        assertEquals("a title is the user's own words", listOf("Live"), titleOf(live))
        assertEquals("also when an app text reads the same", listOf("Settings"), titleOf(settings))

        rule.onNodeWithTag("settings_button").performClick()
        assertTranslated(language, "Hermes dashboard", "Appearance", "Turn on Live mic for late replies", "Spoken replies", "Use headset",
            "Voice routing", "Wake phrase", "Background standby", "Share diagnostics…", "Back")
        rule.onNodeWithTag("back_button").performClick()
        waitFor("the list is back") { exists("conversation_row_$live") }

        openCard(model, live)
        waitFor("the messages are shown as written") { drawn().containsAll(listOf("Stopped", "Cancelled")) }
        assertTranslated(language, "Message", "Attach file", "Send message", written = setOf("Stopped", "Cancelled"))
        rule.onNodeWithTag("back_button").performClick()
        waitFor("the list is back") { exists("conversation_row_$settings") }

        openCard(model, settings)
        assertTranslated(language, "Message", "Attach file", "Send message", written = setOf("Settings"))
        assertTrue("an empty chat keeps its title", "Settings" in drawn())
        rule.onNodeWithTag("back_button").performClick()
        waitFor("the list is back") { exists("conversation_row_reader_routing") }

        rule.onNodeWithTag("conversation_row_reader_routing").performClick()
        waitFor("the empty reader says so") { exists("reader_empty") }
        assertTranslated(language, "Routing", "Back")
        rule.onNodeWithTag("back_button").performClick()

        model.signOut()
        assertTranslated(language, "Sign in to Hermes", "Enter your Hermes dashboard address. Sign-in finishes in the browser and returns here.",
            "Dashboard URL (https, or http to loopback/Tailscale)", "Profile (optional)", "Save", "Sign in")
    }

    private fun notification(language: AppLanguage) {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertEquals(L10n.text(ReplyAlertContent.CHANNEL_NAME, language), manager.getNotificationChannel(ReplyAlertContent.CHANNEL_ID).name.toString())
        assertNotEquals(ReplyAlertContent.CHANNEL_NAME, L10n.text(ReplyAlertContent.CHANNEL_NAME, language))
        val notifier = ReplyAlertNotifier(app)
        fun posted(preview: ReplyPreview?): List<String?> {
            assertTrue(notifier.show(ReplyAlert("turn-1#final", "20260101_120000_workwork"), preview, quiet = false, localOnly = false))
            val extras = manager.activeNotifications.single { it.id == ReplyAlertNotifier.NOTIFICATION_ID }.notification.extras
            return listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT).map { extras.getCharSequence(it)?.toString() }
        }
        val title = L10n.text(ReplyAlertContent.TITLE, language)
        assertEquals(listOf(title, L10n.text(ReplyAlertContent.BODY, language)), posted(null))
        assertEquals("an answer is shown as Hermes wrote it", listOf(title, "Stopped"), posted(ReplyPreview.of("Stopped")))
        val notice = ReplyPreview.notice(ReplyAlertContent.NOTICE_LIMIT_TITLE, ReplyAlertContent.NOTICE_LIMIT_TEXT)!!
        val shown = ReplyPreview.notice(L10n.text(notice.title!!, language), L10n.text(ReplyAlertContent.NOTICE_LIMIT_TEXT, language))!!
        assertNotEquals(notice.summary, shown.summary)
        assertEquals("the app's own notice", listOf(shown.title, shown.summary), posted(notice))
        assertEquals("texts without a row", emptyList<String>(), missing.distinct())
    }
}
