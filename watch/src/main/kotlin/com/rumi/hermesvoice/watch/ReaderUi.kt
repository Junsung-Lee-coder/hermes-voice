package com.rumi.hermesvoice.watch

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.HoldToggleTracker
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderHistory
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderScrollPolicy
import com.rumi.hermesvoice.core.watchlink.ReaderSessionsState
import com.rumi.hermesvoice.core.watchlink.RotaryScrollDriver
import com.rumi.hermesvoice.core.watchlink.SwipeDirection
import com.rumi.hermesvoice.core.watchlink.SwipeTracker
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import com.rumi.hermesvoice.l10n.tr
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect

/**
 * Root horizontal-swipe detector. It watches the Final pass, after the lists and buttons had
 * their turn: a gesture a list already scrolled with (consumed movement) or that starts vertical
 * is never a swipe; once horizontal travel dominates past the touch slop it consumes the rest, which
 * cancels list scrolling and button taps for that gesture (see [SwipeTracker]).
 */
fun Modifier.readerSwipe(onSwipe: (SwipeDirection) -> Unit): Modifier = pointerInput(Unit) {
    val minDistance = 48.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
        val tracker = SwipeTracker(viewConfiguration.touchSlop, minDistance)
        var claimed = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            val travel = change.position - down.position
            if (!change.pressed) {
                if (claimed) change.consume()
                tracker.onUp(travel.x, travel.y)?.let(onSwipe)
                break
            }
            claimed = tracker.onMove(travel.x, travel.y, consumedByOther = !claimed && change.isConsumed)
            if (claimed) change.consume()
        }
    }
}

/** Bezel turns, the screen changing or the app leaving it: each one cancels a press that is still being held. */
class HoldInterrupts {
    @Volatile var epoch = 0L
        private set

    fun interrupt() {
        epoch += 1
    }
}

/** R111 (Watch104): the talk hold's interrupts of the [ReaderRoot] around a control (null outside one). */
val LocalHoldInterrupts = staticCompositionLocalOf<HoldInterrupts?> { null }

/**
 * R111 (Watch104): a press that starts on this control is the control's own: the whole-screen talk hold ([holdToTalk]) around it is
 * interrupted for that press, whatever its length (it watched the same touch-down first, on the Initial pass, and sees the interrupt when
 * its second is up). The control's own tap is untouched: nothing is consumed here.
 */
@Composable
fun Modifier.ownPress(): Modifier {
    val interrupts = LocalHoldInterrupts.current ?: return this
    return pointerInput(interrupts) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            interrupts.interrupt()
        }
    }
}

/**
 * The talk gesture on the whole main screen: a stationary press of [HoldToggleTracker.HOLD_MS]
 * anywhere, over text, blank space or a list, calls [onHold] once (the same toggle the Talk button
 * was: start, and a new press to stop and send). It never plays a haptic itself: recording
 * start and end buzz from the recorder, as before.
 *
 * It watches the Initial pass, before lists and chips: a press that moves past the touch slop
 * (also out and back), whose movement a list used (checked again on the Final pass), a second
 * finger, releasing early, a bezel turn, [enabled] being false when the second is up (the app is
 * not resumed, or a request is being sent), or the screen changing ([key]) cancels it with no
 * action. Once it fired, the rest of that press is consumed before anything below sees it, so
 * releasing is not also a tap (a chip, a session), a scroll or a swipe.
 */
fun Modifier.holdToTalk(key: Any?, interrupts: HoldInterrupts, enabled: () -> Boolean, onHold: () -> Unit): Modifier =
    onPreRotaryScrollEvent {
        interrupts.interrupt()
        false
    }.pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val hold = HoldToggleTracker(viewConfiguration.touchSlop)
            val epoch = interrupts.epoch
            // Null when the second elapsed with the finger still down.
            val released: Boolean? = withTimeoutOrNull(HoldToggleTracker.HOLD_MS) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.id != down.id && it.pressed }) hold.onOtherPointer()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) break
                    // The same event after the lists and chips had it: did one of them use this movement?
                    val handled = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id }
                    val travel = change.position - down.position
                    hold.onMove(travel.x, travel.y, consumedByOther = handled?.isConsumed == true)
                }
                hold.onUp()
                true
            }
            if (released != null) return@awaitEachGesture
            if (interrupts.epoch != epoch || !enabled()) hold.onInterrupted()
            if (!hold.onHoldElapsed()) return@awaitEachGesture
            onHold()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            hold.onUp()
        }
    }

