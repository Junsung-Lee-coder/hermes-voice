package com.rumi.hermesvoice.watch

import android.app.NotificationManager
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.l10n.L10n
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnStage
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderHistory
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * The Watch draws its own texts, and the English lines the Phone sends it, in the language of the Watch. A conversation's title and its
 * messages stay as they were written, also when they read like app text. The production surfaces; synthetic rows, no device.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ko-rKR-w203dp-h203dp-round-340dpi", shadows = [RecordingVibratorShadow::class])
class WatchLanguagesRoboTest {
    private val rule = createComposeRule()
    private val host = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(android.content.ComponentName(app.packageName, androidx.activity.ComponentActivity::class.java.name))
            base.evaluate()
        }
    } }
    @get:Rule val chain: org.junit.rules.RuleChain = org.junit.rules.RuleChain.outerRule(host).around(rule)
    private val missing: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Before fun listen() { L10n.onMissing = { missing += it } }
    @After fun drain() {
        L10n.onMissing = null
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        val companion = Class.forName("androidx.compose.ui.platform.AndroidUiDispatcher").getDeclaredField("Companion").also { it.isAccessible = true }.get(null)
        val context = companion.javaClass.getMethod("getMain").invoke(companion) as kotlin.coroutines.CoroutineContext
        val dispatcher = context[kotlin.coroutines.ContinuationInterceptor]!!
        for (name in listOf("scheduledTrampolineDispatch", "scheduledFrameDispatch")) {
            dispatcher.javaClass.getDeclaredField(name).also { it.isAccessible = true }.setBoolean(dispatcher, false)
        }
    }

    /** What the Watch says in one language. */
    private class Words(val empty: String, val more: String, val unreachable: String, val retry: String, val recording: String, val notSent: String,
                        val live: String, val replies: String)

    private val restarting = VoiceOutcomeText.describe(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, "synthetic").apply { diagCause = DiagCause.GATEWAY_UNAVAILABLE })
    private val call = WatchLiveState(active = true, status = "Watch microphone/speaker · Watch network (direct)")
    private val empty = ReaderHistory("s1", status = LoadStatus.READY)

    private var history by mutableStateOf(empty)
    private var talk by mutableStateOf(WatchTalkState())
    private var owed by mutableStateOf<String?>(null)
    private var live by mutableStateOf<WatchLiveState?>(null)

    private fun assertStatus(text: String) {
        rule.onNodeWithTag("talk_status", useUnmergedTree = true).assertTextEquals(text)
    }
    private fun assertWholeStatus(text: String) {
        assertStatus(text)
        val node = rule.onNodeWithTag("talk_status", useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        rule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts) }
        assertFalse("$text: a line is dropped", layouts.single().hasVisualOverflow)
    }

    private fun everySurfaceSays(words: Words) {
        rule.setContent {
            val screen = LocalConfiguration.current
            MaterialTheme {
                Box(Modifier.requiredSize(screen.screenWidthDp.dp, screen.screenHeightDp.dp)) {
                    ChatSurface("Live", history, remember { FocusRequester() }, {}, {}, {}, { TalkStatusLine(talk, wakeListening = false, failure = owed, live = live) })
                }
            }
        }
        // The chat: the title "Live" and the message "Stopped" are the user's words, the rest is the app's.
        rule.onNodeWithText("Live", useUnmergedTree = true).assertExists()
        rule.onNodeWithText(words.empty, useUnmergedTree = true).assertExists()
        history = empty.copy(messages = listOf(ReaderMessageRow(1, "user", "Stopped", false)))
        rule.onNodeWithText("Live", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Stopped", useUnmergedTree = true).assertExists()
        history = empty.copy(messages = listOf(ReaderMessageRow(2, "assistant", "Stopped", true)))
        rule.onNodeWithText("Stopped ${words.more}", useUnmergedTree = true).assertExists()

        // Each loading error, with Retry.
        for (error in listOf(ReaderError.NOT_CONFIGURED, ReaderError.SIGN_IN_REQUIRED, ReaderError.NOT_OWNED, ReaderError.UNAVAILABLE, ReaderError.TIMEOUT,
            ReaderError.HISTORY_SCAN_LIMIT, ReaderError.INCOMPLETE, ReaderError.OFFLINE)) {
            history = empty.copy(status = LoadStatus.ERROR, error = error)
            rule.onNodeWithText(words.retry).assertHasClickAction()
            rule.onNodeWithText(readerErrorText(error), useUnmergedTree = true).assertDoesNotExist()
        }
        rule.onNodeWithText(words.unreachable, useUnmergedTree = true).assertExists()
        history = empty

        // The status line: the recording, a failure the Phone sent (owed, then on the line), a Live call.
        talk = WatchTalkState(phase = WatchPhase.RECORDING, turnId = "turn-1", line = "Listening…")
        assertWholeStatus(words.recording)
        talk = WatchTalkState(); owed = restarting
        assertWholeStatus(words.notSent)
        owed = null; talk = WatchTalkState(line = restarting)
        assertWholeStatus(words.notSent)
        talk = WatchTalkState(); live = call
        assertStatus(words.live)

        val app = RuntimeEnvironment.getApplication()
        WatchReplyAlertNotifier.createChannel(app)
        assertEquals(words.replies, app.getSystemService(NotificationManager::class.java).getNotificationChannel(ReplyAlertContent.CHANNEL_ID).name.toString())
        assertEquals(emptyList<String>(), missing.toList())
    }

    @Test fun L01_korean() = everySurfaceSays(Words(
        empty = "아직 메시지가 없습니다", more = "(나머지는 휴대폰에서)", unreachable = "휴대폰에 연결할 수 없습니다", retry = "다시 시도",
        recording = "● 녹음 중 · 1초 길게 눌러 전송", notSent = "보내지 못함: Hermes가 재시작 또는 업데이트 중입니다. 몇 분 뒤에 다시 말하세요",
        live = "워치 마이크/스피커 · 워치 네트워크(직접)", replies = "새 답변"))

    @Test @Config(qualifiers = "ja-rJP-w203dp-h203dp-round-340dpi") fun L02_japanese() = everySurfaceSays(Words(
        empty = "メッセージはまだありません", more = "（続きはスマートフォンで）", unreachable = "スマートフォンに接続できません", retry = "再試行",
        recording = "● 録音中 · 1秒長押しで送信", notSent = "未送信：Hermesが再起動中または更新中です。数分後にもう一度話してください",
        live = "ウォッチのマイク/スピーカー · ウォッチのネットワーク（直接）", replies = "新しい返信"))

    @Test @Config(qualifiers = "zh-rCN-w203dp-h203dp-round-340dpi") fun L03_simplifiedChinese() = everySurfaceSays(Words(
        empty = "还没有消息", more = "（其余内容请在手机上查看）", unreachable = "无法连接手机", retry = "重试",
        recording = "● 录音中 · 长按 1 秒发送", notSent = "未发送：Hermes 正在重启或更新。请几分钟后再说一遍",
        live = "手表麦克风/扬声器 · 手表网络（直连）", replies = "新回复"))
}
