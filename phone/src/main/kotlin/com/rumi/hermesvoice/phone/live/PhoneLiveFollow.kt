package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.ReadRetryClassifier
import com.rumi.hermesvoice.core.voice.AutomaticReply
import com.rumi.hermesvoice.core.voice.OutputOwner
import com.rumi.hermesvoice.core.voice.ProactiveDeliveryMode
import com.rumi.hermesvoice.phone.ProactiveMessage
import com.rumi.hermesvoice.core.voice.VoiceTurnOrchestrator
import com.rumi.hermesvoice.phone.PhoneApp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** A fact owed to Live, with its own identity. [delegation] is valid only on the connection
 * [call]; [human] is the user-facing summary when Live cannot say [text].
 * [report] distinguishes result bodies from status/instruction notices, not delivery settlement.
 * [currentText] is an optional raw answer for the original delegation; [text] is the saved report. */
internal class LiveNotice(val seq:Long,val call:String,val delegation:String?,val text:String,val human:String,val aggregate:Boolean=false,
                          var delegationFinal:Boolean=false,val wakeAcknowledgement:Boolean=false,val transient:Boolean=false,val row:Long?=null,val report:Boolean=false,
                          val workAdmission:Long?=null,val currentText:String?=null)

/** One submission a debt waits on. Its identity is its own send: only that send's completion, or the reconciler's finding for it, settles it. Another final in the conversation never does. */
internal class LiveWork(val id:String,val alias:String,val call:String,var sending:Boolean,var accepted:Boolean=false) {
    /** The newest row of its session when this send began, when that could be read: only a later row can be this send's own. */
    var sentAfter:Long?=null
    /** Last positive TEXT suppression this voice admission happened after, not a task join. */
    var speechRevision=0L
    /** Only needed by the still-current call; restored work is already delayed. */
    @Volatile var admission: Long? = null
}

/** What a connection does with a final row of its bound conversation. */
internal enum class LiveRowRule{TELL,SKIP}

/** Whose debt: the account, the conversation (none until routing chooses one) and the device and node that started the call. */
internal data class LiveDebtKey(val scope:String,val session:String?,val origin:VoiceOrigin,val node:String?)

/**
 * Work keeps its original key while output follows the last admitted device. A new call parks what older calls owe.
 * Debts outlive the call and process for the user's Follow-for window, subject to the existing revocations. Canonical history owns bodies: 32 exact outstanding IDs plus a retained overflow RANGE, not an evicting body queue or FinalRecovery's independent durable cursor.
 */