/**
 * The Watch's main screen: [content] (the conversation list or a conversation's history) with the talk gesture over all of
 * it ([holdToTalk]) and, for accessibility services, the same start/stop as an action, so it
 * needs no on-screen button. [modifier] carries the activity's swipe handling.
 */
@Composable
fun ReaderRoot(
    modifier: Modifier,
    surfaceKey: Any,
    recording: Boolean,
    enabled: () -> Boolean,
    onHoldToggle: () -> Unit,
    live: WatchLiveState? = null,
    liveEnabled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val interrupts = remember { HoldInterrupts() }
    // Changing screens (browser, chat, another conversation) ends a press still being held.
    LaunchedEffect(surfaceKey) { interrupts.interrupt() }
    // So does the app leaving the screen, even if it is back before the second is up.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) interrupts.interrupt() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val actionLabel = when {
        recording -> tr("Stop recording and send")
        live != null && (live.active || live.pending) -> tr("End Watch Live · {0:t}", live.status)
        liveEnabled -> tr("Start Watch Live")
        else -> tr("Start recording")
    }
    Box(
        modifier.fillMaxSize().background(MaterialTheme.colors.background)
            .holdToTalk(surfaceKey, interrupts, enabled, onHoldToggle)
            .semantics { customActions = listOf(CustomAccessibilityAction(actionLabel) { if (enabled()) onHoldToggle(); true }) }
            .testTag("reader_root"),
    ) { CompositionLocalProvider(LocalHoldInterrupts provides interrupts) { content() } }
}

/**
 * Bezel/crown scrolling for one list: rotary events reach the focused list and go through
 * [RotaryScrollDriver], which coalesces them while a scroll runs (nothing is lost, and a cancelled
 * scroll drops its leftovers) and asks for one short tick only when the list really moved.
 */
@Composable
fun Modifier.rotaryScroll(state: LazyListState, focusRequester: FocusRequester, onScrollStep: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val driver = remember { RotaryScrollDriver() }
    return onRotaryScrollEvent { event ->
        if (driver.offer(event.verticalScrollPixels)) {
            scope.launch { driver.drain({ px -> state.scrollBy(px) }, SystemClock::uptimeMillis, onScrollStep) }
        }
        true
    }.focusRequester(focusRequester).focusable()
}

private val SentBubble = Color(0xFF8AB4F8)
private val OnSentBubble = Color(0xFF0B1D3A)
private val ReceivedBubble = Color(0xFF303134)
private val OnReceivedBubble = Color(0xFFE8EAED)

/** Sent (the user's own) messages right-aligned in blue; received ones left-aligned in grey. */
@Composable
private fun Bubble(message: ReaderMessageRow) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.sent) Arrangement.End else Arrangement.Start) {
        Box(
            Modifier.widthIn(max = 150.dp)
                .background(if (message.sent) SentBubble else ReceivedBubble,
                    RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp,
                        bottomStart = if (message.sent) 12.dp else 3.dp, bottomEnd = if (message.sent) 3.dp else 12.dp))
                .padding(horizontal = 9.dp, vertical = 6.dp)
                .testTag(if (message.sent) "bubble_sent" else "bubble_received"),
        ) {
            val color = if (message.sent) OnSentBubble else OnReceivedBubble
            val more = tr("(more on phone)")
            val shown = remember(message.text, message.truncated, color, more) { watchMessageText(message.text, message.truncated, color.copy(alpha = 0.18f), more) }
            Text(shown, color = color, style = MaterialTheme.typography.caption2)
        }
    }
}

fun readerErrorText(error: String?): String = when (error) {
    ReaderError.OFFLINE -> "Phone not reachable"
    ReaderError.SIGN_IN_REQUIRED -> "Sign in on the phone"
    ReaderError.NOT_CONFIGURED -> "Set up Hermes on the phone"
    ReaderError.TIMEOUT -> "Phone did not answer"
    ReaderError.INCOMPLETE -> "Loading did not finish"
    ReaderError.NOT_OWNED -> "Conversation not available"
    ReaderError.HISTORY_SCAN_LIMIT -> "Too much hidden activity. Open on the phone"
    else -> "Could not load"
}

