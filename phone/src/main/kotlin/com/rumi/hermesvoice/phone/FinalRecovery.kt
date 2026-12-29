package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.net.SilentControl
import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.SessionNotOwnedException
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertOrder
import com.rumi.hermesvoice.core.notify.ReplyPreview
import com.rumi.hermesvoice.core.sessions.AppConversation
import com.rumi.hermesvoice.core.sessions.ConversationListing
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

/**
 * What a recovery notice is about, a fixed category for the screen and the log. Only [actionable] ones need the user and are drawn beside
 * Talk: device storage the receive state could not be written to, and alerts that could not be posted (notifications not allowed, the New
 * replies channel off, or the store refusing the acknowledgement). A reply still owed to the Watch, a connection/server retry of the
 * recovery and a lost sign-in (the sign-in screen asks for that itself) are logged by category only.
 */
enum class RecoveryNoticeKind(val wire:String,val actionable:Boolean) {
    STORAGE("storage",true), NOTIFICATIONS("notifications",true), WATCH_DELIVERY("watch_delivery",false), RECOVERY("recovery",false), SIGN_IN("sign_in",false)
}
data class RecoveryNotice(val kind:RecoveryNoticeKind,val text:String)

/** Read-only, application-owned recovery. It never calls submit, playback, acceptance or Retry. */
class FinalRecovery(private val app:PhoneApp) {
    /** Only the confirmed NEW-session creation path calls this, before any prompt. A failed
     * first history lookup must not turn its later answer into silent historic bootstrap. */
    suspend fun created(id:String,ns:String?) = withContext(Dispatchers.IO) {
        if(ns==null || app.bodyScope()!=ns) return@withContext
        try {
            if(app.received.scoped(ns) { if(cursor(id)==null) checkpoint(id,0) else true }!=true && app.bodyScope()==ns)
                post(RecoveryNoticeKind.STORAGE,"New conversation arrival tracking not saved. Check storage and refresh.")
        } catch(cancelled:CancellationException) { throw cancelled }
        catch(_:Exception) { if(app.bodyScope()==ns) post(RecoveryNoticeKind.STORAGE,"New conversation arrival tracking not saved. Check storage and refresh.") }
    }
    /** An authoritative newest page can establish intake before a later reply lookup fails. */
    suspend fun verified(id:String,after:Double,ns:String?) {
        // Eligibility was just checked by the repository. An already durable receive frontier
        // needs no IO hop/commit monitor on every interactive older-page read.
        if(ns==null || app.bodyScope()!=ns || app.received.trackingEstablished(id,ns)) return
        withContext(Dispatchers.IO) {
        if(ns==null || app.bodyScope()!=ns) return@withContext
        try {
            if(app.received.scoped(ns) { beginTracking(id,after) }!=true && app.bodyScope()==ns) post(RecoveryNoticeKind.STORAGE,"Receive tracking not saved. Check storage and refresh.")
        } catch(cancelled:CancellationException) { throw cancelled }
        catch(_:Exception) { if(app.bodyScope()==ns) post(RecoveryNoticeKind.STORAGE,"Receive tracking not saved. Check storage and refresh.") }
        }
    }
    private val observations = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Same intake as [observedNewest], started in the background: the interactive page publish never waits for the receive store.
     * Observations of one conversation run in order, and a foreground read of it waits for them ([displayed]). */
    fun observeNewestAsync(page:com.rumi.hermesvoice.core.net.HistoryPage,ns:String?) {
        val id=page.sessionId
        if(ns==null || app.bodyScope()!=ns || id in revoked) return
        // Publish identity-only attention before the matching body without waiting behind
        // an unrelated receive commit. Durable authority remains background IO.
        val projection=app.received.projectVisibility(ns,id,page.suppressed,page.messages)
        val job=synchronized(observations) {
            val previous=observations[id]
            app.appScope.launch(Dispatchers.IO) {
                try { previous?.join();observedNewest(page,ns) }
                finally {
                    // The preview belongs only to this in-flight observation. A refused
                    // commit keeps its storage notice, not an immortal presentation override.
                    app.received.visibilitySettled(projection)
                }
            }.also { observations[id]=it }
        }
        job.invokeOnCompletion { observations.remove(id,job) }
    }
    /** An authoritative newest page can establish intake before a later reply lookup fails. */
    suspend fun observedNewest(page:com.rumi.hermesvoice.core.net.HistoryPage,ns:String?) = withContext(Dispatchers.IO) {
        // The receive store serializes this short data transaction. Do not wait behind
        // a recovery scan's suspended network/auth request for another account/session.
        run {
            if(ns==null || app.bodyScope()!=ns || page.sessionId in revoked) return@run false
            try {
                check(app.received.scoped(ns) {
                if(page.sessionId in revoked) return@scoped true
                val initial=cursor(page.sessionId)==null
                val route=app.existingWiring()?.core?.orchestrator?.alertTarget()
                val node=(route?.sink as? com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink)?.nodeId
                // Name the page's hidden receipts first: they may be what frees a slot for its genuine rows.
                check(reclassify(page.sessionId,page.suppressed,page.messages))
                check(ingest(page.sessionId,page.messages,initial,route?.device==VoiceOrigin.WATCH && app.headset.route().privateEndpoint==null,node))
                // C138 (review137 F1): an awaited address this page shows is no receivable reply is no longer awaited.
                check(settleUnreceivable(page.sessionId,page.rawIds,page.messages)?.also { if(it.isNotEmpty()) logSettled(it.size) }!=null)
                if(initial) check(checkpoint(page.sessionId,page.rawIds.maxOrNull()?:0L))
                true
                }==true)
                revision.value++
                true
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { if(app.bodyScope()==ns) post(RecoveryNoticeKind.STORAGE,"Receive state not saved. Check storage and refresh.");false }
        }
    }
    /** The gateway supplies an address, not a second alert identity and never request attribution
     * inferred from neighbouring history. Hydration still requires authoritative stop + row address. */
    suspend fun capture(reply:com.rumi.hermesvoice.core.notify.FinalReply):Boolean {
        val ns=reply.namespace?:return false
        val address=reply.canonicalRowId?:return false
        fun sourceCurrent()=reply.sourceGeneration==null || app.replyAlerts.currentGeneration?.invoke()==reply.sourceGeneration
        if(!sourceCurrent()) return false
        val wiring=app.existingWiring()?:return false
        val origin=app.asyncActionOrigin(wiring)
        if(reply.cancelled && app.bodyScope()==ns) cancelledRows.add("$ns|${reply.storedSessionId}|$address")
        // A Watch cancel waits after the custody transaction, never inside it.
        val cancelSends=ArrayList<Pair<String,JSONObject>>()
        val saved=mutex.withLock {
            if(!sourceCurrent() || app.bodyScope()!=ns || !app.asyncActionCurrent(origin) || reply.storedSessionId in revoked) return@withLock false
            if(wiring.core.sessions.registry.find(reply.storedSessionId)==null) return@withLock false
            val node=reply.watchNode ?: if(reply.target==VoiceOrigin.WATCH && !reply.quiet) (reply.sink as? com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink)?.nodeId else null
            if(reply.cancelled) {
                val row=app.received.scoped(ns) { canonicalRow(reply.storedSessionId,address) }
                val saved=app.received.scoped(ns) { suppress(reply.storedSessionId,address) }==true
                row?.let { notifier.cancel(ReplyAlert(it.getString("identity"),reply.storedSessionId)) }
                val uid=row?.optString("uid").orEmpty()
                val cancel=JSONObject().put("identity",com.rumi.hermesvoice.core.sessions.ReceivedConversations.identity(ns,reply.storedSessionId,address,uid))
                    .put("session_id",reply.storedSessionId).put("row_id",address).put("uid",uid).put("final",true).put("cancelled",true)
                for(target in setOfNotNull(node,row?.optString("node")?.takeIf { it.isNotBlank() })) cancelSends+=target to JSONObject().put("v",1).put("scope",ns).put("finals",JSONArray().put(cancel))
                if(!saved) post(RecoveryNoticeKind.STORAGE,"Cancelled reply state not saved. Check storage and refresh.")
                revision.value++;saved
            } else app.received.scoped(ns) { expect(reply.storedSessionId,address,node,reply.quiet,watchReceipt=reply.watchNode!=null) }==true
        }
        for((target,json) in cancelSends) send(target,json)
        // A run already reading may have passed this conversation: one more run follows it.
        if(saved && !reply.cancelled) requestReconcile(ns,followUp=true)
        return saved
    }
    val revision=MutableStateFlow(0L)
    private val noticeText=MutableStateFlow<String?>(null)
    private val typed=MutableStateFlow<RecoveryNotice?>(null)
    /** The current recovery notice's text (null: none). */
    val notice:StateFlow<String?> = noticeText
    /** The same notice with its fixed category: only [RecoveryNoticeKind.actionable] ones are drawn; every new one is logged by category. */
    val notices:StateFlow<RecoveryNotice?> = typed
    /** Every notice goes through here, so its text and category never disagree; the log gets the category only, never the text. */
    @Synchronized private fun post(kind:RecoveryNoticeKind?,text:String?) {
        val next=if(kind==null || text==null) null else RecoveryNotice(kind,text)
        if(next!=null && next!=typed.value) android.util.Log.w(TAG,"recovery notice kind=${next.kind.wire}")
        typed.value=next;noticeText.value=next?.text
    }
    /** Short store/custody transactions only (a capture, one history page's intake, one drain step): never held over a list, history
     * or Watch wait, so an interactive capture never queues behind a recovery run's network IO. */
    private val mutex=Mutex()
    /** Recovery runs take turns here; nothing interactive waits on it. */
    private val runs=Mutex()
    // Guarded by this object: a requested run is going, and the scope a capture asked to follow it with.
    private var recovering=false
    private var followUpScope:String?=null
    private val revoked=ConcurrentHashMap.newKeySet<String>()
    private val removalVersions=ConcurrentHashMap<String,Long>()
    /** Leaf monitor: a removal's publication, a recovery commit's admission with its clearing of both revocations, and [invalidate]'s
     * clearing are each one step under it. Nothing under it waits for the network, [mutex] or a receive-store transaction. */
    private val revocation=Any()
    private val cancelledRows=ConcurrentHashMap.newKeySet<String>()
    private var loop:Job?=null
    private var requestedRecovery:Job?=null
    @Volatile private var generation=0L
    @Volatile private var watchNode:String?=null
    private val notifier=ReplyAlertNotifier(app)
    /** R102: the full bodies of the finals a reconcile page carried, by alert identity, until [drain] alerts them (bounded, memory only). */
    private val alertBodies=object:LinkedHashMap<String,HistoryMessage>(64,0.75f,false) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,HistoryMessage>?):Boolean=size>256
    }
    private fun noteAlertBodies(ns:String,id:String,messages:List<HistoryMessage>) = synchronized(alertBodies) {
        messages.filter { it.final }.forEach { alertBodies[com.rumi.hermesvoice.core.sessions.ReceivedConversations.identity(ns,id,it.rowId,it.messageUid)]=it }
    }
    /** R124 (R121 F05): the user's "Delete chat messages": the reply bodies held here for alerts leave memory, so none is kept again after it. */
    fun forgetAlertBodies() = synchronized(alertBodies) { alertBodies.clear() }
    /** R102 (Owner94/102): a reply this phone alerts without showing its conversation is a message it received: kept on its disk through
     *  this ingress like a shown one, so a cold app shows it before the server answers. The page's own body when known, else the record's. */
    private fun keepAlerted(id:String,row:JSONObject,identity:String) {
        val text=row.optString("text")
        val body=synchronized(alertBodies) { alertBodies.remove(identity) }
            ?:HistoryMessage(row.optLong("row_id",-1),"assistant",text,row.optDouble("timestamp",0.0).takeIf { it.isFinite() }?:0.0,text.length>=3000,row.optString("uid"),"stop")
        if(body.rowId>=0 && body.text.isNotBlank()) app.recentBodies.rememberRow(id,body)
    }
    fun requestNotice(tag:String,text:String) {
        notifier.showRequestNotice(tag, text, app.settings.useHeadset || app.headset.route().privateEndpoint != null)
    }
    fun clearRequestNotices() { notifier.cancelLiveNotices() }
    /**
     * The application-owned recovery loop. While the app is on screen a run is asked for every [TICK_MS]. C136 (audit129 A07, owner126/127):
     * in the background (relay, wake or Live resident only) runs that found nothing new space themselves out, doubling up to [MAX_IDLE_TICKS]
     * ticks; anything new (a changed conversation, an awaited reply, a final taken into custody, a read the app owes) brings them back to
     * every tick. Live, its resident service, reply feeds and Watch delivery are not switched off by this; their own events go on.
     *
     * C138 (review137 F1/F2): "new" is real progress only: a conversation read complete for the first time, rows newer than its cursor, or
     * fewer replies still awaited in it. A conversation the app owes a read (never read complete, a reply awaited in it, a caller's ask) is
     * read on its own bounded schedule ([owedDelayMs]), apart from the idle backoff: at once, then after 1, 2, 4 ... and at most
     * [MAX_IDLE_TICKS] ticks while nothing changes in it; the loop runs when such a read falls due. A wake ([wakeNow]: a gateway connection
     * replaced after a loss, a reply wait that ended with its reply still owed; a final taken into custody; a caller's focused ask; the app
     * shown or Live's resident started) ends the loop's current idle wait at once: the waker's own run (if it asked for one) goes now, and
     * the loop runs again one tick later and then from the shortest spacing (a reset of [idleRuns] is honoured by the loop's own wait).
     */
    fun start() {
        if(loop?.isActive==true) { wake.trySend(Unit);return }
        loop=app.appScope.launch {
            var wait=0
            while(isActive) {
                val visible=app.activityVisible
                if(visible || app.relayForeground.value || PhoneWakeService.foregroundActive || com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService.running?.resident==true) {
                    if(visible || wait<=0 || owedDue()) { request(app.bodyScope(),followUp=false,focus=null,wakeLoop=false,scheduled=true);wait=if(visible) 0 else idleTicks()-1 } else wait--
                } else wait=0
                // C138 (review137 F2): a wake ends the idle wait; the next run is one tick after it.
                if(withTimeoutOrNull(TICK_MS) { wake.receive() }!=null) { wait=0;delay(TICK_MS) }
            }
        }
    }
    /** C138 (F2): wakes [start]'s loop out of its tick or idle wait (conflated: many wakes before it runs are one). */
    private val wake=kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    /** C138 (F1): one owed conversation's next read ([dueMs], on [nowMs]'s clock) and how many reads of it in a row found nothing new. */
    private class Owed(var dueMs:Long,var misses:Int)
    /** C138 (F1): the owed read schedule, by "ns|id". */
    private val owed=ConcurrentHashMap<String,Owed>()
    /** C138 (F1): per "ns|id", the lowest raw row id a read that reached the conversation's oldest row saw: an awaited address below it is not
     *  in this conversation's history, and later reads do not page down to the bottom again for it. */
    private val bottoms=ConcurrentHashMap<String,Long>()
    private fun nowMs()=System.nanoTime()/1_000_000L
    private fun owedDue():Boolean {
        if(owed.isEmpty()) return false
        val now=nowMs();if(owed.values.none { it.dueMs<=now }) return false
        val ns=app.bodyScope()?:return false
        return owed.any { (k,o) -> k.startsWith("$ns|") && o.dueMs<=now }
    }
    /** C138 (F1): the wait before the next read of an owed conversation after [misses] reads in a row found nothing new in it. */
    private fun owedDelayMs(misses:Int):Long = TICK_MS*(1L shl (misses-1).coerceIn(0,6)).coerceAtMost(MAX_IDLE_TICKS.toLong())
    private fun logSettled(count:Int) = android.util.Log.i(TAG,"awaited reply addresses settled as not receivable count=$count")
    /**
     * C138 (review137 F2): something may have left a reply unread here: a reply wait ended with its reply still owed, or the gateway connection
     * was replaced after a loss (its events may be gone with the old one). [focus] (conversations) are read in a run that starts now, and the
     * loop's idle wait ends ([start]), so its next ticks read again soon. Read-only: nothing is sent or submitted.
     */
    fun wakeNow(expectedScope:String?=app.bodyScope(),focus:Collection<String> = emptyList()) {
        if(expectedScope==null || app.bodyScope()!=expectedScope) return
        synchronized(this) { focus.forEach { focused+="$expectedScope|$it" } }
        request(expectedScope,followUp=true,focus=null,wakeLoop=true)
    }
    /** C136 (A07): how many ticks a background run waits after [idleRuns] runs in a row found nothing new. */
    private fun idleTicks():Int = (1 shl idleRuns.coerceIn(0,6)).coerceAtMost(MAX_IDLE_TICKS)
    /** C136 (A07): runs in a row that found nothing new (C138: no real progress); reset by anything new, owed or a wake. */
    @Volatile private var idleRuns=0
    /** C136 (A07): each conversation's list metadata (its last activity and message count, as listed) at its last complete read, by "ns|id". */
    private val checkedMeta=ConcurrentHashMap<String,String>()
    /** C136 (A07): conversations a caller asked to be read in the next run whatever their metadata says ("ns|id"). */
    private val focused=ConcurrentHashMap.newKeySet<String>()
    private val probeTurn=java.util.concurrent.atomic.AtomicInteger()
    fun invalidate() {
        generation++
        requestedRecovery?.cancel()
        checkedMeta.clear();focused.clear();idleRuns=0;owed.clear();bottoms.clear()
        synchronized(revocation) { revoked.clear();removalVersions.clear() }
        cancelledRows.clear();unrecorded.clear();app.alertOrder.clear()
        app.received.knownIds().forEach { notifier.dismissConversation(it) }
        app.received.invalidate()
        // C138 (review137 F5): a lost or changed sign-in keeps no viewed attachment bytes.
        app.viewedAttachments.clear()
        watchNode=null
        revision.value++
    }
    fun remove(ids:Set<String>) {
        if(ids.isEmpty()) return
        val ns=app.bodyScope()?:return
        // A commit admitted before this step may finish; one admitted after it sees the new version and is refused.
        synchronized(revocation) {
            revoked.addAll(ids)
            ids.forEach { id -> removalVersions.merge(id,1L) { a,b -> a+b } }
        }
        checkedMeta.keys.removeIf { k -> ids.any { k.endsWith("|$it") } }
        owed.keys.removeIf { k -> ids.any { k.endsWith("|$it") } };bottoms.keys.removeIf { k -> ids.any { k.endsWith("|$it") } }
        ids.forEach { app.recentBodies.evict(it);notifier.dismissConversation(it) }
        unrecorded.keys.removeIf { k -> ids.any { k.endsWith("|$it") } };app.alertOrder.forget(ids)
        // C138 (review137 F5): a removed or revoked conversation's viewed attachment bytes leave memory.
        app.viewedAttachments.forget(ids)
        app.appScope.launch(Dispatchers.IO) {
            if(app.received.scoped(ns) { remove(ids) }!=true && app.bodyScope()==ns) post(RecoveryNoticeKind.STORAGE,"Removed conversation data could not be saved. Check device storage.")
            revision.value++
        }
    }
    fun decorate(rows:List<AppConversation>):List<AppConversation> = runCatching {
        // R92/R102: one namespace read and one snapshot for the whole list, not two exact sign-in checks per conversation.
        val known=if(rows.isEmpty()) emptyMap<String,Pair<Boolean,Double>>() else app.received.overview(rows.map { it.stored.id })
        rows.map { row -> val (unread,at)=known[row.stored.id]?:(false to 0.0);row.copy(unread=unread,receivedAt=at) }
            .sortedWith(compareByDescending<AppConversation> { it.receivedAt }.thenByDescending { it.stored.id })
    }.getOrElse { post(RecoveryNoticeKind.STORAGE,"Saved receive state is unavailable. Check storage and refresh.");rows }

    /** Coalesced application-owned recovery is never an interactive reader's network barrier. A [followUp] request (a final just taken
     * into custody) made while a run is going is not dropped: one more run, for its scope, follows that run. */
    fun requestReconcile(expectedScope:String?=app.bodyScope(), followUp:Boolean=false, focus:String?=null) =
        request(expectedScope,followUp,focus,wakeLoop=followUp || focus!=null)

    /** [wakeLoop] (C138, F2): the background loop's idle wait ends too; the loop's own requests never set it. [scheduled] (C138, F1): only the
     *  loop's own runs keep to the owed conversations' schedule; any other run (a follow-up included) reads every owed conversation. */
    @Synchronized private fun request(expectedScope:String?, followUp:Boolean, focus:String?, wakeLoop:Boolean, scheduled:Boolean=false) {
        if(expectedScope==null) return
        // C136 (A07): a conversation a caller knows has news ([focus]) is read in the next run whatever its listed metadata says; news
        // brings background runs back to every tick.
        if(focus!=null) focused+="$expectedScope|$focus"
        if(followUp || focus!=null) idleRuns=0
        if(wakeLoop) wake.trySend(Unit)
        if(recovering) { if(followUp || focus!=null) followUpScope=expectedScope; return }
        recovering=true
        val job=app.appScope.launch(start=CoroutineStart.LAZY) {
            var scope:String=expectedScope
            var bySchedule=scheduled
            while(true) {
                reconcile(expectedScope=scope,scheduled=bySchedule)
                bySchedule=false
                scope=synchronized(this@FinalRecovery) { followUpScope.also { followUpScope=null; if(it==null) recovering=false } } ?: break
            }
        }
        job.invokeOnCompletion { cause -> synchronized(this@FinalRecovery) { if(cause!=null && requestedRecovery===job) { recovering=false;followUpScope=null } } }
        requestedRecovery=job
        job.start()
    }

    /** Runs take turns on [runs]. Their network reads (the list, each history page) wait outside [mutex]; every commit takes [mutex] and
     * checks again, inside it, that the run's login, connection and scope and the conversation's removal state are still the ones read for. */
    suspend fun reconcile(known:ConversationListing?=null, expectedScope:String?=app.bodyScope(), scheduled:Boolean=false) = withContext(Dispatchers.IO) {
        runs.withLock run@{
            val ns=expectedScope?:return@run
            if(app.bodyScope()!=ns) return@run
            // An admitted cold Live resident has no Activity to construct the authenticated graph.
            // Bootstrap only this existing non-media role; Live ON alone opens no provider or microphone.
            val wiring=app.existingWiring()?:if(com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService.running?.resident==true && app.live.residentWanted()) {
                try { app.wiring() }
                catch(cancelled:CancellationException) { throw cancelled }
                catch(_:Exception) { post(RecoveryNoticeKind.RECOVERY,"Live replies could not be restored; open the app and check the connection.");app.mainScope.launch { app.live.continuationPending("Live replies could not be restored; open the app and check the connection") };return@run }
            } else return@run
            val epoch=generation
            val origin=app.asyncActionOrigin(wiring)
            fun current()=epoch==generation && app.asyncActionCurrent(origin) && app.bodyScope()==ns
            if(!current()) return@run
            app.mainScope.launch{app.live.restoreReturns(ns)}
            // A receive-store write this run could not make is a storage failure the user can act on; any other failure is the run's retry.
            var storeFailed=false
            fun stored(ok:Boolean?) { if(ok!=true) { storeFailed=true;error("Receive state not saved") } }
            try {
                val listing=known?:wiring.core.sessions.listConversations(false,adoptMarked=false)
                var reconciliationFailed=false
                val cohort=mutex.withLock {
                    if(!current()) return@run
                    remove(listing.removedIds)
                    (listing.conversations.map { it.stored.id } + wiring.core.sessions.registry.all().filter { it.role==com.rumi.hermesvoice.core.sessions.OwnedRole.CONVERSATION }.map { it.storedSessionId })
                        .distinct().filter { it !in listing.removedIds }.sorted()
                }
                // C136 (audit129 A07, owner126 N01/N02, owner127): a conversation is read in full only when there is news for it: never read
                // complete here yet, a reply awaited in it (a final taken into custody), a caller's explicit ask, or its listed last activity
                // or message count changed since its last complete read. A bounded few others ([PROBES_PER_RUN], the most recently active and
                // one in turn; never the one a Live call already follows) are read each run as well, so news the listing does not show (an
                // unchanged count despite a new row) still arrives within bounded runs. Unchanged conversations are not downloaded again.
                // The listed facts that change with the conversation's rows: last activity, message count, the newest row's preview, an end.
                val meta=listing.conversations.associate { c -> val s=c.stored;s.id to "${s.lastActive}|${s.messageCount}|${s.preview.hashCode()}|${s.endedAt}|${s.endReason}" }
                val activity=listing.conversations.associate { it.stored.id to it.stored.lastActive }
                val followed=app.live.state.value.boundSessionId?.takeIf { app.live.active }
                val needed=ArrayList<String>();val unchanged=ArrayList<String>()
                val now=nowMs()
                for(id in cohort) {
                    val key="$ns|$id"
                    val asked=focused.remove(key)
                    val owes=asked || app.received.scoped(ns) { cursor(id)==null || expected(id).isNotEmpty() }!=false
                    val changed=checkedMeta[key]!=(meta[id]?:UNKNOWN_META)
                    if(owes) {
                        // C138 (review137 F1): in the loop's own runs an owed conversation is read when its own schedule says so (an ask makes
                        // it due now) or its listing changed; between those reads it is not downloaded again, not even as a probe. Any other
                        // run (a caller's, a follow-up) reads it as before.
                        val o=owed.getOrPut(key) { Owed(0L,0) }
                        if(asked) { o.dueMs=0L;o.misses=0 }
                        if(!scheduled || changed || o.dueMs<=now) needed+=id
                    } else {
                        owed.remove(key)
                        if(changed) needed+=id else unchanged+=id
                    }
                }
                val start=if(needed.isEmpty()) 0 else app.received.cohortCursor()%needed.size
                val batch=(if(needed.isEmpty()) emptyList() else (needed.drop(start)+needed.take(start)).take(100))+probes(unchanged.filter { it!=followed },activity)
                // C138 (review137 F1): news is real progress only: a conversation read complete for the first time, rows newer than its
                // cursor, or fewer replies awaited in it than before the read. A read that finds none of these (also one of a needed or owed
                // conversation, and one that keeps failing) is not news: it does not keep the background runs at every tick.
                var news=false
                for(id in batch) {
                    if(!current()) return@run
                    val removalVersion=removalVersions[id]?:0L
                    val key="$ns|$id"
                    var progress=false
                    try {
                        val cursor=app.received.scoped(ns) { cursor(id) }
                        val awaitedBefore=app.received.scoped(ns) { expected(id) }?.size?:0
                        val bottom=bottoms[key]
                        var offset=0;var head=cursor?:0L;var previous:Set<Long>?=null;var reached=false
                        while(current()) {
                            val page=wiring.core.sessions.reconciliationHistory(id,limit=50,offset=offset)
                            // One page's intake is one custody transaction; a change of login, scope or removal since the read wins.
                            val done=mutex.withLock {
                                if(!current()) return@withLock true
                                // Admission and clearing are one step against a removal's publication. The generation is checked in the
                                // same step: invalidate() resets the versions, so an older login's commit never matches a newer removal.
                                val admitted=synchronized(revocation) {
                                    (epoch==generation && (removalVersions[id]?:0L)==removalVersion).also { if(it) { revoked.remove(id);app.recentBodies.eligible(id) } }
                                }
                                if(!admitted) return@withLock true
                                check(page.sessionId==id && page.returned in 0..50 && page.rawIds.size==page.returned) { "Invalid history page" }
                                val ids=page.rawIds.toSet()
                                check(page.returned<50 || ids!=previous) { "History did not advance" }
                                head=maxOf(head,page.rawIds.maxOrNull()?:0L)
                                val route=wiring.core.orchestrator.alertTarget()
                                // Name the page's hidden receipts first: they may be what frees a slot for its genuine rows.
                                stored(app.received.scoped(ns) { reclassify(id,page.suppressed,page.messages) })
                                stored(app.received.scoped(ns) { ingest(id,page.messages,cursor==null,route?.device==VoiceOrigin.WATCH && app.headset.route().privateEndpoint==null,
                                    (route?.sink as? com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink)?.nodeId) })
                                // C138 (review137 F1): an awaited address this page shows is no receivable reply is no longer awaited.
                                app.received.scoped(ns) { settleUnreceivable(id,page.rawIds,page.messages) }.let { settled -> if(settled==null) stored(false) else if(settled.isNotEmpty()) logSettled(settled.size) }
                                noteAlertBodies(ns,id,page.messages)
                                app.live.onSessionMessages(ns,page)
                                val unresolved=app.received.scoped(ns) { expected(id) }?:emptySet()
                                // An awaited address older than this page is paged down to, unless a read that reached this conversation's
                                // oldest row already showed it is not there (C138, F1: no paging to the bottom again on every owed read).
                                val olderExpected=unresolved.any { expected -> expected<(page.rawIds.minOrNull()?:Long.MAX_VALUE) && (bottom==null || expected>=bottom) }
                                if(page.returned<50 || (cursor!=null && page.rawIds.any { it<=cursor } && !olderExpected && app.received.receivedAt(id)>0)) {
                                    if(page.returned<50) page.rawIds.minOrNull()?.let { low -> bottoms[key]=low }
                                    stored(app.received.scoped(ns) { checkpoint(id,head) });reached=true;return@withLock true
                                }
                                previous=ids;offset+=page.returned
                                false
                            }
                            if(done) break
                            yield()
                        }
                        // C136 (A07): read complete: its listed metadata now stands for what this phone holds of it.
                        if(reached) checkedMeta[key]=meta[id]?:UNKNOWN_META
                        val awaitedAfter=app.received.scoped(ns) { expected(id) }?.size?:awaitedBefore
                        progress=(reached && (cursor==null || head>cursor)) || awaitedAfter<awaitedBefore
                        if(progress) news=true
                        if (reached && head > (cursor ?: 0L) && app.presence.isVisible(id)) app.mainScope.launch {
                            if (current() && app.presence.isVisible(id)) app.conversationDisplay?.confirmOpened(id)
                        }
                    } catch(cancelled:CancellationException) { throw cancelled }
                    catch(_:SessionNotOwnedException) { mutex.withLock { if(current()) remove(setOf(id)) } }
                    catch(auth:HermesAuthRequiredException) { throw auth }
                    catch(_:Exception) { reconciliationFailed=true }
                    // C138 (F1): an owed conversation's next read: soon after progress, later and later (bounded) while there is none.
                    owed[key]?.let { o -> if(progress) { o.misses=0;o.dueMs=nowMs()+TICK_MS } else { o.misses++;o.dueMs=nowMs()+owedDelayMs(o.misses) } }
                }
                if(!current()) return@run
                drain(ns,::current)
                mutex.withLock { if(current() && needed.isNotEmpty()) stored(app.received.scoped(ns) { checkpointCohort((start+minOf(needed.size,100))%needed.size) }) }
                idleRuns=if(news) 0 else idleRuns+1
                if(current() && storeFailed) post(RecoveryNoticeKind.STORAGE,"Some replies could not be saved. Check device storage, then refresh. Nothing is resent.")
                else if(current() && reconciliationFailed) post(RecoveryNoticeKind.RECOVERY,"Some replies could not be reconciled. Check connection and storage, then refresh. Nothing is resent.")
                revision.value++
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:HermesAuthRequiredException) {
                if(epoch==generation) { invalidate();app.recentBodies.invalidate();post(RecoveryNoticeKind.SIGN_IN,"Sign in to recover replies.") }
            } catch(_:Exception) {
                if(current() && storeFailed) post(RecoveryNoticeKind.STORAGE,"Some replies could not be saved. Check device storage, then refresh. Nothing is resent.")
                else if(current()) post(RecoveryNoticeKind.RECOVERY,"Reply recovery pending. Check connection and device storage, then refresh.")
            }
        }
    }
    /** Alerts this process showed whose record the store refused, as the row number by "generation|ns|id" (under [mutex]): the record is
     *  written again before anything else of that conversation, and neither that row nor an older one is shown meanwhile. */
    private val unrecorded=ConcurrentHashMap<String,Long>()
    private fun recordPosted(ns:String,id:String,row:Long,identity:String):Boolean {
        val key="$generation|$ns|$id"
        val saved=runCatching { app.received.scoped(ns) { acknowledge(identity,false,phonePost=true) } }.getOrNull()==true
        if(saved) unrecorded.remove(key) else unrecorded[key]=row
        return saved
    }
    private suspend fun drain(ns:String,current:()->Boolean) {
        var denied=false
        mutex.withLock {
            if(!current()) return
            val pending=app.received.pending().filter { pendingVisible(ns,it) }.groupBy { it.getString("session_id") }
            // A shown row that is no longer owed (read out of the record, cancelled, removed) holds nothing back.
            unrecorded.entries.removeIf { (key,row) -> pending[key.substringAfterLast('|')]?.none { it.getLong("row_id")==row }!=false }
            // The answer a direct alert already announced here is recorded with its own row, not announced again.
            for((id,rows) in pending) {
                val own=app.alertOrder.ownRow(id,rows.map { it.order() })?:continue
                val row=rows.firstOrNull { it.getLong("row_id")==own }?:continue
                keepAlerted(id,row,row.getString("identity"))
                if(recordPosted(ns,id,own,row.getString("identity"))) app.alertOrder.settled(id) else denied=true
            }
            // The same for the answer the Watch was told of directly: its row says so to the Watch ([wire]).
            app.received.pending(true).filter { it.optString("node").isNotBlank() }.groupBy { it.getString("session_id") }
                .forEach { (id,rows) -> app.alertOrder.ownRow(id,rows.map { it.order() },watch=true) }
        }
        // Try the newest canonical row first. A denied post never advances the
        // session, and a successful newer post covers even an older, later retry.
        for(snapshot in app.received.pending().sortedByDescending { it.getLong("row_id") }) {
            // Each row is decided and posted in short custody steps; its Watch send waits between them.
            var watch:Pair<String,JSONObject>?=null
            val first=mutex.withLock {
                if(!current()) return
                val row=effectiveRow(ns,snapshot)
                if(row==null) { denied=true;return@withLock null }
                val id=row.getString("session_id")
                if(id in revoked) return@withLock null
                if("$ns|$id|${row.optLong("row_id",-1)}" in cancelledRows) return@withLock null
                if(SilentControl.isWholeResponse(row.optString("text"))) { if(!settleControl(ns,row)) denied=true;return@withLock null }
                // A successful transport call is NOT a Watch receipt. Keep that obligation durable.
                val node=row.optString("node")
                if(watchPending(ns,row,node)) watch=node to JSONObject().put("v",1).put("scope",ns).put("finals",JSONArray().put(wire(row)))
                row
            } ?: continue
            watch?.let { (node,json) -> send(node,json) }
            mutex.withLock {
                if(!current()) return
                // Watch delivery suspended above: Phone posting is a separate, current policy boundary.
                val row=effectiveRow(ns,first)
                if(row==null) { denied=true;return@withLock }
                val id=row.getString("session_id")
                if(row.optBoolean("phone") || !pendingVisible(ns,row)) return@withLock
                val number=row.getLong("row_id")
                val alert=ReplyAlert(row.getString("identity"),id)
                keepAlerted(id,row,alert.identity)
                val shown=unrecorded["$generation|$ns|$id"]
                if(shown!=null && number<shown) { denied=true;return@withLock }
                val covered = app.received.scoped(ns) { phoneAlertCovered(id,number) } ?: return
                val localOnly=watchAlertsItself(row) // read before the order's own monitor, never inside it
                val post = when {
                    covered -> ReplyAlertOrder.Post.PASSED
                    // Also still on screen from before a restart that lost only the record.
                    shown==number || notifier.isShowing(alert) -> ReplyAlertOrder.Post.SHOWN
                    else -> app.alertOrder.row(id,number) {
                        notifier.show(alert,ReplyPreview.of(row.optString("text")),row.optBoolean("quiet",true),localOnly)
                    }
                }
                if(post==ReplyAlertOrder.Post.REFUSED) denied=true
                else if(current() && "$ns|$id|$number" !in cancelledRows) {
                    if(post==ReplyAlertOrder.Post.SHOWN) { if(!recordPosted(ns,id,number,alert.identity)) denied=true }
                    else if(app.received.scoped(ns) { acknowledge(alert.identity,false) }!=true) denied=true
                } else if(post==ReplyAlertOrder.Post.SHOWN) notifier.cancel(alert)
            }
        }
        // Retry Watch separately even after the fallback Phone post succeeded.
        if(current()) {
            // Keep only candidate identities here; no future batch's privacy is sampled before an await.
            val groups=mutex.withLock { app.received.pending(true).filter { it.optString("node").isNotBlank() }.groupBy { it.getString("node") } }
            for((node,pending) in groups) for(batch in pending.chunked(100)) {
                if(!current()) return
                val rows=mutex.withLock {
                    batch.mapNotNull { effectiveRow(ns,it).also { row -> if(row==null)denied=true } }
                        .filter { row -> !SilentControl.isWholeResponse(row.optString("text")).also { silent -> if(silent) settleControl(ns,row) } }
                        .filter { watchPending(ns,it,node) }.map(::wire)
                }
                for(packet in packets(rows)) {
                    if(!current()) return
                    send(node,JSONObject().put("v",1).put("scope",ns).put("finals",packet))
                }
            }
        }
        when {
            denied -> post(RecoveryNoticeKind.NOTIFICATIONS,"Reply alerts pending. Allow notifications, check the New replies channel and device storage, then refresh.")
            app.received.pending(true).isNotEmpty() -> post(RecoveryNoticeKind.WATCH_DELIVERY,"Watch reply alerts pending. Reconnect the Watch and allow its notifications.")
            else -> post(null,null)
        }
    }
    private fun JSONObject.order()=ReplyAlertOrder.Row(getLong("row_id"),optString("uid"),optString("text"))
    /** This row's own Watch shows its own alert, so the Phone's is not bridged to it as a second one. A Watch that never confirmed an alert,
     *  or refused one since, keeps the bridged one. */
    private fun watchAlertsItself(row:JSONObject):Boolean {
        val node=row.optString("node")
        return row.optBoolean("watch") && node.isNotBlank() && (row.optBoolean("live_watch") || !row.optBoolean("private_origin")) && app.received.watchShowsAlerts(node)
    }
    /** The Watch refuses a packet over 60,000 bytes, and rows with long message ids reach that well before 100 of them do. */
    private fun packets(rows:List<JSONObject>):List<JSONArray> {
        val out=ArrayList<JSONArray>();var size=0
        for(row in rows) {
            val bytes=row.toString().toByteArray().size+1
            if(out.isEmpty() || size+bytes>PACKET_BYTES) { out+=JSONArray();size=0 }
            out.last().put(row);size+=bytes
        }
        return out
    }
    /** A control saved by an earlier build owes no alert on either device and is not unread activity. */
    private fun settleControl(ns:String,row:JSONObject):Boolean {
        val identity=row.getString("identity")
        return app.received.scoped(ns) { acknowledge(identity,false) && acknowledge(identity,true) && acknowledge(identity,false,read=true) }==true
    }
    /** Commit stricter local policy, then serialize that same owned snapshot. Reader already owns a scoped child. */
    private fun effectiveRow(store:com.rumi.hermesvoice.core.sessions.ReceivedConversations,row:JSONObject):JSONObject? {
        if(app.headset.route().privateEndpoint!=null && !store.restrictQuiet(row.getString("identity"))) return null
        return store.canonicalRow(row.getString("session_id"),row.getLong("row_id"))?.takeIf { it.optString("identity")==row.optString("identity") }
    }
    private fun effectiveRow(ns:String,row:JSONObject):JSONObject? = app.received.scoped(ns) { effectiveRow(this,row) }
    private fun pendingVisible(ns:String,row:JSONObject):Boolean = row.optBoolean("final") && !row.optBoolean("suppressed") && !row.optBoolean("display_hidden") &&
        row.getString("session_id") !in revoked && "$ns|${row.getString("session_id")}|${row.optLong("row_id",-1)}" !in cancelledRows
    private fun watchPending(ns:String,row:JSONObject,node:String):Boolean = pendingVisible(ns,row) && row.optBoolean("watch") && !row.optBoolean("watch_done") &&
        (row.optBoolean("live_watch") || !row.optBoolean("private_origin")) && node.isNotBlank() && row.optString("node")==node
    private fun wire(row:JSONObject)=JSONObject(row.toString()).apply {
        remove("text");remove("phone");remove("read");remove("watch_done")
        app.alertOrder.announcedAs(getString("session_id"),getLong("row_id"))?.let { put("direct",it) }
    }
    private suspend fun send(node:String,json:JSONObject,path:String=FINALS) {
        try { withTimeout(5_000) { Wearable.getMessageClient(app).sendMessage(node,path,json.toString().toByteArray()).await() } }
        catch(cancelled:CancellationException) { if(cancelled !is TimeoutCancellationException) throw cancelled }
        catch(_:Exception) { /* pending authority is unchanged */ }
    }
    /** Called only after the existing node/request/account checks of a reader response. */
    fun reader(node:String,response:ReaderResponse):ReaderResponse {
        val ns=response.bodyScope?:app.bodyScope()?.takeIf { response.scope==app.sessionListScope() }?:return response
        val enriched=app.received.scoped(ns) {
            val rows=response.sessions.map { it.copy(lastActive=receivedAt(it.id),unread=unread(it.id)) }
                .sortedWith(compareByDescending<com.rumi.hermesvoice.core.watchlink.ReaderSessionRow> { it.lastActive }.thenByDescending { it.id })
            response.copy(bodyScope=ns,sessions=rows,finals=pending(true).mapNotNull { effectiveRow(this,it) }.filter { watchPending(ns,it,node) }.take(100).map(::wire).let { rows ->
                // What does not fit beside this answer follows by itself in the next recovery run.
                if(rows.isEmpty()) rows else { var left=READER_BYTES-response.encode().size;rows.takeWhile { row -> left-=row.toString().toByteArray().size+1;left>=0 } }
            })
        }?:return ReaderResponse(response.reqId,response.kind,ok=false,error=com.rumi.hermesvoice.core.watchlink.ReaderError.UNAVAILABLE,
            sessionId=response.sessionId,scope=app.sessionListScope())
        watchNode=node
        return enriched
    }
    fun onReceipt(node:String,bytes:ByteArray) {
        if(bytes.size>60_000) return
        val json=runCatching { JSONObject(String(bytes,Charsets.UTF_8)) }.getOrNull()?:return
        val ns=app.bodyScope()?:return
        if(json.optInt("v")!=1 || json.optString("scope")!=ns) return
        app.appScope.launch(Dispatchers.IO) {
            if(app.bodyScope()!=ns) return@launch
            val ids=json.optJSONArray("posted")?:JSONArray()
            val postedAck=JSONArray();val readAck=JSONArray()
            for(i in 0 until minOf(ids.length(),100)) if(app.received.scoped(ns) { watchReceiptAllowed(ids.optString(i),node) && acknowledge(ids.optString(i),true) }==true) postedAck.put(ids.optString(i))
            // A newer local Watch post covers this row. Settle only its Watch
            // obligation, without inventing a post or a read of this identity.
            val covered=json.optJSONArray("covered")?:JSONArray()
            val coveredAck=JSONArray()
            for(i in 0 until minOf(covered.length(),100)) {
                val key=covered.optString(i)
                if(app.received.scoped(ns) { watchReceiptAllowed(key,node) && acknowledge(key,true) }==true) coveredAck.put(key)
            }
            val read=json.optJSONArray("read")?:JSONArray()
            for(i in 0 until minOf(read.length(),100)) if(app.received.scoped(ns) { (node==watchNode || watchReceiptAllowed(read.optString(i),node)) && acknowledge(read.optString(i),false,true) }==true) readAck.put(read.optString(i))
            // Its own alerts work (or it refused one): that alone decides whether the Phone's alert is also bridged to it.
            val shows=if(postedAck.length()>0) true else if(json.optBoolean("refused")) false else null
            if(shows!=null) app.received.scoped(ns) { noteWatchAlerts(node,shows) }
            if(app.bodyScope()==ns && (postedAck.length()>0 || coveredAck.length()>0 || readAck.length()>0)) {
                val ack=JSONObject().put("v",1).put("scope",ns).put("posted",postedAck).put("read",readAck)
                if(coveredAck.length()>0) ack.put("covered",coveredAck)
                send(node,ack,RECEIPT_ACK)
            }
            revision.value++
        }
    }
    /** [ns]: the sign-in its caller has just checked exactly (the screen's own check of this visible change); null checks it here.
     *  R92/R102: one exact check on the IO side; a display of rows already read (a scroll, a re-layout) writes nothing and revises nothing. */
    fun displayed(id:String,messages:List<HistoryMessage>,ns:String?=null) {
        if(!app.presence.isVisible(id)) return
        val scope=ns?:app.bodyScope()?:return
        app.appScope.launch(Dispatchers.IO) {
            observations[id]?.join()
            if(app.bodyScope()!=scope || !app.presence.isVisible(id)) return@launch
            if(!app.received.displayChanges(scope,id,messages)) return@launch
            if(app.received.scoped(scope) { displayed(id,messages) }==true) revision.value++
        }
    }
    /** C136 (A07): the unchanged conversations read anyway this run: the most recently active one, and the next one in turn. */
    private fun probes(pool:List<String>,activity:Map<String,Double>):List<String> {
        if(pool.isEmpty()) return emptyList()
        val out=LinkedHashSet<String>()
        pool.maxByOrNull { activity[it]?:Double.NEGATIVE_INFINITY }?.let { out+=it }
        val turn=pool.sorted()
        repeat(turn.size) { if(out.size<PROBES_PER_RUN) out+=turn[Math.floorMod(probeTurn.getAndIncrement(),turn.size)] }
        return out.toList()
    }
    companion object {
        private const val TAG="HermesVoice"
        /** C136 (A07): one tick of the recovery loop. */
        const val TICK_MS=5_000L
        /** C136 (A07): the longest a background run waits after runs that found nothing new (in ticks: five minutes). */
        const val MAX_IDLE_TICKS=60
        /** C136 (A07): unchanged conversations read anyway per run (bounded freshness for news the listing does not show). */
        const val PROBES_PER_RUN=2
        private const val UNKNOWN_META="?"
        /** One packet of finals, below the 60,000 bytes the Watch accepts with its envelope. */
        private const val PACKET_BYTES=56_000
        /** A reader answer with the finals it carries, below the Data Layer's own message limit. */
        private const val READER_BYTES=90_000
        const val FINALS="/hv/v1/finals/intake"
        const val RECEIPT="/hv/v1/finals/receipt"
        const val RECEIPT_ACK="/hv/v1/finals/receipt_ack"
    }
}