internal class PhoneLiveFollow(private val app:PhoneApp,private val controller:PhoneLiveVoiceController) {
    /** R146 F11: the scope quarantined by a same-account auth end (see [quarantine]). */
    private var authHold:String?=null
    /** Real UID with a missing/late row. notice != null is pending delivery;
     * suppressed is deliberately NOT an ACK. No body, invented row or task join. */
    private class Completion(var notice:Long?,var row:Long?=null,var suppressed:Boolean=false)
    private class Lease(var key:LiveDebtKey,val navigation:String?,val headset:Boolean,val privateId:Int?,var until:Long,var through:Long,var hydrated:Boolean) {
        val scope get()=key.scope;val session get()=key.session;val origin get()=key.origin;val node get()=key.node
        /** Not on the connection that is up now. */
        var idle=false
        var attempting=false
        var turnAlertId:String?=null
        val turnOwed get()=turnAlertId!=null
        /** The turn's device and Watch fingerprint before the reply was handed to Live. */
        var turnOrigin:OutputOwner?=null
        var source="live_debt"
        var proactive: ProactiveMessage? = null
        var proactiveMode: ProactiveDeliveryMode? = null
        var proactiveDone: CompletableDeferred<Unit>? = null
        @Volatile var proactivePlayed = false
        var proactiveWatchSent = false
        val proactiveAudioAttempt by lazy { java.util.UUID.randomUUID().toString() }
        var proactivePacketAttempted = false
        /** A reopen failed for this debt: the user's next Talk on this device hears it. */
        var refused=false
        /** Not an idle end: once nothing is owed, nothing stays behind. */
        var hungUp=false
        /** Work was delegated from here: this debt is the user's, and only a real revocation takes it away. */
        var delegated=false
        val notices=java.util.TreeMap<Long,LiveNotice>();var attemptedNotice=0L;var dropped=0
        /** Hermes took work from this device into this session: until revoked or the window ends, what the session replies comes back here. Nothing has to say which task a reply answers. */
        var returning=false
        /** The newest such work on a session is where its replies go, one device only. */
        var returnSeq=0L
        var alias:String?=null
        /** Delegations the routing agent is still deciding. */
        val routing=LinkedHashSet<String>()
        /** Submitted work whose outcome is not in yet, by its own identity. */
        val works=LinkedHashMap<String,LiveWork>()
        /** "Open the routed conversation" moved the screen here: that is not the user's navigation and revokes nothing. */
        var routed:String?=null
        val owed=java.util.TreeSet<Long>();val handed=HashSet<Long>()
        val turnDeadlines=HashMap<Long,Long>()
        /** Failed automatic speech deliveries, by exact row or negative notice ID. */
        val silentAttempts=HashMap<Long,Int>()
        /** A second automatic admission may end before its append was sent. */
        val retryingSilence=HashSet<Long>()
        var rangeDeadline=0L
        /** Rows this debt really told, by its delivery settlement. [handed] is pruned at a checkpoint and a checkpoint alone proves nothing about a known row's late final; this says what was told. */
        val told=LinkedHashSet<Long>()
        /** Canonical message identity, never a body: pending completions can outlive any history page. */
        val messageRows=LinkedHashMap<String,Long>()
        val completions=LinkedHashMap<String,Completion>()
        val turnUids=LinkedHashSet<String>()
        fun trimCompletions(){while(completions.size>MAX_HANDED){val old=completions.entries.firstOrNull{it.value.notice==null}?.key?:break;completions.remove(old)}}
        fun trimTold(){while(told.size>MAX_HANDED)told.remove(told.first());messageRows.entries.removeIf{it.value !in told&&it.value !in handed&&it.value !in owed&&it.value !in updates}}
        fun remembersTelling(row:Long,retainForPendingWork:Boolean){told+=row;if(!retainForPendingWork)trimTold()}
        // At most the context window's known nonfinal identities, not bodies or arbitrary historic finals.
        val known=LinkedHashSet<Long>();val updates=java.util.TreeSet<Long>()
        var revision=0L;var attemptedRevision=0L
        var rangeLow:Long?=null;var rangeHigh=0L;var attemptedHigh=0L
        /** The debt state the foreground has already retried, so that a visible app makes one more attempt per debt. */
        var foregroundTried:String?=null
        /** Owed rows that are a work's own result, by the row its completion named, sent on a call that has not acknowledged them. */
        val workRows=HashSet<Long>()
        /** Deliberately text-only, NOT provider ACKs. Raw frontier plus exceptional exact rows. */
        var suppressedThrough=0L
        var suppressionRevision=0L
        val suppressedRows=HashSet<Long>()
        fun owes()=returning||turnUids.isNotEmpty()||updates.isNotEmpty()||routing.isNotEmpty()||works.isNotEmpty()||owed.isNotEmpty()||rangeHigh>0||notices.isNotEmpty()
        /** Delegated work still outstanding or still to be told: this is what ordinary navigation does not touch. */
        fun carriesWork()=(turnOwed&&owes())||returning||routing.isNotEmpty()||works.isNotEmpty()||notices.isNotEmpty()||workRows.any{it in owed||it in updates}
        /** A later reply in a bound conversation is this follow's while it returns that session's replies, or while no work of its own is out and its call did not end by a hang-up. */
        fun following()=returning||(!hungUp&&works.isEmpty()&&routing.isEmpty())
        fun due(id:Long)=hydrated && id>suppressedThrough && id !in suppressedRows && (id>through || id in known) && id !in handed && completions.values.none{it.row==id}
        fun high()=maxOf(owed.lastOrNull()?:0L,rangeHigh)
        fun noticeHigh()=notices.lastEntry()?.key?:0L
        fun rowsDue()=(high()>through&&high()>attemptedHigh)||(updates.isNotEmpty()&&revision>attemptedRevision)
        fun isDue()=rowsDue()||noticeHigh()>attemptedNotice
        /** Fixed at creation: a compression move does not orphan an alert already shown under it. */
        private val tag="live-${(key.session+"|"+key.origin+"|"+key.node).hashCode()}"
        fun alertTag()=turnAlertId?.let{"live-turn-$it"}?:tag
        /** Moved along a compression edge: its row cursor is kept untranslated and has not yet met the continuation's own numbers. */
        var numberingUnchecked=false
    }
    private val leases=ArrayList<Lease>()
    /** The debt the connection that is up, or being admitted, was reopened for. */
    private var woken:Lease?=null
    private var nextSeq=1L
    private val retiredProactiveReports = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())
    private fun retireProactiveReport(l: Lease) {
        synchronized(retiredProactiveReports) {
            retiredProactiveReports.addAll(l.notices.keys.map { -it })
            while (retiredProactiveReports.size > 256) retiredProactiveReports.remove(retiredProactiveReports.first())
        }
    }
    private var forgotten=false
    private var loadedScope:String?=null
    private var expiry:Job?=null
    private var attemptJob:Job?=null
    private var attemptLease:Lease?=null
    private var attemptTarget:Target?=null
    private data class Target(val device:VoiceOrigin,val node:String?,val owner:OutputOwner?,val live:Boolean,val atTurnOrigin:Boolean)
    private var wokenTarget:Target?=null
    private fun atTurnOrigin(l:Lease,owner:OutputOwner?=app.outputHandoff.current())=
        l.turnOrigin?.let{owner==null||owner==it}==true

    private fun target(l:Lease):Target {
        l.proactive?.let { message ->
            val owner = message.owner
            val node = if (owner.device == VoiceOrigin.WATCH) app.outputHandoff.knownNode(owner) ?: l.node?.takeIf(owner::matches) else null
            return Target(owner.device, node, owner, app.proactiveFollow.mode(message) == ProactiveDeliveryMode.LIVE, false)
        }
        val owner=app.outputHandoff.current()
        val destination=owner?:l.turnOrigin
        val device=destination?.device?:l.origin
        val atOrigin=atTurnOrigin(l,owner)
        val node=when {
            destination==null -> l.node
            device==VoiceOrigin.PHONE -> null
            else -> app.outputHandoff.knownNode(destination)?:leases.firstNotNullOfOrNull{it.node?.takeIf(destination::matches)}
        }
        val live=!atOrigin&&app.settings.watchSettings().liveEnabled(device)
        return Target(device,node,destination,live,atOrigin)
    }
    fun outputCurrent()=woken?.let{target(it)==wokenTarget && (it.proactive?.let { message -> app.proactiveFollow.firstOfferCurrent(message, ProactiveDeliveryMode.LIVE) } != false)}?:true
    private fun resetAttempt(l:Lease){l.attemptedHigh=0;l.attemptedRevision=-1;l.attemptedNotice=0;l.foregroundTried=null}
    fun outputChanged(moved:Boolean,modeOnly:Boolean=false){
        if(moved){
            if(!modeOnly||attemptTarget?.atTurnOrigin!=true)attemptJob?.cancel()
            for(l in leases)if(!modeOnly||!atTurnOrigin(l))resetAttempt(l)
            // If ownership returns to the attached call, its parked exact rows
            // become playable there without waiting for Hangup.
            if (!modeOnly && controller.active && app.outputHandoff.current() ==
                app.outputHandoff.outputDevice(controller.callOrigin(), controller.callNode())) {
                for (l in leases) if (l.proactive==null&&!l.idle) renewBlockedRows(l, controller.clockNow())
                save()
            }
        }
        resumeNext()
    }
    fun consentChanged(){
        val l=attemptLease;val output=attemptTarget
        if(l!=null&&output!=null&&!output.live&&!ownTurnReply(l,output)&&!app.laterConsent.enabled&&app.headset.output()==null){
            attemptJob?.cancel()
            if(!output.atTurnOrigin)fallback(l,output,"consent")
        }
        if(app.laterConsent.enabled)foreground()
    }
    fun resumeCursor(scope:String,session:String)=onCall(scope,session)?.takeIf{it.hydrated}?.through
    suspend fun oweTurn(reply:AutomaticReply,owner:OutputOwner,inputCurrent:()->Boolean):Boolean? {
        val scope=reply.request.namespace?:return false
        val origin=app.outputHandoff.turnOrigin(reply.request)
        if(scope!=app.bodyScope()||!controller.sessionAudioAllowed()||controller.clockNow()>=reply.until)return false
        val row=reply.rowId?:reply.messageUid.takeIf{it.isNotBlank()}?.let{uid->
            try { app.wiring().core.sessions.history(reply.session,30).messages.firstOrNull{it.final&&it.messageUid==uid}?.rowId }
            catch(c:CancellationException){throw c}
            catch(_:Exception){null}
        }
        if(app.outputHandoff.liveTurnOwner(app.outputHandoff.current(),origin)!=owner)return null
        if(scope!=app.bodyScope()||!controller.sessionAudioAllowed()||!inputCurrent())return false
        load(scope)
        val identity=app.outputHandoff.identity(scope,reply.session,row,reply.messageUid)
        if(app.outputHandoff.told(identity))return true
        if (row != null) {
            val held = leases.firstOrNull { it.scope == scope && it.session == reply.session && holds(it, row) }
            if (held != null) {
                // Coalescing must still mark the exact legacy result as carried work.
                if (row in held.owed || row in held.updates) {
                    held.workRows += row
                    if (reply.messageUid.isNotBlank()) held.messageRows[reply.messageUid] = row
                    save()
                }
                return true
            }
        }
        val key=LiveDebtKey(scope,reply.session,owner.device,null)
        val source=if(reply.later)"turn_later" else "turn_reply"
        val l=findTurn(key,reply.until,origin,source)?:newLease(key,controller.clockNow(),true,(row?:1)-1).also{
            it.turnAlertId=java.util.UUID.randomUUID().toString();it.idle=true;it.hungUp=true;it.until=reply.until
            it.source=source;it.turnOrigin=origin
        }
        if(row!=null) {
            oweExact(l,row)
            if(reply.messageUid.isNotBlank())l.messageRows[reply.messageUid]=row
        } else {
            if(l.notices.size>=MAX_NOTICES)return false
            val seq=nextSeq++
            l.notices[seq]=LiveNotice(seq,"",null,reply.text,"A reply is saved in its conversation",transient=true,report=true)
            if(reply.messageUid.isNotBlank()){l.completions[reply.messageUid]=Completion(seq);l.turnUids+=reply.messageUid}
        }
        save();resumeNext()
        return true
    }
    fun wasTold(scope:String,session:String,row:Long?,uid:String,output:OutputOwner?):Boolean {
        load(scope)
        return leases.any{l->l.scope==scope&&l.session==session&&
            (output==null||(l.origin==output.device&&(l.origin==VoiceOrigin.PHONE||l.node?.let(output::matches)==true)))&&
            ((row!=null&&row in l.told)||
                (uid.isNotBlank()&&(l.completions[uid]?.let{it.notice==null&&!it.suppressed}==true||
                    l.messageRows[uid]?.let{it in l.told}==true)))}
    }
    private fun oweExact(l:Lease,row:Long){
        if (row <= l.suppressedThrough || row in l.suppressedRows) return
        if(row<=l.through)l.known+=row
        owe(l,row)
        l.workRows+=row
    }
    private fun find(key:LiveDebtKey)=leases.firstOrNull{it.key==key&&!it.turnOwed&&it.proactive==null}
    private fun findTurn(key:LiveDebtKey,until:Long,origin:OutputOwner?,source:String)=
        leases.firstOrNull{it.key==key&&it.turnOwed&&it.until==until&&it.turnOrigin==origin&&it.source==source}
    private fun onCall(scope:String?,session:String?)=
        woken?.takeIf{it.proactive==null&&it.scope==scope&&it.session==session}
            ?:scope?.let{find(LiveDebtKey(it,session,controller.callOrigin(),controller.callNode()))}
    private fun newLease(key:LiveDebtKey,now:Long,hydrated:Boolean,through:Long=0L)=run{forgotten=false;Lease(key,app.selectedConversationId,app.settings.useHeadset,app.headset.output()?.id,
        now+app.settings.laterReplyWindowMillis,through,hydrated).also{leases+=it}}

    /** This report shares the ordinary lease scheduler, but never attaches the router to a call.
     * Durable row custody belongs to ProactiveFollow; a process death must not replay this notice. */
    suspend fun deliverProactive(arrival: ProactiveMessage, untilWall: Long) {
        val message = app.proactiveFollow.latest(arrival)
        if (!app.proactiveFollow.current(message)) return
        val mode = app.proactiveFollow.mode(message)
        if (mode == ProactiveDeliveryMode.SILENT || mode == ProactiveDeliveryMode.NOTIFICATION) {
            app.proactiveFollow.notify(message, mode)
            return
        }
        val node = if (message.owner.device == VoiceOrigin.WATCH) app.outputHandoff.watchNode(message.owner) else null
        if (!app.proactiveFollow.firstOfferCurrent(message, mode)) return
        val left = untilWall - app.proactiveFollow.wallNow()
        if (left <= 0 || (message.owner.device == VoiceOrigin.WATCH && node == null)) {
            app.proactiveFollow.notify(message, mode)
            return
        }
        load(message.scope)
        val l = newLease(LiveDebtKey(message.scope, null, message.owner.device, node), controller.clockNow(), true)
        val done = CompletableDeferred<Unit>()
        l.proactive = message
        l.proactiveDone = done
        l.source = "proactive"
        l.idle = true
        l.hungUp = true
        l.until = controller.clockNow() + left
        l.suppressionRevision = app.replyInput.state().textRevision
        val seq = nextSeq++
        l.notices[seq] = LiveNotice(seq, "", null, "Session assistant: ${message.row.text}", message.row.text, transient = true, report = true)
        schedule(controller.clockNow())
        resumeNext()
        try {
            if (withTimeoutOrNull(left) { done.await(); true } != true) {
                finishProactive(l, played = false)
                done.await()
            }
        } finally {
            if (l in leases) {
                retireProactiveReport(l)
                leases -= l
                if (attemptLease === l) attemptJob?.cancel()
                if (woken === l) {
                    woken = null
                    wokenTarget = null
                    if (controller.active && controller.automaticCall) controller.end("Hermes message continuation ended", kind = "fence")
                }
                if (!done.isCompleted) app.proactiveFollow.log(message, l.proactiveMode ?: mode, "cancelled")
                forgetIfEmpty()
            }
        }
    }

    private fun finishProactive(l: Lease, played: Boolean, park: Boolean = false, drainOutput: Boolean = false) {
        val original = l.proactive ?: return
        val message = original
        val done = l.proactiveDone ?: return
        if (l !in leases) return
        val mode = l.proactiveMode ?: app.proactiveFollow.mode(message)
        val wasWoken = woken === l
        val call = controller.callIdentity()
        if (played && drainOutput && wasWoken && mode == ProactiveDeliveryMode.LIVE && controller.active && controller.automaticCall) {
            val output = wokenTarget
            // Speech evidence can settle the row before the provider finishes speaking.
            // Keep the admitted call's output authority independent of the retired debt.
            controller.retainProactivePlayout {
                authHold != l.scope && controller.clockNow() < l.until && app.proactiveFollow.current(message) &&
                    app.proactiveFollow.owner(l.scope) == message.owner && target(l) == output &&
                    app.replyInput.state().textRevision == l.suppressionRevision &&
                    (message.owner.device != VoiceOrigin.WATCH || app.headset.output() == null)
            }
        }
        retireProactiveReport(l)
        leases -= l
        l.notices.clear()
        // A refused attempt must not remain on a future manual call's report list.
        if (woken === l) { woken = null; wokenTarget = null }
        val stopping = attemptJob.takeIf { attemptLease === l && !played && l.proactiveMode == ProactiveDeliveryMode.TTS }
        if (attemptLease === l && !played) attemptJob?.cancel()
        forgetIfEmpty()
        app.mainScope.launch(Dispatchers.Main) {
            try {
                stopping?.join() // The bounded scoped STOP/no-start receipt precedes fallback.
                if (!played && wasWoken && controller.active && controller.automaticCall && controller.callIdentity() == call)
                    controller.end("Hermes message saved", kind = "fence")
                if (played || l.proactivePlayed) app.proactiveFollow.log(message, mode, "played")
                else if (!park) app.proactiveFollow.notify(message, mode)
                else app.proactiveFollow.log(message, mode, "cancelled")
            } finally {
                done.complete(Unit)
                resumeNext()
            }
        }
    }

    private fun proactiveReport(row: Long?): ProactiveMessage? =
        row?.takeIf { it < 0 }?.let { seq -> leases.firstOrNull { -seq in it.notices }?.proactive }

    private fun watchSent(l: Lease) {
        val message = l.proactive ?: return
        if (message.owner.device == VoiceOrigin.WATCH && !l.proactiveWatchSent) {
            l.proactiveWatchSent = true
            app.proactiveFollow.watchSent(message)
        }
    }

    fun proactiveReportSent(row: Long?) {
        if (row != null && row < 0) leases.firstOrNull { -row in it.notices }?.let(::watchSent)
    }

    fun resumingProactive() = woken?.proactive != null

    internal fun proactiveAttemptWoken(): Boolean = woken?.proactive != null
    internal fun hasWokenTarget(): Boolean = wokenTarget != null

    fun proactiveReportOwner(row: Long?): OutputOwner? = proactiveReport(row)?.owner
    fun proactiveReportBody(row: Long): String? = proactiveReport(row)?.row?.text
    fun proactiveReportCurrent(row: Long?): Boolean {
        if (row != null && row in retiredProactiveReports) return false
        return proactiveReport(row)?.let {
            app.proactiveFollow.firstOfferCurrent(it, ProactiveDeliveryMode.LIVE)
        } ?: true
    }
    private val refreshingReports = mutableSetOf<Long>()

    /** Called at the synchronous provider/Direct handoff. Keep the packet queued while
     * an expired proof is renewed; Main publishes the result to both senders. */
    fun readyProactiveReport(row: Long?): Boolean {
        val message = proactiveReport(row) ?: return row == null || row !in retiredProactiveReports
        val sequence = row ?: return false
        if (!proactiveReportCurrent(sequence)) return false
        if (app.proactiveFollow.sourceCurrent(message)) return true
        if (refreshingReports.add(sequence)) app.mainScope.launch(Dispatchers.Main) {
            try {
                val proven = app.proactiveFollow.verifySource(message)
                val lease = leases.firstOrNull { -sequence in it.notices && it.proactive == message }
                if (lease != null) {
                    if (!proven || !proactiveReportCurrent(sequence)) finishProactive(lease, false, park = true)
                    else controller.inputModeChanged()
                }
            } finally { refreshingReports.remove(sequence) }
        }
        return false
    }

    fun offerProactiveReport(row: Long?): Boolean {
        if (row != null && row in retiredProactiveReports) return false
        val lease = row?.takeIf { it < 0 }?.let { seq -> leases.firstOrNull { -seq in it.notices } } ?: return true
        val message = lease.proactive ?: return true
        return app.proactiveFollow.offer(message, ProactiveDeliveryMode.LIVE, lease.proactiveAudioAttempt)
    }

    fun proactivePacketResult(row: Long?, noEffect: Boolean) {
        val lease = row?.takeIf { it < 0 }?.let { seq -> leases.firstOrNull { -seq in it.notices } } ?: return
        val message = lease.proactive ?: return
        if (noEffect && !lease.proactivePacketAttempted) {
            app.proactiveFollow.releaseOffer(message, lease.proactiveAudioAttempt, audio = true)
        } else if (!noEffect) lease.proactivePacketAttempted = true
    }

    fun armed()=leases.isNotEmpty()
    /** The repository moved [old] to its compression continuation: its debts move, keeping account, device, node and everything owed. Nothing else is ever substituted. */
    fun rekeyed(scope:String,old:String,new:String){
        load(scope)
        var moved=false
        for(l in leases.toList())if(l.scope==scope&&l.session==old){
            moved=true
            val target=l.key.copy(session=new)
            val there=if(l.turnOwed)findTurn(target,l.until,l.turnOrigin,l.source)else find(target)
            if(there==null){l.key=target;l.numberingUnchecked=true}
            else{merge(there,l);leases-=l;if(woken===l)woken=there}
        }
        if(moved)save()
        resumeNext()
    }
    private fun merge(into:Lease,from:Lease){
        into.suppressedThrough=maxOf(into.suppressedThrough,from.suppressedThrough)
        into.suppressionRevision=maxOf(into.suppressionRevision,from.suppressionRevision);into.suppressedRows+=from.suppressedRows
        into.attempting=into.attempting||from.attempting
        into.owed+=from.owed;into.workRows+=from.workRows;into.handed+=from.handed;into.told+=from.told;into.known+=from.known;into.updates+=from.updates
        if (from.updates.any { parked(from, it) }) into.revision++
        into.messageRows.putAll(from.messageRows);into.turnUids+=from.turnUids
        for((uid,c)in from.completions){val old=into.completions[uid];if(old==null)into.completions[uid]=c else{
            old.row=old.row?:c.row;old.suppressed=old.suppressed||c.suppressed
            if(old.suppressed||c.notice==null)old.notice=null
        }}
        into.trimCompletions()
        for ((row, attempts) in from.silentAttempts) into.silentAttempts.merge(row, attempts) { a, b -> maxOf(a, b) }
        into.retryingSilence += from.retryingSilence
        into.notices.putAll(from.notices);into.routing+=from.routing;into.works.putAll(from.works);into.dropped+=from.dropped
        into.returning=into.returning||from.returning;into.returnSeq=maxOf(into.returnSeq,from.returnSeq);into.delegated=into.delegated||from.delegated
        into.through=maxOf(into.through,from.through);into.until=maxOf(into.until,from.until);into.alias=into.alias?:from.alias
        into.numberingUnchecked=true
        for((row,until)in from.turnDeadlines)into.turnDeadlines.merge(row,until){a,b->minOf(a,b)}
        if(from.rangeHigh>0L)into.rangeDeadline=if(into.rangeDeadline==0L)from.rangeDeadline else minOf(into.rangeDeadline,from.rangeDeadline)
        if(from.rangeHigh>into.rangeHigh)into.rangeHigh=from.rangeHigh
        from.rangeLow?.let{into.rangeLow=minOf(into.rangeLow?:it,it)}
    }
    /** Every number in the continuation is below what this debt's cursor or told rows reached: no rule here can say which of its rows are new, and none is made up. The user is told, as this debt can no longer say it. */
    private fun cannotFollow(l:Lease){
        val line="Live can't tell what is new after this conversation was compressed. Read its replies in the conversation"
        addNotice(l,null,"","$line.",line)
        lapse(l)
    }
    fun owesTo(origin:VoiceOrigin,node:String?)=leases.any{
        if (it.proactive == null) it.owes() && ((it.origin==origin&&it.node==node)||target(it).let{out->out.device==origin&&out.node==node&&out.live})
        // While setup publishes the new call before media admission binds its control,
        // the old Watch control must hear that it still has an authorized Live report.
        else it === woken && it.owes() && origin == VoiceOrigin.WATCH && node != null &&
            wokenTarget?.let { out -> out.device == origin && out.node == node && out.live && out == target(it) } == true &&
            authHold != it.scope && app.replyInput.state(it.scope).playable && valid(it, controller.clockNow(), checkOutput = false)
    }
    /** A lease with nothing owed is a newer manual call's to replace; debt is parked. */
    fun newManualCall(){
        val removed = leases.removeAll{it.proactive==null&&!it.owes()}
        LiveStartTiming.after("follow_manual_leases_pruned")
        if(removed)save()
    }
    fun cursor(key:LiveDebtKey)=find(key)?.takeIf{it.hydrated}?.through
    fun retries(scope:String?,session:String):Set<Long> = onCall(scope,session)?.updates?.toSet().orEmpty()
    private fun remember(l:Lease,page:HistoryPage){
        val pending=pendingWorkFor(l)
        for(row in page.messages){
            if(row.final&&row.messageUid.isNotBlank()&&(pending||holds(l,row.rowId)))l.messageRows[row.messageUid]=row.rowId
            if(row.role=="assistant"&&row.received&&!row.final&&!row.hasToolCalls&&!row.silentControl&&l.known.size<256)l.known+=row.rowId
        }
        if(!pending)l.trimTold()
    }
    /** Bind the exact real UID BEFORE row admission. The controller calls this
     * synchronously too: its ordinary onSessionMessages observation is posted. */
    fun observeIdentity(scope:String?,session:String,row:com.rumi.hermesvoice.core.net.HistoryMessage){
        if(!row.final||row.messageUid.isBlank())return
        app.outputHandoff.identity(scope,session,row.rowId,row.messageUid)
        var changed=false
        for(l in leases)if(l.scope==scope&&l.session==session){
            val c=l.completions[row.messageUid]
            if(c==null){
                if(l.turnUids.remove(row.messageUid)){
                    l.messageRows[row.messageUid]=row.rowId
                    oweExact(l,row.rowId);changed=true
                }
                continue
            }
            if(c.row==row.rowId)continue
            c.row=row.rowId;l.messageRows[row.messageUid]=row.rowId
            if(c.notice!=null&&!target(l).live&&!c.suppressed){
                l.notices.remove(c.notice)
                c.notice?.let { seq -> l.silentAttempts.remove(-seq)?.let { l.silentAttempts[row.rowId] = it } }
                l.completions.remove(row.messageUid);l.turnUids.remove(row.messageUid)
                oweExact(l,row.rowId)
                changed=true
                continue
            }
            l.owed.remove(row.rowId);l.workRows.remove(row.rowId);l.known.remove(row.rowId);l.updates.remove(row.rowId)
            if(c.suppressed)l.suppressedRows+=row.rowId
            else if(c.notice==null){l.handed+=row.rowId;l.remembersTelling(row.rowId,pendingWorkFor(l))}
            changed=true
        }
        if(changed)save()
    }
    fun observedUpdate(scope:String?,session:String,row:Long){val l=onCall(scope,session)?:return;if(row<=l.through&&row in l.known)owe(l,row)}
    /** [attached]: this conversation's debt is on the connection that is up. Otherwise it is parked and only gains its cursor. */
    fun bind(key:LiveDebtKey,page:HistoryPage,now:Long,attached:Boolean=true) {
        require(key.session!=null)
        load(key.scope)
        val top=maxOf(page.rawIds.maxOrNull()?:0L,page.messages.maxOfOrNull{it.rowId}?:0L)
        val existing=woken?.takeIf{it.proactive==null&&attached&&it.scope==key.scope&&it.session==key.session}?:find(key)
        val l=existing?:newLease(key,now,true,top).also{it.idle=!attached;it.hungUp=!attached}
        for(row in page.messages)observeIdentity(key.scope,key.session!!,row)
        if(!l.hydrated){l.through=top;l.hydrated=true}
        else if(existing!=null&&l.attempting&&l.following())for(f in page.messages)if(f.final&&l.due(f.rowId)&&mayOwe(l,f.rowId))owe(l,f.rowId)
        remember(l,page)
        if(l!==woken||wokenTarget?.owner==null)l.until=maxOf(l.until,now+app.settings.laterReplyWindowMillis)
        if(attached){l.idle=false;l.attempting=false;l.refused=false;if(l!==woken)l.hungUp=false}
        find(key.copy(session=null))?.let{pending->
            l.notices.putAll(pending.notices);l.routing+=pending.routing;l.works.putAll(pending.works);l.dropped+=pending.dropped
            l.delegated=l.delegated||pending.delegated;l.attemptedNotice=maxOf(l.attemptedNotice,pending.attemptedNotice)
            leases-=pending;if(woken===pending)woken=l
        }
        if(attached)leases.removeAll{it.proactive==null&&it!==l&&it.scope==l.scope&&it.origin==l.origin&&it.node==l.node&&!it.owes()}
        save()
    }
    /** This notice's routing has begun: what is owed about it is held from here, in the call's own identity. */
    fun adopt(key:LiveDebtKey,delegation:String,now:Long){
        load(key.scope)
        val l=find(key)?:newLease(key,now,key.session==null)
        l.idle=false;l.hungUp=false;l.delegated=true;l.until=maxOf(l.until,now+app.settings.laterReplyWindowMillis);l.routing+=delegation;save()
    }
    fun routingDone(delegation:String){for(l in leases.toList())if(l.routing.remove(delegation))settled(l)}
    /** Routing chose this conversation: the work is owed from this moment, before routing is settled, so the debt never passes through zero. */
    fun workBegun(key:LiveDebtKey,work:LiveWork,now:Long,attached:Boolean){
        load(key.scope)
        val l=find(key)?:newLease(key,now,false).also{it.idle=!attached;it.hungUp=!attached}
        if(attached){l.idle=false;l.hungUp=false}
        l.delegated=true;l.alias=work.alias;l.works[work.id]=work;l.until=maxOf(l.until,now+app.settings.laterReplyWindowMillis);save()
    }
    private fun holder(id:String)=leases.firstOrNull{id in it.works}
    fun workAlias(id:String)=holder(id)?.works?.get(id)?.alias
    fun workSentAfter(id:String)=holder(id)?.works?.get(id)?.sentAfter
    /** What this work's session already told, on any of its debts. */
    fun rowsTold(id:String):Set<Long> = holder(id)?.let{l->leases.filter{it.scope==l.scope&&it.session==l.session}.flatMap{it.told+it.handed}.toSet()}.orEmpty()
    /** Only an actually held/told canonical identity in this work's own scoped session may join its rowless completion. */
    fun messageRow(id:String,uid:String):Long?=if(uid.isBlank())null else holder(id)?.let{l->
        leases.asSequence().filter{it.scope==l.scope&&it.session==l.session}.mapNotNull{same->same.messageRows[uid]?.takeIf{holds(same,it)}}.firstOrNull()
    }
    fun workSentAfter(id:String,row:Long){val l=holder(id)?:return;l.works[id]?.sentAfter=row;save()}
    fun workAccepted(id:String,speechRevision:Long=app.replyInput.state().textRevision){val l=holder(id)?:return;l.works[id]?.let{it.accepted=true;it.speechRevision=speechRevision};l.returning=true;l.returnSeq=nextSeq++;save()}
    fun workInCall(scope: String?, session: String, call: String, row: Long) = leases.any { l ->
        l.scope == scope && l.session == session && row !in l.workRows &&
            l.works.values.any { it.call == call && (it.sentAfter == null || row > it.sentAfter!!) }
    }
    /** Observed debt predates the new owner. Keep it on this lease with
     * zero silent attempts, so the fresh manual conversation exception cannot
     * offer it on the old device. Current-call exchanges keep their own protocol. */
    fun deferAttachedRows(scope: String?, session: String?, moved: Boolean, offered: Set<Long>) {
        val l = onCall(scope, session)?.takeUnless { it.idle } ?: return
        val carried = (l.owed + l.updates).filter { row -> row !in l.silentAttempts &&
            (if (row in l.workRows) row !in offered else moved) }
        if (carried.isEmpty()) return
        carried.forEach { l.silentAttempts[it] = 0 }
        save()
    }

    /** The attached manual reader may tell a conversation update whose exact
     * identity is not already known as accepted-work debt or a silent report.
     * The server does not label every final with its causal request. */
    fun conversationRow(scope: String?, session: String?, row: Long): Boolean {
        val l = onCall(scope, session) ?: return false
        return !l.idle && !l.turnOwed && row !in l.workRows && row !in l.silentAttempts &&
            l.rangeLow?.let { row in it..l.rangeHigh } != true && others(l).none { holds(it, row) || it.rangeLow?.let { low -> row in low..it.rangeHigh } == true }
    }
    fun workAdmissionInCall(scope: String?, session: String, call: String, row: Long): Long? =
        onCall(scope, session)?.works?.values?.firstOrNull {
            it.call == call && (it.sentAfter == null || row > it.sentAfter!!)
        }?.admission

    /** A skipped owner-forbidden final is an exact retry, including below the
     * reader's raw frontier. No receipt or automatic failure is implied. */
    fun parkOwnerRow(scope: String?, session: String?, row: Long, uid: String = "") {
        val l = onCall(scope, session) ?: return
        if (row <= l.suppressedThrough || row in l.suppressedRows || row in l.handed || row in l.told ||
            app.outputHandoff.told(app.outputHandoff.identity(scope, session, row))) return
        if (uid.isNotBlank()) l.messageRows[uid] = row
        l.known += row
        if (l.updates.add(row)) l.revision++
        l.workRows += row
        l.silentAttempts.putIfAbsent(row, 0)
        resetAttempt(l)
        save()
    }

    private fun parked(l: Lease, row: Long) = row in l.updates && row in l.workRows && row in l.silentAttempts
    fun parkedRow(scope: String?, session: String?, row: Long) = onCall(scope, session)?.let { parked(it, row) } == true
    fun parkedRows(scope: String?, session: String?): Set<Long> = onCall(scope, session)?.let { l ->
        l.updates.filterTo(HashSet()) { parked(l, it) }
    }.orEmpty()

    fun parkOwnerNotice(seq: Long) {
        val l = leases.firstOrNull { seq in it.notices } ?: return
        if (l.proactive != null) { finishProactive(l, false); return }
        val notice = l.notices.getValue(seq)
        if (!notice.delegationFinal && -seq in l.silentAttempts) return
        notice.delegationFinal = false
        l.silentAttempts.putIfAbsent(-seq, 0)
        resetAttempt(l)
        save()
    }

    /** An attached call excludes this debt from the owner's delivery route.
     * Start its delivery window when that exclusion lifts. */
    private fun renewBlockedRows(l: Lease, now: Long) {
        val rows = (l.owed + l.updates).filter { parked(l, it) || l.silentAttempts[it] == 0 }
        if (rows.isEmpty() && l.notices.keys.none { l.silentAttempts[-it] == 0 }) return
        for (row in rows) l.turnDeadlines[row] = maxOf(l.turnDeadlines[row] ?: 0L, now + VoiceTurnOrchestrator.LATER_DEFER_MAX_MS)
        l.until = maxOf(l.until, now + app.settings.laterReplyWindowMillis)
    }

    fun workMaySpeak(id:String)=holder(id)?.works?.get(id)?.let{it.speechRevision>=app.replyInput.state().textRevision}==true
    /** Suppression keeps subscriptions and accepted-work custody, but consumes no provider ACK.
     * Kept on each lease so a process replacement cannot resurrect pre-TEXT queued debt. */
    fun suppressBefore(revision:Long){
        var changed=false
        for(l in leases.toList())if(l.scope==app.bodyScope()&&l.suppressionRevision<revision&&!atTurnOrigin(l)){
            if (l.proactive != null) { finishProactive(l, played = l.proactivePlayed); continue }
            if(attemptLease===l&&attemptTarget?.live==false)attemptJob?.cancel()
            changed=true
            l.suppressionRevision=revision
            l.suppressedThrough=maxOf(l.suppressedThrough,l.high(),l.through)
            l.suppressedRows+=l.known
            l.owed.clear();l.workRows.clear();l.known.clear();l.updates.clear();l.rangeLow=null;l.rangeHigh=0;l.rangeDeadline=0
            l.notices.clear();l.turnUids.clear();l.dropped=0;controller.noticeSettled(l.alertTag())
            for(c in l.completions.values){c.suppressed=true;c.notice=null;c.row?.let{l.suppressedRows+=it}}
        }
        if(changed)save()
    }
    fun suppressRow(scope:String?,session:String?,row:Long){
        for(l in leases)if(l.scope==scope&&l.session==session&&!atTurnOrigin(l)){
            l.suppressedRows+=row;l.owed.remove(row);l.updates.remove(row);l.workRows.remove(row);l.known.remove(row)
        }
        save()
    }
    /** The work was really cancelled: its session no longer reopens Live for it. A hang-up, navigation or a service Stop never comes here. */
    fun workCancelled(id:String){val l=holder(id)?:return;l.returning=l.works.values.any{it.id!=id&&it.accepted};workSettled(id)}
    /** The sessions whose replies this account's debts are waiting for. */
    fun returnSessions(scope:String?)=leases.filter{it.scope==scope&&(it.returning||it.turnUids.isNotEmpty())&&it.session!=null}.map{it.session!!}.toSet()
    fun workSettled(id:String){val l=holder(id)?:return;l.works.remove(id);settled(l)}
    /** The send ended without its outcome, and the accepted-turn reconciler can still find it. */
    fun workOpen(id:String){val l=holder(id)?:return;l.works[id]?.sending=false;save()}
    /** The send's coroutine is over. If nothing settled it: taken by Hermes, the reconciler owns it; never taken, nothing is outstanding. */
    fun workInterrupted(id:String,accepted:Boolean){val l=holder(id)?:return;if(l.works[id]?.sending!=true)return;if(accepted)workOpen(id) else workSettled(id)}
    /** A delayed completion can name any row already delivered in this session.
     * Keep exact identities across all its devices until those completions settle;
     * never infer delivery from a raw checkpoint (known late finals may precede it).
     * These are IDs only, retained within the existing revocable Follow-for window. */
    private fun pendingWorkFor(l:Lease)=leases.any{it.scope==l.scope&&it.session==l.session&&it.works.isNotEmpty()}
    private fun settled(l:Lease){
        if(l.idle&&l.hungUp&&!l.owes()&&l!==woken)leases-=l
        if(!pendingWorkFor(l))for(same in leases)if(same.scope==l.scope&&same.session==l.session)same.trimTold()
        save()
    }
    /** Its own final on the call that is up, by the row its completion named: owed until that connection acknowledges it. False: another debt of this session already has that row, and one row goes to one device. */
    fun workResult(id:String,row:Long,projectedHere:Boolean,messageUid:String=""):Boolean {
        val l=holder(id)?:return true
        l.works.remove(id)
        // This call's FRAMELESS history ACK can still require result speech; its controller resolves that window.
        val elsewhere=(!projectedHere&&app.outputHandoff.told(app.outputHandoff.identity(l.scope,l.session,row)))||others(l).any{holds(it,row)}
        if(!elsewhere&&l.due(row)){if(row>l.through)l.workRows+=row;owe(l,row)}
        if (!elsewhere && messageUid.isNotBlank() && holds(l,row)) l.messageRows[messageUid]=row
        settled(l);resumeNext()
        return !elsewhere
    }
    /** The outcome of this exact work: [text] is owed as a delivery-tracked notice,
     * a named [row] retains its identity, and the work is settled. A rowless UID
     * retains that custody until its row can bind. False when nothing here holds it any more. */
    fun workTold(id:String,row:Long?,text:String?,human:String?,messageUid:String="",delegation:String?=null,currentText:String?=null):Boolean {
        val l=holder(id)?:return false
        val allowed=workMaySpeak(id)&&!app.replyInput.state().text
        val call=l.works[id]?.call.orEmpty()
        val admission=l.works[id]?.admission
        l.works.remove(id)
        val uid=messageUid.takeIf{it.isNotBlank()}
        val known=uid!=null&&leases.any{it.scope==l.scope&&it.session==l.session&&uid in it.completions}
        if(!allowed){
            if(row!=null)suppressRow(l.scope,l.session,row)
            if(uid!=null&&!known){l.completions[uid]=Completion(null,row,true);l.trimCompletions()}
            settled(l);return true
        }
        // Pending notices, delivery receipts and text suppression retain the same UID custody.
        val identity=app.outputHandoff.identity(l.scope,l.session,row,messageUid)
        val taken=app.outputHandoff.told(identity)||known||(row!=null&&leases.any{it.scope==l.scope&&it.session==l.session&&holds(it,row)})
        val output=target(l)
        if(row!=null&&text!=null&&!taken&&(!output.live||output.device!=l.origin||output.node!=l.node)){
            oweExact(l,row)
            if(uid!=null)l.messageRows[uid]=row
            settled(l);resumeNext()
            return true
        }
        if(row!=null&&!taken&&text==null){l.handed+=row;l.remembersTelling(row,pendingWorkFor(l))}
        if(text!=null&&!taken){
            val seq=addNotice(l,delegation,call,text,human?:text,delegationFinal=delegation!=null,row=row,report=true,workAdmission=admission,currentText=currentText)
            if(seq!=null&&row!=null)l.turnDeadlines.putIfAbsent(row,controller.clockNow()+VoiceTurnOrchestrator.LATER_DEFER_MAX_MS)
            if(uid!=null&&seq!=null){
                l.completions[uid]=Completion(seq,row);l.trimCompletions()
                if(row!=null)l.messageRows[uid]=row
            }
        }
        settled(l);resumeNext()
        return true
    }
    /** An owed fact about delegated work. False when nothing here can hold it (revoked, expired, or another account): the caller says it some other way. */
    fun notice(key:LiveDebtKey,delegation:String,call:String,text:String,human:String,wakeAcknowledgement:Boolean=false):Boolean {
        val l=leases.firstOrNull{delegation in it.routing}?:find(key)?:leases.lastOrNull{it.proactive==null&&it.scope==key.scope&&it.origin==key.origin&&it.node==key.node}?:return false
        addNotice(l,if(delegation.isEmpty())null else delegation,call,text,human,wakeAcknowledgement=wakeAcknowledgement)
        save()
        resumeNext()
        return true
    }
    private fun addNotice(l:Lease,delegation:String?,call:String,text:String,human:String,delegationFinal:Boolean=false,
                          wakeAcknowledgement:Boolean=false,row:Long?=null,report:Boolean=false,workAdmission:Long?=null,currentText:String?=null):Long?{
        if(app.replyInput.state().text)return null
        val beforeDrop=l.dropped
        while(l.notices.values.count{!it.aggregate}>=MAX_NOTICES){
            val oldest=l.notices.values.first{!it.aggregate};l.notices.remove(oldest.seq);l.dropped++
            for(c in l.completions.values)if(c.notice==oldest.seq){c.notice=null;c.suppressed=true}
        }
        val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,call,delegation,text,human,delegationFinal=delegationFinal,wakeAcknowledgement=wakeAcknowledgement,row=row,report=report,workAdmission=workAdmission,currentText=currentText)
        if(l.dropped>beforeDrop){
            // Bounded, never silent: the count is itself owed, and it says where the rest are.
            l.notices.values.firstOrNull{it.aggregate}?.let{l.notices.remove(it.seq)}
            val line=droppedLine(l.dropped);val at=nextSeq++
            l.notices[at]=LiveNotice(at,"",null,"$line Tell the user.",line,aggregate=true)
            controller.continuationPending("Live update saved here, not spoken. $line");controller.noticeUnspoken(l.alertTag(),line)
        }
        return seq
    }
    private fun droppedLine(n:Int)=if(n==1)"1 earlier Live update was not kept; check the conversation for it." else "$n earlier Live updates were not kept; check the conversations for them."
    /** A reopened call hears the lease it was admitted for. A manual call hears its own
     * notices and refused debt targeted to its output device, retaining the original lease. */
    fun noticesFor(scope:String?,origin:VoiceOrigin,node:String?,call:String,reopened:Boolean)=leases.filter{
        it.scope==scope&&!atTurnOrigin(it)&&(it.proactive==null||reopened&&it===woken)&&(if(reopened)it===woken||(wokenTarget?.owner==null&&it.origin==origin&&it.node==node)
            else (it.origin==origin&&it.node==node)||refusedFor(it,origin,node))
    }.flatMap{l->l.notices.values.filter{reopened||it.call==call||refusedFor(l,origin,node)}}.sortedBy{it.seq}
    private fun refusedFor(l:Lease,origin:VoiceOrigin,node:String?)=
        l.refused&&target(l).let{it.device==origin&&it.node==node}&&authHold!=l.scope&&valid(l,controller.clockNow())
    fun noticeSession(seq: Long): String? = leases.firstOrNull { seq in it.notices }?.session
    /** Fixed vocabulary for lab diagnostics; no body, session, event or message identity. */
    fun noticeKind(seq: Long): String {
        val l = leases.firstOrNull { seq in it.notices } ?: return "unknown"
        val notice = l.notices.getValue(seq)
        return when {
            notice.aggregate -> "aggregate"
            l.completions.values.any { it.notice == seq } -> "completion_uid"
            notice.row != null -> "row"
            notice.report -> "result"
            notice.text == ROUTING_RESTART -> "routing_restart"
            notice.wakeAcknowledgement || notice.text.startsWith("Hermes accepted this request for conversation ") ||
                notice.text.startsWith("The caller just said by voice: ") -> "acceptance"
            else -> "status"
        }
    }
    fun noticeIdentity(seq:Long):com.rumi.hermesvoice.phone.PhoneOutputHandoff.Identity? {
        val l=leases.firstOrNull{seq in it.notices}?:return null
        l.proactive?.let { return app.outputHandoff.identity(it.scope, it.session, it.row.rowId, it.row.messageUid) }
        val completion=l.completions.entries.firstOrNull{it.value.notice==seq}
        return app.outputHandoff.identity(l.scope,l.session,completion?.value?.row?:l.notices[seq]?.row,completion?.key.orEmpty())
    }
    fun noticeDelivered(seq:Long, spokenHere:Boolean=true){
        val l=leases.firstOrNull{seq in it.notices}?:return
        if (l.proactive != null) {
            finishProactive(l, played = spokenHere || app.outputHandoff.told(noticeIdentity(seq)), drainOutput = spokenHere)
            return
        }
        for((uid,c)in l.completions.toMap()){
            if(c.notice!=seq)continue
            l.turnUids.remove(uid)
            if(spokenHere)c.notice=null else l.completions.remove(uid)
            c.row?.let{row->
                l.owed.remove(row);l.workRows.remove(row);l.known.remove(row);l.updates.remove(row)
                l.handed+=row;if(spokenHere)l.remembersTelling(row,pendingWorkFor(l))
            }
        }
        val notice=l.notices.remove(seq)
        l.silentAttempts.remove(-seq)
        l.retryingSilence.remove(-seq)
        notice?.row?.let{row->
            l.workRows.remove(row);l.owed.remove(row);l.known.remove(row);l.updates.remove(row)
            l.handed+=row;if(spokenHere)l.remembersTelling(row,pendingWorkFor(l))
        }
        if(notice?.aggregate==true)l.dropped=0
        if(l.notices.isEmpty())controller.noticeSettled(l.alertTag())
        settled(l)
    }
    /** A reopened connection with no conversation to bind is connected as it stands. */
    fun connected(){woken?.let{it.idle=false;it.attempting=false;it.refused=false}}
    /** What a failed reopen saved by row, for the user's Talk on this device: its conversation and the rows to read. */
    fun refusedRows(scope:String?,origin:VoiceOrigin,node:String?)=leases.filter{
        it.scope==scope&&!it.turnOwed&&refusedFor(it,origin,node)&&it.session!=null&&(it.owed.isNotEmpty()||it.updates.any{row->parked(it,row)})
    }.map{it.key}
    fun rowsOwed(key:LiveDebtKey)=find(key)?.let{it.owed + it.updates.filter { row -> parked(it,row) }}.orEmpty()
    /** A saved row told by the user's Talk as text; it stays this debt's until observed output. */
    fun rowAsNotice(key:LiveDebtKey,row:Long,text:String,human:String){
        val l=find(key)?:return
        if(!l.owed.remove(row)&&row !in l.updates)return
        l.updates.remove(row);l.known.remove(row)
        val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,"",null,text,human,row=row,report=true);l.silentAttempts.remove(row)?.let{l.silentAttempts[-seq]=it};save()
    }
    /**
     * The media ended before this report's output. A fresh automatic call
     * gets one further try; after two silent automatic calls the exact report
     * remains in canonical history and gets the existing unplayed alert.
     * No told receipt or handed row is manufactured.
     */
    fun reportUnspoken(scope: String?, session: String?, row: Long, automatic: Boolean, offered: Boolean) {
        val l = (if (row < 0) leases.firstOrNull { -row in it.notices } else onCall(scope, session)) ?: return
        if (l.proactive != null) { finishProactive(l, false); return }
        l.retryingSilence.remove(row)
        if (row > 0 && (row in l.suppressedRows || row <= l.suppressedThrough ||
                app.outputHandoff.told(app.outputHandoff.identity(scope, session, row)))) return
        if (row > 0) oweExact(l, row)
        val attempts = (l.silentAttempts[row] ?: 0) + if (automatic) 1 else 0
        if (attempts < MAX_SILENT_AUTOMATIC_CALLS) {
            l.silentAttempts[row] = attempts
            resetAttempt(l)
            save()
            return
        }

        val output = target(l)
        app.outputHandoff.decision(output.device, "text", l.source, "no_output")
        app.outputHandoff.result(output.device, "text", false, "no_output")
        val notice = if (row < 0) l.notices.remove(-row) else null
        if (notice?.aggregate == true) l.dropped = 0
        val canonicalRow = if (row > 0) row else notice?.row
        if (canonicalRow != null) {
            l.suppressedRows += canonicalRow
            l.owed.remove(canonicalRow)
            l.updates.remove(canonicalRow)
            l.known.remove(canonicalRow)
            l.workRows.remove(canonicalRow)
        }
        for ((uid, completion) in l.completions) if (row < 0 && completion.notice == -row) {
            completion.notice = null
            completion.suppressed = true
            l.turnUids.remove(uid)
            completion.row?.let { l.suppressedRows += it }
        }
        l.silentAttempts.remove(row)
        // The exhausted report held the ordering barrier on this call. Other
        // reports included in its admission watermark may never have been sent.
        if (offered) resetAttempt(l)
        save()
        if (l.notices.isEmpty() && l.owed.isEmpty() && l.updates.isEmpty() && l.rangeHigh == 0L)
            controller.noticeSettled(l.alertTag())
        val text = notice?.human ?: "A reply from ${l.alias ?: "a conversation"} is saved in that conversation"
        // Use a report-specific unplayed alert, so a different report settling
        // on this lease cannot remove it. Retain the original lease/session key.
        controller.noticeUnspoken("${l.alertTag()}-unplayed-$row", text)
        app.mainScope.launch(Dispatchers.Main) {
            controller.continuationPending("Late answer saved. $text")
        }
    }

    /** Charge a silent retry that failed during setup or before its report reached media. */
    private fun finishSilentRetry(l: Lease, output: Target): Boolean {
        val remaining = l.retryingSilence.toList()
        for (row in remaining) {
            val owed = if (row < 0) -row in l.notices else
                row in l.owed || row in l.updates || l.rangeLow?.let { row in it..l.rangeHigh } == true
            if (owed) {
                app.outputHandoff.result(output.device, "live", false, "no_output")
                reportUnspoken(l.scope, l.session, row, automatic = true, offered = false)
            }
        }
        l.retryingSilence.clear()
        return remaining.isNotEmpty()
    }

    /**
     * A media call ended. Live OFF and [PRESERVING] ends keep what is owed; a hang-up with nothing owed leaves nothing behind. [SILENT] ends left the account, so nothing of it is shown. Any other end
     * took the authority away, and what was owed is told as text first.
     */
    fun ended(kind:String,wasActive:Boolean,liveOff:Boolean){
        if(kind in SILENT){forgetEverything();return}
        if(kind==AUTH){quarantine();return}
        if(!liveOff&&kind !in PRESERVING&&kind!="fence"){revoke();return}
        if(liveOff&&controller.callOrigin()==VoiceOrigin.PHONE&&limitIdlePhoneFollows())forgetIfEmpty()
        if(!wasActive){app.mainScope.launch(Dispatchers.Main){resumeNext()};return}
        val w=woken
        val unbound = w?.attempting == true
        val refusedDestination = kind == "resume_refused"
        if (w != null) {
            if (!liveOff && kind != "handoff" && !refusedDestination) wokenTarget?.let { finishSilentRetry(w, it) }
            else w.retryingSilence.clear()
            if (refusedDestination) watermark(w)
        }
        if(w!=null&&(liveOff||kind=="handoff"))resetAttempt(w)
        if (unbound && w != null && controller.state.value.ready) {
            if (kind != "handoff") w.hungUp = kind != "idle"
            if (!w.owes() && (kind != "idle" || w.session == null)) leases -= w
        }
        woken=null;wokenTarget=null;w?.attempting=false
        if(kind=="fence"&&w!=null&&w in leases&&!w.carriesWork()){lapse(w);app.mainScope.launch(Dispatchers.Main){resumeNext()};return}
        val attached=leases.filter{!it.idle}
        for(l in attached){
            if(!l.owes()&&(kind!="idle"||l.session==null)){leases-=l;continue}
            l.idle=true;l.attempting=false
            if(kind!="handoff")l.hungUp=kind!="idle"
            if (!controller.automaticCall && app.outputHandoff.current()?.let { it != app.outputHandoff.outputDevice(controller.callOrigin(), controller.callNode()) } == true)
                renewBlockedRows(l, controller.clockNow())
        }
        save()
        // After the end's own status: the fallback's is the one that stays.
        app.mainScope.launch(Dispatchers.Main){
            if (!liveOff && kind != "handoff" && w != null && w in leases) {
                // An unbound saved notice may already have spoken. The remaining
                // debt and its watermark decide retry/fallback, independently of bind.
                val hasRows = w.high() > w.through || w.updates.isNotEmpty()
                if (refusedDestination && (hasRows || w.notices.isNotEmpty())) fallback(w, reason = "unavailable")
                else if (((unbound && hasRows) || w.notices.isNotEmpty()) && (!w.isDue() || !valid(w, controller.clockNow()))) fallback(w)
            }
            for(l in attached)if(l in leases&&l!==w&&l.notices.isNotEmpty()&&l.noticeHigh()<=l.attemptedNotice)fallback(l)
            resumeNext()
        }
    }
    /** R146 F11: the account's session was rejected while it is still signed in. Nothing is forgotten or told away: what is owed stays as
     *  it is, and nothing reopens Live (no capture, media or submission) until a call proves authority again ([authorityRevalidated]). */
    private fun quarantine(){
        val scope=app.bodyScope()?.also{load(it)}
        for(l in leases.toList()){
            if(l.idle)continue
            if(!l.owes()){leases-=l;continue}
            l.idle=true;l.attempting=false;l.hungUp=true
        }
        woken?.let { it.attempting = false; it.retryingSilence.clear() }
        woken=null;wokenTarget=null;authHold=scope
        runCatching{app.localStore.putString(AUTH_HOLD_KEY,scope.orEmpty())}
        save()
    }
    /** R146 F11: a call of [scope] read its complete fresh catalogue: the account's authority is proven again and the kept debts may reopen. */
    fun authorityRevalidated(scope:String?){
        if(scope==null||authHold!=scope)return
        authHold=null;runCatching{app.localStore.putString(AUTH_HOLD_KEY,"")}
        for(l in leases)if(l.scope==scope)resetAttempt(l)
    }
    /** A real revocation with the account unchanged: what was owed stays readable, and nothing reopens. */
    fun revoke(){app.bodyScope()?.let{load(it)};for(l in leases.toList())lapse(l,revoked=true);woken=null;wokenTarget=null;forgetIfEmpty()}
    fun revokeOrigin(origin: VoiceOrigin) {
        for (l in leases.toList()) {
            if (l.origin != origin) continue
            if (l.proactive != null) finishProactive(l, l.proactivePlayed, park = true)
            else lapse(l, revoked = true)
        }
        if (woken?.origin == origin) woken = null
        if (woken == null) wokenTarget = null
        forgetIfEmpty()
        app.mainScope.launch(Dispatchers.Main) { resumeNext() }
    }
    /** The account is gone: nothing of it stays or is shown, except that a request was not sent. */
    private fun forgetEverything(){
        // Sign-out ends the call more than once: what the first end said stays.
        if(forgotten&&leases.isEmpty())return
        forgotten=true
        authHold=null;runCatching{app.localStore.putString(AUTH_HOLD_KEY,"")}
        val unsent=leases.any{unsent(it)}
        attemptJob?.cancel();leases.forEach{if(it.proactive!=null)retireProactiveReport(it);it.proactiveDone?.complete(Unit)};leases.clear();woken=null;wokenTarget=null;expiry?.cancel();expiry=null;forget();controller.sessionFeedsChanged();controller.noticeSettled(null)
        if(unsent){controller.continuationPending(NOT_SUBMITTED);controller.noticeUnspoken("live-unsent",NOT_SUBMITTED)}
    }
    private fun unsent(l:Lease)=l.routing.isNotEmpty()||l.works.values.any{it.sending&&!it.accepted}
    /** A service Stop or the later-reply toggle: only a follow with no delegated work ends. */
    fun dropFollows(){for(l in leases.toList())if(l.turnOwed)lapse(l);if(leases.removeAll{it.proactive==null&&!it.carriesWork()&&it!==woken})save() else forgetIfEmpty()}
    private fun forgetIfEmpty(){if(leases.isEmpty()){expiry?.cancel();expiry=null;forget();controller.sessionFeedsChanged()}else save()}
    /** Ordinary navigation takes no delegated debt away. A context-only follow, which owes nobody a delegated result, ends with the screen it belonged to. */
    fun navigated():Boolean {
        leases.removeAll{it.proactive==null&&!it.carriesWork()&&!(it.delegated&&it===woken)}
        save()
        return woken?.let{it in leases}==true
    }
    /** The Watch moved on with nothing owed to its control. */
    fun watchNavigated(node:String){if(leases.removeAll{it.proactive==null&&it.origin==VoiceOrigin.WATCH&&it.node==node&&!it.carriesWork()&&!(it.delegated&&it===woken)})save()}
    fun routedOpened(session:String){for(l in leases)if(l.proactive==null&&!l.idle)l.routed=session}
    fun watchLiveOff(node:String){
        val scope=app.bodyScope()?:return
        load(scope)
        for(l in leases.toList())if(l.proactive==null&&l.scope==scope&&l.origin==VoiceOrigin.WATCH&&l.node==node){
            discardUnsentRouting(l)
            limitIdleFollow(l)
        }
        forgetIfEmpty()
    }
    private fun limitIdleFollow(l:Lease):Boolean {
        if(!l.idle)return false
        val changed=!l.hungUp
        l.hungUp=true
        return if(!l.owes()&&l!==woken)leases.remove(l) else changed
    }
    private fun limitIdlePhoneFollows():Boolean {
        val scope=app.liveBodyScope()
        var changed=false
        for(l in leases.toList())if(l.proactive==null&&l.scope==scope&&l.origin==VoiceOrigin.PHONE&&limitIdleFollow(l))changed=true
        return changed
    }
    private fun discardUnsentRouting(l:Lease){
        if(!unsent(l))return
        controller.continuationPending(NOT_SUBMITTED);controller.noticeUnspoken(l.alertTag(),NOT_SUBMITTED)
        l.routing.clear()
    }
    fun settingsChanged(modeChanged:Boolean=false){
        app.bodyScope()?.let{load(it)}
        for(l in leases.toList())if(l.proactive==null&&!app.settings.watchSettings().liveEnabled(l.origin)){
            if(app.outputHandoff.current()==null&&l.turnOrigin==null){lapse(l);continue}
            discardUnsentRouting(l)
        }
        if(!app.settings.watchSettings().phoneLiveEnabled)limitIdlePhoneFollows()
        outputChanged(modeChanged,modeOnly=true)
        forgetIfEmpty()
    }
    /** A new final of a followed session is that session's reply: it is owed by its row, to this session's return target. It settles no work: a work is settled by its own completion. */
    fun page(scope:String,page:HistoryPage,now:Long){
        for(row in page.messages)observeIdentity(scope,page.sessionId,row)
        var any=false
        for(l in leases.toList())if(scope==l.scope&&page.sessionId==l.session&&l.hydrated){
            any=true
            if(app.replyInput.state(app.liveBodyScope()).text&&!atTurnOrigin(l)){
                l.suppressedThrough=maxOf(l.suppressedThrough,page.rawIds.maxOrNull()?:0L,page.messages.maxOfOrNull{it.rowId}?:0L)
                l.owed.clear();l.workRows.clear();l.known.clear();l.updates.clear();l.rangeLow=null;l.rangeHigh=0;l.rangeDeadline=0
                continue
            }
            if(l.numberingUnchecked&&page.rawIds.isNotEmpty()){
                l.numberingUnchecked=false
                if(page.rawIds.maxOrNull()!!<maxOf(l.through,l.handed.maxOrNull()?:0L,l.told.maxOrNull()?:0L)){cannotFollow(l);continue}
            }
            for(f in page.messages)if(f.final){
                if(app.outputHandoff.told(app.outputHandoff.identity(scope,l.session,f.rowId,f.messageUid))){
                    l.owed.remove(f.rowId);l.updates.remove(f.rowId);l.workRows.remove(f.rowId)
                    continue
                }
                if(l.following()&&l.due(f.rowId)&&mayOwe(l,f.rowId))owe(l,f.rowId)
                else if(l.idle&&f.rowId>l.through&&l.high()<=l.through&&l.updates.isEmpty())l.through=f.rowId
            }
            remember(l,page)
        }
        if(any)save()
        resumeNext()
    }
    private fun others(l:Lease)=leases.filter{it!==l&&it.scope==l.scope&&it.session==l.session}
    /** This debt owes this row, has it on its way, or told it. */
    private fun holds(l:Lease,row:Long)=row in l.suppressedRows||row in l.owed||row in l.updates||row in l.handed||row in l.told||l.notices.values.any{it.row==row}||l.completions.values.any{it.row==row}
    private fun returnTarget(scope:String?,session:String?)=leases.filter{it.scope==scope&&it.session==session&&it.returning}.maxByOrNull{it.returnSeq}
    /** One row goes to one device: not one another debt holds, and only to the session's newest return target. It does not wait for any work's completion: a session's reply needs no task to answer. */
    private fun mayOwe(l:Lease,row:Long):Boolean{
        if(app.outputHandoff.told(app.outputHandoff.identity(l.scope,l.session,row))||others(l).any{holds(it,row)})return false
        val target=returnTarget(l.scope,l.session)
        return target==null||target===l
    }
    private fun owe(l:Lease,id:Long){
        val deadline=controller.clockNow()+VoiceTurnOrchestrator.LATER_DEFER_MAX_MS
        if(id<=l.through){if(id in l.known&&l.updates.add(id)){l.revision++;l.turnDeadlines.putIfAbsent(id,deadline)};return}
        if(id in l.owed||id in l.updates)return
        if(l.owed.size<WINDOW){l.owed+=id;l.turnDeadlines.putIfAbsent(id,deadline)}
        else {
            if(l.rangeDeadline==0L)l.rangeDeadline=deadline
            l.rangeLow=minOf(l.rangeLow?:id,id);l.rangeHigh=maxOf(l.rangeHigh,id)
        }
    }
    fun capacity(scope:String?,session:String?,row:Long,pending:Set<Long>):Boolean {
        if(row<0)return true // a notice, not a row
        val l=onCall(scope,session)?:return pending.size<WINDOW
        return row in l.handed || row in pending || l.handed.size+pending.count{it !in l.handed}<WINDOW
    }
    fun alreadyHanded(scope:String?,session:String,row:Long)=onCall(scope,session)?.let{row<=it.suppressedThrough||row in it.suppressedRows||(row<=it.through&&row !in it.updates)||row in it.handed}==true
    /** A row owed to this connection's own debt is told. One another device's or call's work named is that debt's alone, and a session's replies go to its newest return target. */
    fun rowRule(scope:String?,session:String,row:Long):LiveRowRule {
        val mine=onCall(scope,session)
        if(app.outputHandoff.told(app.outputHandoff.identity(scope,session,row)))return LiveRowRule.SKIP
        if(wokenTarget?.owner!=null&&woken!=null&&mine!=null&&mine===woken&&!mine.following()&&
            row !in mine.owed&&row !in mine.updates&&!(mine.rangeLow?.let{row in it..mine.rangeHigh}?:false))return LiveRowRule.SKIP
        if(mine?.idle==true&&target(mine).owner!=null&&holds(mine,row))return LiveRowRule.SKIP
        if(leases.any{it.scope==scope&&it.session==session&&(it.completions.values.any{c->c.row==row}||it.notices.values.any{n->n.row==row})})return LiveRowRule.SKIP
        if(mine!=null&&(row<=mine.suppressedThrough||row in mine.suppressedRows))return LiveRowRule.SKIP
        if(mine!=null&&(row in mine.owed||row in mine.updates))return LiveRowRule.TELL
        val same=leases.filter{it.scope==scope&&it.session==session}
        if(same.any{it!==mine&&holds(it,row)})return LiveRowRule.SKIP
        val target=returnTarget(scope,session)
        if(target!=null&&target!==mine)return LiveRowRule.SKIP
        return LiveRowRule.TELL
    }
    /** This connection's delivery settles this connection's debt, and no other device's. */
    fun handed(scope:String?,session:String?,row:Long,spokenHere:Boolean=true){
        val l=onCall(scope,session)?:return
        if(spokenHere)l.remembersTelling(row,pendingWorkFor(l))
        l.silentAttempts.remove(row)
        l.retryingSilence.remove(row)
        l.known.remove(row);l.updates.remove(row)
        l.owed.remove(row);l.workRows.remove(row)
        if(row>l.through)l.handed+=row
        if(l.owed.isEmpty()&&l.notices.isEmpty())controller.noticeSettled(l.alertTag())
        settled(l)
    }
    /** Only ordered delivery PLUS final settlement may advance this raw frontier, and only this connection's. */
    fun checkpoint(scope:String?,session:String,through:Long){
        val l=onCall(scope,session)?.takeIf{it.hydrated&&through>=it.through}?:return
        l.through=through;l.owed.removeIf{it<=through};l.handed.removeIf{it<=through};l.workRows.removeIf{it<=through&&it !in l.updates}
        if(l.rangeHigh<=through){l.rangeLow=null;l.rangeHigh=0;l.rangeDeadline=0}
        else if(l.rangeLow!=null)l.rangeLow=maxOf(l.rangeLow!!,through+1)
        save()
    }
    /** The app became visible: the Follow-for window is checked, and each debt gets one more attempt, because admission may succeed now. New debt is what earns another. */
    fun foreground(){
        for(l in leases){
            if(!l.idle||!(l.high()>l.through||l.notices.isNotEmpty()||l.updates.isNotEmpty()))continue
            val state="${l.high()}/${l.noticeHigh()}/${l.revision}"
            if(l.foregroundTried==state)continue
            l.foregroundTried=state;l.attemptedHigh=0;l.attemptedRevision=-1;l.attemptedNotice=0
        }
        resumeNext()
    }
    /** The Follow-for window of a parked debt ended: what it held is told once, and it is gone. */
    private fun sweep(now:Long,atTurnOriginOnly:Boolean=false){
        var lapsed=false
        for(l in leases.toList())if(now>=l.until&&l!==woken&&l.idle&&(!atTurnOriginOnly||atTurnOrigin(l))){lapse(l);lapsed=true}
        if(lapsed)forgetIfEmpty()
    }
    /** One timer to the next window's end, so that saved notices are told when it passes. It is no polling and no activity, and only a change arms it again. */
    private fun schedule(now:Long){
        expiry?.cancel();expiry=null
        val next=leases.filter{it.idle}.minOfOrNull{it.until}?:return
        expiry=app.mainScope.launch{delay((next-now).coerceAtLeast(1000L));expiry=null;sweep(controller.clockNow())}
    }
    private fun resumeNext(){
        val scope=app.liveBodyScope()
        if(authHold!=null&&authHold==scope)return
        val audioAllowed=controller.sessionAudioAllowed()
        if(controller.active||attemptLease!=null||(!audioAllowed&&leases.none{atTurnOrigin(it)||it.proactive!=null}))return
        val now=controller.clockNow()
        sweep(now,atTurnOriginOnly=!audioAllowed)
        for(l in leases.toList()){
            if(!l.idle||!l.isDue()||l.scope!=scope)continue
            val original = l.proactive
            if (original != null && l.proactiveMode == null) {
                val latest = app.proactiveFollow.latest(original)
                if (latest != original) { finishProactive(l, false); continue }
                l.proactive = latest
                val device = latest.owner.device
                val node = if (device == VoiceOrigin.WATCH) app.outputHandoff.knownNode(latest.owner)
                    ?: l.node?.takeIf(latest.owner::matches) else null
                l.key = LiveDebtKey(latest.scope, null, device, node)
            }
            val output=target(l)
            val proactive = l.proactive
            if (proactive != null) {
                val mode = app.proactiveFollow.mode(proactive)
                if (mode == ProactiveDeliveryMode.SILENT || mode == ProactiveDeliveryMode.NOTIFICATION) {
                    l.proactiveMode = mode
                    finishProactive(l, played = false)
                    continue
                }
            }
            if(!output.atTurnOrigin&&!audioAllowed)continue
            if(output.owner==null&&!output.live)continue
            if(output.atTurnOrigin&&!ownTurnReply(l,output)&&!app.laterConsent.enabled&&app.headset.output()==null)continue
            if(!valid(l,now)){
                if(l.carriesWork()){watermark(l);fallback(l,output,"policy")}else lapse(l)
                continue
            }
            if(output.live&&output.device==VoiceOrigin.WATCH&&!controller.canReopenWatch(output.node)){
                watermark(l);fallback(l,output,"watch_unavailable");continue
            }
            attempt(l,output);return
        }
    }
    private fun watermark(l:Lease){l.attemptedHigh=l.high();l.attemptedRevision=l.revision;l.attemptedNotice=l.noticeHigh()}
    private fun attempt(l:Lease,output:Target){
        val before=Triple(l.attemptedHigh,l.attemptedRevision,l.attemptedNotice)
        attemptLease=l;attemptTarget=output;l.attempting=true;watermark(l)
        var started=false
        var retry=false
        var verified=false
        val job=app.mainScope.launch(start=CoroutineStart.LAZY) {
            try {
                l.session?.let{app.wiring().core.sessions.requireDeliverable(it)}
                verified=true
                if(l !in leases||!l.attempting)return@launch
                if(!authorizes(l)||!l.idle||controller.active||target(l)!=output){
                    l.attemptedHigh=before.first;l.attemptedRevision=before.second;l.attemptedNotice=before.third
                    return@launch
                }
                val proactive = l.proactive
                if (proactive != null) {
                    if (!app.proactiveFollow.verifySource(proactive)) {
                        finishProactive(l, false)
                        return@launch
                    }
                    val mode = app.proactiveFollow.mode(proactive)
                    l.proactiveMode = mode
                    if (mode == ProactiveDeliveryMode.TTS) {
                        val current = { authorizes(l) && target(l) == output && !controller.active &&
                            app.proactiveFollow.firstOfferCurrent(proactive, mode) && app.proactiveFollow.mode(proactive) == mode }
                        val sink = app.outputHandoff.target(proactive.owner, output.node) { watchSent(l) }
                        val played = app.wiring().core.orchestrator.speakFollowup(sink, proactive.session, proactive.row.rowId,
                            proactive.row.text, current, (l.until-controller.clockNow()).coerceAtLeast(0),
                            strictDevice = true, offer = { app.proactiveFollow.offer(proactive, mode, l.proactiveAudioAttempt) },
                            firstClipRefused = { app.proactiveFollow.releaseOffer(proactive, l.proactiveAudioAttempt, audio = true) },
                            proactiveBodyScope = proactive.scope, proactiveGeneration = proactive.generation,
                            revalidateBeforeClip = {
                                (proactive.owner.device != VoiceOrigin.WATCH ||
                                    withTimeoutOrNull(5_000) { app.publishProactiveAuthority(proactive.scope) } == true) &&
                                    app.proactiveFollow.verifySource(proactive)
                            }) { l.proactivePlayed = true }
                        finishProactive(l, played || l.proactivePlayed)
                        return@launch
                    }
                    if (mode != ProactiveDeliveryMode.LIVE) { finishProactive(l, false); return@launch }
                }
                if(!output.live){speakRows(l,output){retry=true};return@launch}
                app.outputHandoff.decision(output.device,"live",l.source,"ready")
                woken=l;wokenTarget=output
                l.retryingSilence.addAll(l.silentAttempts.filterValues { it > 0 }.keys)
                // A private lease checks its output until Started, after the route has been bound.
                started=controller.resumeFromIdle(l.session,output.device,output.node){authorizes(l, checkOutput = !controller.state.value.started) && target(l) == output}
                if(!started&&woken===l){
                    val exhausted = finishSilentRetry(l, output)
                    woken=null;wokenTarget=null
                    if (!exhausted || l.owed.isNotEmpty() || l.updates.isNotEmpty() || l.notices.isNotEmpty()) fallback(l,output,"reopen")
                }
            }catch(c:CancellationException){
                if (l.proactive != null && l in leases && l.proactiveMode == ProactiveDeliveryMode.TTS) finishProactive(l, l.proactivePlayed)
                throw c
            }
            catch(error:Exception){if(l in leases){
                val terminal = !verified && ReadRetryClassifier.transientCause(error) == null
                val exhausted = if (woken === l && !terminal) finishSilentRetry(l, output) else false
                woken=null;wokenTarget=null
                if (!exhausted || l.owed.isNotEmpty() || l.updates.isNotEmpty() || l.notices.isNotEmpty()) fallback(l,output,"unavailable")
            }}
            finally {
                if(attemptLease===l){attemptLease=null;attemptJob=null;attemptTarget=null}
                if(!started){
                    l.attempting=false
                    if(retry&&target(l)==output){
                        // A claim or input hold can clear at the next trigger. Avoid retrying it in this loop.
                        l.attemptedHigh=0;l.attemptedRevision=-1
                    }else app.mainScope.launch(Dispatchers.Main){resumeNext()}
                }
            }
        }
        attemptJob=job;job.start()
    }

    private fun ownTurnReply(l:Lease,output:Target)=output.atTurnOrigin&&l.source=="turn_reply"

    private suspend fun speakRows(l:Lease,output:Target,retry:()->Unit){
        val session=l.session
        for(notice in l.notices.values.toList()){
            val completion=l.completions.entries.firstOrNull{it.value.notice==notice.seq}
            val row=notice.row?:completion?.value?.row?:continue
            l.notices.remove(notice.seq)
            if(completion!=null){l.completions.remove(completion.key);l.turnUids.remove(completion.key)}
            oweExact(l,row)
        }
        if(l.notices.isNotEmpty())fallback(l,output,"notice")
        if(session==null||(!l.rowsDue()&&l.high()<=l.through&&l.updates.isEmpty()))return
        val own=ownTurnReply(l,output)
        if(!own&&!app.laterConsent.enabled&&app.headset.output()==null){
            if(!output.atTurnOrigin)fallback(l,output,"consent")
            return
        }
        val owner=output.owner?:return
        val handoff=app.outputHandoff
        val current={authorizes(l)&&target(l)==output&&!controller.active}
        val node=if(output.device==VoiceOrigin.WATCH&&app.headset.output()==null)output.node?:handoff.watchNode(owner) else output.node
        if(!current())return retry()
        if(output.device==VoiceOrigin.WATCH&&node==null&&app.headset.output()==null){
            fallback(l,output,"watch_unavailable");return
        }
        val sink=handoff.playback(owner,node)
        val sessions=app.wiring().core.sessions
        val found=java.util.TreeMap<Long,HistoryMessage>()
        var offset=0
        val low=minOf(l.owed.firstOrNull()?:Long.MAX_VALUE,l.rangeLow?:Long.MAX_VALUE,l.updates.firstOrNull()?:Long.MAX_VALUE)
        while(current()){
            val page=sessions.history(session,30,offset)
            for(row in page.messages)if(row.final&&(row.rowId in l.owed||row.rowId in l.updates||
                (l.rangeLow?.let{row.rowId in it..l.rangeHigh}==true&&l.due(row.rowId)&&mayOwe(l,row.rowId))))found[row.rowId]=row
            if(page.returned<30||page.rawIds.isEmpty()||page.rawIds.any{it<=low})break
            offset+=page.returned
        }
        if(!current())return retry()
        for(row in found.values){
            if(!current())return retry()
            val id=handoff.identity(l.scope,session,row.rowId,row.messageUid)
            val token=Any()
            if(!handoff.told(id)){
                val now=controller.clockNow()
                val limit=(l.turnDeadlines[row.rowId]?:l.rangeDeadline.takeIf{it>0}?:now+VoiceTurnOrchestrator.LATER_DEFER_MAX_MS)-now
                if(limit<=0L){fallback(l,output,"deadline");continue}
                if(!handoff.claim(id,token)){retry();continue}
                val device=if(app.headset.output()==null)output.device else VoiceOrigin.PHONE
                handoff.decision(device,"turn",l.source,"ready")
                var heard=false
                try {
                    heard=app.wiring().core.orchestrator.speakFollowup(sink,session,row.rowId,row.text,current,limit,ownReply=own){
                        heard=true;handoff.heard(id,token)
                    }||heard
                    if(!heard){if(!current())return retry();fallback(l,output,"unplayed");continue}
                    if(!own)app.laterReplies.value="Later reply played on the ${if(device==VoiceOrigin.WATCH)"Watch" else "phone"}"
                } finally {
                    handoff.release(id,token)
                    handoff.result(device,"turn",heard,if(heard)"played" else if(!current())"changed" else "unplayed")
                }
            }
            l.owed.remove(row.rowId);l.workRows.remove(row.rowId);l.updates.remove(row.rowId);l.known.remove(row.rowId)
            l.remembersTelling(row.rowId,pendingWorkFor(l))
            if(row.rowId>l.through)l.handed+=row.rowId
            settled(l)
        }
        if(l in leases&&found.isNotEmpty()&&found.values.all{handoff.told(handoff.identity(l.scope,session,it.rowId,it.messageUid))}&&
            l.rangeHigh>0&&found.lastKey()>=l.rangeHigh){l.rangeHigh=0;l.rangeLow=null;l.rangeDeadline=0;settled(l)}
        if(found.isEmpty()&&(l.owed.isNotEmpty()||l.updates.isNotEmpty()))fallback(l,output,"history")
        if(l.owed.isEmpty()&&l.notices.isEmpty()&&l.updates.isEmpty()&&l.rangeHigh==0L)controller.noticeSettled(l.alertTag())
    }
    private fun told(l:Lease):String?{
        val real=l.notices.values.filter{!it.aggregate}
        val latest=real.lastOrNull()?.human?:l.notices.lastEntry()?.value?.human?:return null
        val head=if(real.size>1)"${real.size} Live updates saved here, not spoken. Latest: $latest" else "Live update saved here, not spoken: $latest"
        return if(l.dropped>0)"$head. ${droppedLine(l.dropped)}" else head
    }
    /** The one place a reopen that did not happen ends: the debt stays, and the user reads what was not spoken. */
    private fun fallback(l:Lease,output:Target=target(l),reason:String="reopen"){
        if (l.proactive != null) { finishProactive(l, l.proactivePlayed); return }
        app.outputHandoff.decision(output.device,"text",l.source,reason)
        app.outputHandoff.result(output.device,"text",false,reason)
        l.refused=true;save()
        val notices=told(l)
        val hasRows=l.owed.isNotEmpty()||l.updates.isNotEmpty()||l.rangeHigh>0
        val saved=listOfNotNull("Late answer saved.".takeIf{notices==null||hasRows},notices?.let{"$it."}).joinToString(" ")
        controller.continuationPending(if(output.live)"$saved Live could not start; allow the output device's access and use Talk to continue." else saved)
        if(notices!=null)controller.noticeUnspoken(l.alertTag(),notices)
        else if(hasRows)controller.noticeUnspoken(l.alertTag(),"A reply from ${l.alias?:"a conversation"} is saved in that conversation")
    }
    /** This debt can no longer reopen Live: what it held is told as text, on this account only, before it goes. */
    private fun lapse(l:Lease,revoked:Boolean=false){
        if (l.proactive != null) { finishProactive(l, l.proactivePlayed); return }
        val offeredRow = revoked && onCall(l.scope, l.session) === l &&
            controller.offeredUnspokenRows(l.scope, l.session).any { row ->
                row in l.owed || row in l.updates || l.rangeLow?.let { row in it..l.rangeHigh } == true
            }
        if(attemptLease===l)attemptJob?.cancel()
        leases-=l;if(woken===l){woken=null;wokenTarget=null}
        if(app.bodyScope()!=l.scope)return
        val silent = l.silentAttempts.isNotEmpty()
        if (silent) {
            val output = target(l)
            app.outputHandoff.decision(output.device, "text", l.source, "no_output")
            app.outputHandoff.result(output.device, "text", false, "no_output")
        }
        // An unoffered ordinary context row can be revoked quietly. Expired debt,
        // accepted work and offered or retained silent/parked rows need an alert.
        val savedRows = ((!revoked || l.carriesWork() || offeredRow) && (l.high() > l.through || l.updates.isNotEmpty())) ||
            l.silentAttempts.keys.any { it > 0 }
        val text=listOfNotNull(told(l),NOT_SUBMITTED.takeIf{unsent(l)},
            "A reply is saved in its conversation".takeIf { savedRows }).joinToString(". ").ifEmpty{return}
        // Its own alert: nothing delivered later settles what this debt can no longer say.
        controller.continuationPending(text);controller.noticeUnspoken("${l.alertTag()}-${l.noticeHigh()}",text)
    }
    private fun load(scope:String){if(loadedScope!=scope)restore(scope)}
    /** What a previous process left for this account. Restored only under the holds that still apply, and a cold start never claims the routing it did not see finish. */
    fun restore(scope:String):Boolean {
        if(loadedScope==scope)return leases.any{it.proactive==null&&it.scope==scope}
        loadedScope=scope
        // R146 F11: a quarantine survives the process with its own account scope only.
        authHold=app.localStore.getString(AUTH_HOLD_KEY)?.takeIf{it.isNotEmpty()&&it==scope}
        val raw=app.localStore.getString(STORE_KEY)?.takeIf{it.isNotEmpty()}?:return false
        val j=runCatching{JSONObject(raw)}.getOrNull()?:return false.also{forget()}
        if(j.optString("scope")!=scope)return false
        nextSeq=maxOf(nextSeq,j.optLong("next_seq",1L))
        val now=controller.clockNow();val wall=System.currentTimeMillis()
        val rows=j.optJSONArray("leases")?:return false.also{forget()}
        for(i in 0 until rows.length()){
            val r=rows.getJSONObject(i)
            val origin=runCatching{VoiceOrigin.valueOf(r.getString("origin"))}.getOrNull()?:continue
            // A rekey this process did not live to save: the repository's durable record says where the conversation is now.
            val savedSession=r.optString("session").ifEmpty{null}
            val session=savedSession?.let{controller.continuationOf(it)}
            val key=LiveDebtKey(scope,session,origin,r.optString("node").ifEmpty{null})
            val l=Lease(key,app.selectedConversationId,r.optBoolean("headset"),if(r.has("private"))r.getInt("private") else null,now+(r.optLong("until_wall")-wall),r.optLong("through"),r.optBoolean("hydrated",true))
            if(r.optBoolean("turn_owed")){
                l.turnAlertId=r.optString("turn_alert_id").ifEmpty{java.util.UUID.randomUUID().toString()}
                l.turnOrigin=VoiceOrigin.values().firstOrNull{it.name==r.optString("turn_origin")}?.let{
                    OutputOwner(it,r.optString("turn_origin_watch_fingerprint").ifEmpty{null})
                }
            }
            l.source=r.optString("output_source").takeIf{it=="turn_reply"||it=="turn_later"}?:"live_debt"
            l.numberingUnchecked=r.optBoolean("numbering_unchecked")||session!=savedSession
            l.suppressedThrough=r.optLong("suppressed_through");l.suppressionRevision=r.optLong("suppression_revision")
            r.optJSONArray("suppressed_rows")?.let{a->for(k in 0 until a.length())l.suppressedRows+=a.getLong(k)}
            l.idle=true;l.hungUp=r.optBoolean("hung_up");l.delegated=r.optBoolean("delegated");l.returning=r.optBoolean("returning");l.returnSeq=r.optLong("return_seq");l.alias=r.optString("alias").ifEmpty{null};l.dropped=r.optInt("dropped");l.refused=r.optBoolean("refused")
            l.rangeLow=if(r.has("range_low"))r.getLong("range_low") else null;l.rangeHigh=r.optLong("range_high")
            val budget=VoiceTurnOrchestrator.LATER_DEFER_MAX_MS
            if(l.rangeHigh>0)l.rangeDeadline=now+minOf(r.optLong("range_deadline",wall+budget)-wall,budget)
            r.optJSONArray("silent_attempts")?.let { a -> for (k in 0 until a.length()) {
                val pair = a.getJSONArray(k)
                l.silentAttempts[pair.getLong(0)] = pair.getInt(1)
            } }
            r.optJSONArray("turn_deadlines")?.let{a->for(k in 0 until a.length()){
                val pair=a.getJSONArray(k);l.turnDeadlines[pair.getLong(0)]=now+minOf(pair.getLong(1)-wall,budget)
            }}
            r.optJSONArray("turn_uids")?.let{a->for(k in 0 until a.length()) l.turnUids+=a.getString(k)}
            r.optJSONArray("updates")?.let{a->for(k in 0 until a.length()){val row=a.getLong(k);l.updates+=row;l.known+=row}}
            r.optJSONArray("owed")?.let{a->for(k in 0 until a.length())l.owed+=a.getLong(k)}
            r.optJSONArray("work_rows")?.let{a->for(k in 0 until a.length())l.workRows+=a.getLong(k)}
            if (l.updates.any { parked(l, it) }) l.revision++
            r.optJSONArray("handed")?.let{a->for(k in 0 until a.length())l.handed+=a.getLong(k)}
            r.optJSONArray("told")?.let{a->for(k in 0 until a.length())l.told+=a.getLong(k)}
            r.optJSONArray("message_rows")?.let{a->for(k in 0 until a.length()){val m=a.getJSONObject(k);val uid=m.optString("uid");if(uid.isNotBlank())l.messageRows[uid]=m.getLong("row")}}
            r.optJSONArray("completions")?.let{a->for(k in 0 until a.length()){val c=a.getJSONObject(k);val uid=c.optString("uid");if(uid.isNotBlank())l.completions[uid]=Completion(if(c.has("notice"))c.getLong("notice")else null,if(c.has("row"))c.getLong("row")else null,c.optBoolean("suppressed"))}}
            l.trimCompletions()
            // A send whose process died: if Hermes took it the reconciler finds it by this identity; its window bounds it otherwise.
            r.optJSONArray("works")?.let{a->for(k in 0 until a.length()){val w=a.getJSONObject(k);l.works[w.getString("id")]=LiveWork(w.getString("id"),w.getString("alias"),"",false,true).also{work->work.speechRevision=w.optLong("speech_revision");if(w.has("sent_after"))work.sentAfter=w.getLong("sent_after")}}}
            r.optJSONArray("notices")?.let { a -> for (k in 0 until a.length()) {
                val n = a.getJSONObject(k)
                val seq = n.getLong("seq")
                val row = n.optLong("row", 0).takeIf { it > 0 }
                val text = n.getString("text")
                val report = n.optBoolean("report") || row != null ||
                    l.completions.values.any { it.notice == seq } || text.startsWith("A reply from conversation ")
                l.notices[seq] = LiveNotice(seq, "", null, text, n.getString("human"),
                    n.optBoolean("aggregate"), row = row, report = report)
            } }
            val cut=r.optJSONArray("routing")?.length()?:0
            if(cut>0){val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,"",null,ROUTING_RESTART,"An earlier request is not known to have been submitted")}
            val same=if(l.turnOwed)findTurn(key,l.until,l.turnOrigin,l.source)else find(key)
            if(same!=null)merge(same,l) else leases+=l
        }
        if(app.outputHandoff.current()==null) for(l in leases.toList())if(l.proactive==null&&l.turnOrigin==null&&!app.settings.watchSettings().liveEnabled(l.origin))lapse(l)
        sweep(now)
        controller.sessionFeedsChanged()
        resumeNext()
        return leases.any{it.proactive==null&&it.scope==scope}
    }
    private fun save(){
        controller.sessionFeedsChanged()
        LiveStartTiming.after("follow_session_feeds_changed")
        // The normal reader/feed checkpoints also persist the paused deadline,
        // so process replacement during the embargo can recover exact debt.
        if (controller.active && !controller.automaticCall && app.outputHandoff.current()?.let {
                it != app.outputHandoff.outputDevice(controller.callOrigin(), controller.callNode())
            } == true) {
            for (l in leases) if (l.proactive==null&&!l.idle) renewBlockedRows(l, controller.clockNow())
        }
        val saved=leases.filter{it.proactive==null&&(it.owes()||it.idle)}
        if(saved.isEmpty()){forget();return}
        val scope=saved.first().scope
        val rows=JSONArray()
        for(l in saved)if(l.scope==scope){
            l.silentAttempts.keys.removeIf { row -> if (row < 0) -row !in l.notices else row !in l.owed && row !in l.updates &&
                l.rangeLow?.let { row in it..l.rangeHigh } != true }
            l.turnDeadlines.keys.removeIf{row->row !in l.owed&&row !in l.updates&&l.notices.values.none{it.row==row}}
            val now=controller.clockNow();val wall=System.currentTimeMillis()
            val r=JSONObject().put("session",l.session.orEmpty()).put("origin",l.origin.name).put("node",l.node.orEmpty()).put("headset",l.headset)
                .put("until_wall",wall+(l.until-now)).put("through",l.through).put("hydrated",l.hydrated).put("hung_up",l.hungUp)
                .put("delegated",l.delegated).put("returning",l.returning).put("return_seq",l.returnSeq).put("alias",l.alias.orEmpty()).put("dropped",l.dropped).put("refused",l.refused).put("range_high",l.rangeHigh).put("numbering_unchecked",l.numberingUnchecked)
                .put("turn_owed", l.turnOwed).put("output_source",l.source)
                .put("turn_alert_id",l.turnAlertId)
                .put("turn_origin",l.turnOrigin?.device?.name).put("turn_origin_watch_fingerprint",l.turnOrigin?.watchFingerprint)
                .put("silent_attempts", JSONArray().apply { l.silentAttempts.forEach { (row, count) -> put(JSONArray(listOf(row, count))) } })
                .put("turn_deadlines",JSONArray().apply{l.turnDeadlines.forEach{(row,end)->put(JSONArray(listOf(row,wall+end-now)))}})
                .put("updates", JSONArray(l.updates.toList())).put("turn_uids",JSONArray(l.turnUids.toList()))
                .put("owed", JSONArray().apply { l.owed.forEach { put(it) } })
                .put("work_rows", JSONArray().apply { l.workRows.filter { it in l.owed || it in l.updates }.forEach { put(it) } })
                .put("routing", JSONArray().apply { l.routing.forEach { put(it) } })
                .put("handed", JSONArray().apply { l.handed.toList().takeLast(MAX_HANDED).forEach { put(it) } })
                .put("told", JSONArray().apply { l.told.forEach { put(it) } })
                .put("message_rows", JSONArray().apply {
                    l.messageRows.forEach { (uid, row) -> put(JSONObject().put("uid", uid).put("row", row)) }
                })
                .put("completions", JSONArray().apply {
                    l.completions.filterValues{it.notice?.let{seq->l.notices[seq]?.transient}!=true}.forEach { (uid, completion) ->
                        put(JSONObject().put("uid", uid).put("suppressed", completion.suppressed).apply {
                            completion.row?.let { put("row", it) }
                            completion.notice?.let { put("notice", it) }
                        })
                    }
                })
                .put("suppressed_through",l.suppressedThrough).put("suppression_revision",l.suppressionRevision)
                .put("suppressed_rows", JSONArray().apply { l.suppressedRows.forEach { put(it) } })
                .put("works", JSONArray().apply {
                    l.works.values.forEach { work ->
                        put(JSONObject().put("id", work.id).put("alias", work.alias)
                            .put("speech_revision", work.speechRevision).apply {
                                work.sentAfter?.let { put("sent_after", it) }
                            })
                    }
                })
                .put("notices", JSONArray().apply {
                    l.notices.values.filterNot{it.transient}.forEach { notice ->
                        put(JSONObject().put("seq", notice.seq).put("text", notice.text)
                            .put("human", notice.human).put("aggregate", notice.aggregate).put("report", notice.report).apply { notice.row?.let { put("row",it) } })
                    }
                })
            l.rangeLow?.let{r.put("range_low",it);if(l.rangeDeadline>0)r.put("range_deadline",wall+l.rangeDeadline-now)}
            l.privateId?.let{r.put("private",it)}
            rows.put(r)
        }
        app.localStore.putString(STORE_KEY,JSONObject().put("scope",scope).put("next_seq",nextSeq).put("leases",rows).toString())
        LiveStartTiming.after("follow_store_written")
        schedule(controller.clockNow())
        LiveStartTiming.after("follow_scheduled")
    }
    private fun forget(){
        val stored = app.localStore.getString(STORE_KEY)
        LiveStartTiming.after("follow_store_read")
        if(!stored.isNullOrEmpty())app.localStore.putString(STORE_KEY,"")
        LiveStartTiming.after("follow_store_cleared")
    }
    private fun authorizes(l:Lease, checkOutput: Boolean = true)=(atTurnOrigin(l)||controller.sessionAudioAllowed())&&authHold!=l.scope&&l in leases&&valid(l,controller.clockNow(),checkOutput)
    /** Navigation binds only a follow that owes nobody a delegated result. Everything else here is the user's account, device, private output and window. */
    private fun valid(l:Lease,now:Long, checkOutput: Boolean = true)=app.liveBodyScope()==l.scope&&
        (l.proactive?.let { app.proactiveFollow.firstOfferCurrent(it, app.proactiveFollow.mode(it)) && (it.owner.device != VoiceOrigin.WATCH || app.headset.output() == null) } != false)&&
        (l.carriesWork()||(l.delegated&&l===woken)||app.selectedConversationId==l.navigation||(l.routed!=null&&app.selectedConversationId==l.routed))&&(l.proactive!=null || app.settings.useHeadset==l.headset&&(!checkOutput || l.privateId == null || app.headset.output()?.id == l.privateId))&&now<l.until
    private companion object{
        const val MAX_SILENT_AUTOMATIC_CALLS=2
        const val WINDOW=32
        const val MAX_NOTICES=32
        const val MAX_HANDED=64
        const val NOT_SUBMITTED="A request still being organized was not submitted"
        const val ROUTING_RESTART="The app restarted while the routing agent was deciding an earlier request, so that request is not known to have been submitted. Ask the user whether to try again."
        const val STORE_KEY="live_returns_v1"
        /** R146 F11: the account scope whose rejected session holds its debts back from reopening (empty: none). */
        const val AUTH_HOLD_KEY="live_auth_hold_v1"
        const val AUTH="auth"
        /** The user hanging up, a refused newer start and the ends nobody chose. None of these says anything about the work. */
        val PRESERVING=setOf("hangup","declined","idle","cap","provider","failure","handoff","resume_refused")
        /** The account is gone: nothing of it is shown. */
        val SILENT=setOf("signout","scope")
    }
}