/** App text only: it is given in English and translated here. */
@Composable
private fun StatusText(text: String, error: Boolean = false) {
    Text(tr(text), Modifier.fillMaxWidth().padding(vertical = 4.dp), textAlign = TextAlign.Center,
        color = if (error) MaterialTheme.colors.error else MaterialTheme.colors.onSurfaceVariant,
        style = MaterialTheme.typography.caption3)
}

/** The selected conversation: history bubbles, "load older" at the top, the talk status in one line at the bottom. */
@Composable
fun ChatSurface(
    title: String,
    history: ReaderHistory,
    focusRequester: FocusRequester,
    onOlder: () -> Unit,
    onRetry: () -> Unit,
    onScrollStep: () -> Unit,
    talkStatus: @Composable () -> Unit,
    /** A record that grows while it is read: a growing newest bubble is followed like a new one, only while the reader is at the newest edge. */
    followGrowth: Boolean = false,
) {
    key(history.sessionId) {
        ChatSurfaceContent(title, history, focusRequester, onOlder, onRetry, onScrollStep, talkStatus, followGrowth = followGrowth)
    }
}

/** Whether a growing record follows its newest edge: it does until the reader scrolls away (any scroll this surface did not start), and again once they scroll back. */
private class ReaderEdge {
    var atEdge by mutableStateOf(true)
    var own = 0
}

/** Production reader with a placement/foreground acknowledgement, separate from a fetch. */
@Composable
fun ReceivedChatSurface(title: String, history: ReaderHistory, focusRequester: FocusRequester,
    onOlder: () -> Unit, onRetry: () -> Unit, onScrollStep: () -> Unit,
    onDisplayed: (List<ReaderMessageRow>) -> Unit, talkStatus: @Composable () -> Unit) {
    key(history.sessionId) {
        ChatSurfaceContent(title, history, focusRequester, onOlder, onRetry, onScrollStep, talkStatus, onDisplayed)
    }
}

@Composable
private fun ChatSurfaceContent(
    title: String,
    history: ReaderHistory,
    focusRequester: FocusRequester,
    onOlder: () -> Unit,
    onRetry: () -> Unit,
    onScrollStep: () -> Unit,
    talkStatus: @Composable () -> Unit,
    onDisplayed: (List<ReaderMessageRow>) -> Unit = {},
    followGrowth: Boolean = false,
) {
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ -> resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(history.sessionId, history.messages, resumed) {
        if (resumed) {
            androidx.compose.runtime.withFrameNanos { }
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.filter { it.size > 0 && it.offset < listState.layoutInfo.viewportEndOffset && it.offset + it.size > listState.layoutInfo.viewportStartOffset }.map { it.key }.toSet() }
                .collect { keys -> onDisplayed(history.messages.filter { it.rowId in keys }) }
        }
    }
    val ids = history.messages.map { it.rowId }
    var previousIds by remember(history.sessionId) { mutableStateOf(emptyList<Long>()) }
    if (followGrowth) {
        val edge = remember(history.sessionId) { ReaderEdge() }
        LaunchedEffect(listState, edge) {
            snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }.collect { (scrolling, more) -> if (scrolling && edge.own == 0) edge.atEdge = !more }
        }
        val newest = history.messages.lastOrNull()
        LaunchedEffect(history.sessionId, ids, newest?.text?.length) {
            if (edge.atEdge && ids.isNotEmpty()) {
                snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it == ids.size + 2 }
                edge.own += 1
                // Past the top of the newest bubble: the list stops at the end of its content, with the newest words in view.
                try { listState.scrollToItem(ids.size, 1_000_000) } finally { edge.own -= 1 }
            }
        }
    } else LaunchedEffect(history.sessionId, ids) {
        // "At latest" = the previously newest message is still on screen; older pages never pull the view down.
        val wasAtLatest = previousIds.lastOrNull()?.let { newest -> listState.layoutInfo.visibleItemsInfo.any { it.key == newest } } ?: true
        if (ReaderScrollPolicy.followLatest(wasAtLatest, previousIds, ids)) {
            // The new composition may precede the lazy measure. Admit its item count before
            // scrolling, and anchor the latest BUBBLE (header + messages), not the empty footer.
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it == ids.size + 2 }
            listState.scrollToItem(ids.size)
        }
        previousIds = ids
    }
    var covered by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().rotaryScroll(listState, focusRequester, onScrollStep).testTag("chat_list"),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 26.dp, bottom = maxOf(36.dp, with(LocalDensity.current) { covered.toDp() })),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(key = "header") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(title, style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    // R124 (R121 F10): older rows load past the in-memory bound too (the app slides its window), so the same chip is offered.
                    when {
                        history.loadingOlder -> StatusText("Loading older…")
                        history.hasOlder -> CompactChip(onClick = onOlder, label = { Text(tr("Load older")) },
                            colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.testTag("load_older"))
                    }
                }
            }
            items(history.messages, key = { it.rowId }) { Bubble(it) }
            item(key = "footer") {
                if (history.partial) StatusText("Some saved Live transcript could not be read.", error = true)
                when {
                    history.status == LoadStatus.LOADING && !history.loadingOlder && ids.isEmpty() -> StatusText("Loading…")
                    history.status == LoadStatus.OFFLINE || history.status == LoadStatus.ERROR -> Column(horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth()) {
                        StatusText(readerErrorText(history.error), error = true)
                        CompactChip(onClick = onRetry, label = { Text(tr("Retry")) }, colors = ChipDefaults.secondaryChipColors())
                    }
                    ids.isEmpty() && history.status == LoadStatus.READY -> StatusText("No messages yet")
                }
            }
        }
        BottomStatus(onCovered = { covered = it }, talkStatus)
    }
}

/**
 * App-owned active conversations; tapping one opens it in chat. Only the list, its load error with Retry and the empty-list placeholder
 * are drawn (no refresh or cache prose, no settings or log controls); R111 (Watch104) adds one Storage entry below the conversations
 * for this Watch's own saved chats ([onDeleteStoredChats], [StorageEntry]). [talkStatus] is the one status line over its bottom.
 */
@Composable
fun SessionsSurface(
    sessions: ReaderSessionsState,
    selectedId: String?,
    focusRequester: FocusRequester,
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit,
    onScrollStep: () -> Unit,
    onSelectFixed: (FixedReader) -> Unit = {},
    /** R111 (Watch104): deletes this Watch's stored chat messages (true when deleted); null draws no Storage entry. */
    onDeleteStoredChats: (suspend () -> Boolean)? = null,
    talkStatus: @Composable () -> Unit = {},
) {
    val listState = rememberLazyListState()
    var covered by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().rotaryScroll(listState, focusRequester, onScrollStep).testTag("session_list"),
            state = listState,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 26.dp, bottom = maxOf(40.dp, with(LocalDensity.current) { covered.toDp() })),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "header") {
                Text("Conversations", style = MaterialTheme.typography.title3, color = MaterialTheme.colors.onBackground)
            }
            items(FixedReader.entries, key = { "fixed_" + it.wire }) { reader ->
                Chip(
                    onClick = { onSelectFixed(reader) },
                    label = { Text(reader.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth().testTag("session_fixed_" + reader.wire),
                )
            }
            item(key = "fixed_divider") {
                Box(Modifier.fillMaxWidth().padding(vertical = 2.dp).height(1.dp).background(MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.4f)).testTag("fixed_reader_divider"))
            }
            item(key = "status") {
                when (sessions.status) {
                    LoadStatus.LOADING -> if (sessions.rows.isEmpty()) StatusText("Loading…")
                    LoadStatus.OFFLINE, LoadStatus.ERROR -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        StatusText(readerErrorText(sessions.error), error = true)
                        CompactChip(onClick = onRefresh, label = { Text("Retry") }, colors = ChipDefaults.secondaryChipColors())
                    }
                    LoadStatus.READY -> if (sessions.rows.isEmpty()) StatusText("No conversations. Create one on the phone.")
                    LoadStatus.IDLE -> Unit
                }
            }
            sessions.alertNotice?.let { note -> item(key = "alert_pending") { StatusText(note, error = true) } }
            items(sessions.rows, key = { it.id }) { row ->
                Chip(
                    onClick = { onSelect(row.id) },
                    label = { Text(row.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (row.unread) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal) },
                    colors = if (row.id == selectedId) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth().testTag("session_${row.alias}"),
                )
            }
            if (onDeleteStoredChats != null) item(key = "storage") { StorageEntry(onDeleteStoredChats) }
        }
        BottomStatus(onCovered = { covered = it }, talkStatus)
    }
}

/**
 * R111 (Owner94/95, Watch104): this Watch's own saved chats, the last item of the selector. A tap only asks ([StorageQuestion]); Delete
 * there removes this Watch's stored ordinary chat messages ([onDelete]); Cancel, Back and a refused write remove nothing, and the outcome
 * (deleted, or not) is said here. A press on the entry is never the whole-screen talk hold ([ownPress]); while a delete runs nothing
 * starts another. R124 (R121 F03): a write this Watch's disk refused is said on the same status line ([WatchApp.storageFailed]).
 */
@Composable
private fun StorageEntry(onDelete: suspend () -> Boolean) {
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<Boolean?>(null) }
    val saveFailed = (LocalContext.current.applicationContext as? WatchApp)?.storageFailed?.collectAsState()?.value == true
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.4f)))
        CompactChip(
            onClick = { if (!busy) { outcome = null; asking = true } },
            enabled = !busy,
            label = { Text("Storage", maxLines = 1) },
            colors = ChipDefaults.primaryChipColors(),
            modifier = Modifier.ownPress().testTag("watch_storage"),
        )
        when (outcome) {
            true -> StatusText("Chat messages stored on this watch were deleted.")
            false -> StatusText("Couldn't delete the saved chats. Try again.", error = true)
            null -> if (saveFailed) StatusText(WatchApp.SAVE_FAILURE, error = true) else StatusText("Saved on this watch")
        }
    }
    if (asking) StorageQuestion(busy, onCancel = { if (!busy) asking = false }, onDelete = {
        if (!busy) {
            busy = true
            scope.launch {
                val deleted = try { onDelete() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
                outcome = deleted
                busy = false
                asking = false
            }
        }
    })
}

/**
 * R111 (Watch104): the modal question before a delete, in its own full-screen window: no press on it reaches the main screen's talk
 * hold, swipe or lists, and Back is Cancel. Its body scrolls for large text; Cancel and Delete are separate full-height chips.
 */
@Composable
private fun StorageQuestion(busy: Boolean, onCancel: () -> Unit, onDelete: () -> Unit) {
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colors.background).testTag("watch_storage_question"), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Delete saved chats?", style = MaterialTheme.typography.title3, color = MaterialTheme.colors.onBackground, textAlign = TextAlign.Center)
                for (line in listOf("This watch only.", "Live sessions and transcripts are kept.", "Phone and server chats stay."))
                    Text(line, style = MaterialTheme.typography.body2, color = MaterialTheme.colors.onSurface, textAlign = TextAlign.Center)
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    Chip(
                        onClick = onCancel,
                        enabled = !busy,
                        label = { Text("Cancel", maxLines = 1) },
                        colors = ChipDefaults.primaryChipColors(),
                        modifier = Modifier.weight(1f).testTag("watch_storage_cancel"),
                    )
                    Chip(
                        onClick = onDelete,
                        enabled = !busy,
                        label = { Text(if (busy) "Deleting…" else "Delete", maxLines = 1) },
                        colors = ChipDefaults.chipColors(backgroundColor = MaterialTheme.colors.error, contentColor = MaterialTheme.colors.onError),
                        modifier = Modifier.weight(1f).testTag("watch_storage_delete"),
                    )
                }
            }
        }
    }
}

/** Lines that only report progress or a routine end: never drawn (the request's stages are in the log). */
private fun routine(line: String): Boolean = line.isBlank() || line == WatchTalkState.PLAYING_OTHER || line == WatchTalkState.REPLAY_REQUESTED ||
    line == "Stopped" || line.startsWith("Duplicate") || (line.startsWith("Delivered to ") && !line.contains("failed")) ||
    line.startsWith("Wake phrase unavailable") || line.startsWith("The speech recognizer lacks")

/**
 * The one line the Watch draws over either screen, or "" for none: the recording and how to send it, a request that was not sent or
 * failed ([failure], an earlier request's [WatchTalkState.notice], the last request's outcome), or a hold that could not start. Progress,
 * waiting counts, hints and the wake phrase's listening (said by the session's notification) are not drawn. [wakeListening] is unused.
 */
fun talkHint(talk: WatchTalkState, wakeListening: Boolean, failure: String? = null): String = when {
    talk.phase == WatchPhase.RECORDING -> "● Recording · hold 1 s to send"
    failure != null -> failure
    talk.notice.isNotBlank() -> talk.notice
    talk.line == WatchTalkState.TOO_MANY -> talk.line
    talk.phase == WatchPhase.IDLE && !routine(talk.line) -> talk.line
    else -> ""
}

/** Between the status and the bottom of the screen. */
private val StatusGap = 8.dp

/** The place of the status over the end of a list. [onCovered] gets the height it takes there, so that the list's end can still be scrolled clear of it. */
@Composable
private fun BoxScope.BottomStatus(onCovered: (Int) -> Unit, status: @Composable () -> Unit) {
    Box(Modifier.align(Alignment.BottomCenter).onSizeChanged { onCovered(it.height) }.padding(bottom = StatusGap, start = 28.dp, end = 28.dp)) { status() }
}

/** Lifts the text until its lower corners are inside the circle of a round screen, which is narrower than the text at the bottom. */
@Composable
private fun Modifier.clearOfRoundEdge(): Modifier {
    val screen = LocalConfiguration.current
    val diameter = minOf(screen.screenWidthDp, screen.screenHeightDp).dp
    return layout { measurable, constraints ->
        val status = measurable.measure(constraints)
        val radius = diameter.toPx() / 2
        val half = status.width / 2f
        val gap = radius - sqrt((radius * radius - half * half).coerceAtLeast(0f))
        val lift = (gap - StatusGap.toPx()).roundToInt().coerceAtLeast(0)
        layout(status.width, status.height + lift) { status.place(0, 0) }
    }
}

/**
 * The status line over the bottom of either screen, only while there is a status to show. A request that ended "not sent", "not delivered"
 * or "acceptance uncertain" and a change in Live billing are shown in full. Routine status keeps to two lines.
 */
@Composable
fun TalkStatusLine(talk: WatchTalkState, wakeListening: Boolean, failure: String? = null, live: WatchLiveState? = null) {
    val legacy = talkHint(talk, wakeListening, failure)
    val liveLine = live?.takeIf { it.active || it.pending || it.status != "Watch Live" }?.status.orEmpty()
    // Give the billing change room to be read, then restore the ordinary call status.
    val billing = live?.billingNotice
    var shown by remember(billing) { mutableStateOf(false) }
    val line = when {
        talk.phase == WatchPhase.RECORDING || failure != null || talk.notice.isNotBlank() -> legacy
        billing != null && !shown && live?.focusPaused == false -> billing
        live?.active == true || live?.pending == true -> liveLine
        legacy.isNotBlank() -> legacy
        else -> liveLine
    }
    if (line.isEmpty()) return
    val recording = talk.phase == WatchPhase.RECORDING
    if (line == billing) LaunchedEffect(billing) {
        kotlinx.coroutines.delay(12_000)
        shown = true
    }
    val whole = !recording && (line == billing || WatchTalkState.isRetainedFailure(line))
    Text(tr(line),
        // Whole notices stand over the list, not only over its end: nothing shows through or under them.
        Modifier.background(if (whole) MaterialTheme.colors.background else Color(0xCC000000), RoundedCornerShape(8.dp))
            .then(if (whole) Modifier.clearOfRoundEdge() else Modifier).padding(horizontal = 6.dp, vertical = 2.dp).testTag("talk_status"),
        color = if (recording) MaterialTheme.colors.error else MaterialTheme.colors.onSurfaceVariant,
        style = MaterialTheme.typography.caption3, maxLines = if (whole) Int.MAX_VALUE else 2, textAlign = TextAlign.Center)
}
