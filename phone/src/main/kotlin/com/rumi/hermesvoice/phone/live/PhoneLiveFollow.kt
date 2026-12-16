package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.phone.PhoneApp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** A fact owed to Live, with its own identity and its own acknowledgement. [delegation] is valid only on the connection [call]; [human] is what the user reads if Live cannot say [text]. */
internal class LiveNotice(val seq:Long,val call:String,val delegation:String?,val text:String,val human:String,val aggregate:Boolean=false,
                          val delegationFinal:Boolean=false,val wakeAcknowledgement:Boolean=false)

/** One submission a debt waits on. Its identity is its own send: only that send's completion, or the reconciler's finding for it, settles it. Another final in the conversation never does. */
internal class LiveWork(val id:String,val alias:String,val call:String,var sending:Boolean,var accepted:Boolean=false) {
    /** The newest row of its session when this send began, when that could be read: only a later row can be this send's own. */
    var sentAfter:Long?=null
    /** Last positive TEXT suppression this voice admission happened after, not a task join. */
    var speechRevision=0L
}

/** What a connection does with a final row of its bound conversation. */
internal enum class LiveRowRule{TELL,SKIP}

/** Whose debt: the account, the conversation (none until routing chooses one) and the device and node that started the call. */
internal data class LiveDebtKey(val scope:String,val session:String?,val origin:VoiceOrigin,val node:String?)

/**
 * What media calls leave behind: for each key, revocable authority to reopen Live on that key's own device for work already delegated, and what is owed about that work. Debts sit side by side and a new call parks
 * rather than absorbs them, so one device's work never reaches another device's microphone. They outlive the call and, saved on this Phone, the process, for the user's Follow-for window; they never outlive Live OFF,
 * a privacy change, sign-out or an explicit stop. Canonical history owns bodies: 32 exact outstanding IDs plus a retained overflow RANGE, not an evicting body queue or FinalRecovery's independent durable cursor.
 */
internal class PhoneLiveFollow(private val app:PhoneApp,private val controller:PhoneLiveVoiceController) {
    /** R146 F11: the scope quarantined by a same-account auth end (see [quarantine]). */
    private var authHold:String?=null
    /** Real UID with a missing/late row. notice != null is pending provider ACK;
     * suppressed is deliberately NOT an ACK. No body, invented row or task join. */
    private class Completion(var notice:Long?,var row:Long?=null,var suppressed:Boolean=false)
    private class Lease(var key:LiveDebtKey,val navigation:String?,val headset:Boolean,val privateId:Int?,var until:Long,var through:Long,var hydrated:Boolean) {
        val scope get()=key.scope;val session get()=key.session;val origin get()=key.origin;val node get()=key.node
        /** Not on the connection that is up now. */
        var idle=false
        var attempting=false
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
        /** Rows this debt really told, by exact acknowledgement or as a notice. [handed] is pruned at a checkpoint and a checkpoint alone proves nothing about a known row's late final; this says what was told. */
        val told=LinkedHashSet<Long>()
        /** Canonical message identity, never a body: pending completions can outlive any history page. */
        val messageRows=LinkedHashMap<String,Long>()
        val completions=LinkedHashMap<String,Completion>()
        fun trimCompletions(){while(completions.size>MAX_HANDED){val old=completions.entries.firstOrNull{it.value.notice==null}?.key?:break;completions.remove(old)}}
        fun trimTold(){while(told.size>MAX_HANDED)told.remove(told.first());messageRows.entries.removeIf{it.value !in told&&it.value !in handed&&it.value !in owed}}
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
        fun owes()=returning||routing.isNotEmpty()||works.isNotEmpty()||owed.isNotEmpty()||rangeHigh>0||notices.isNotEmpty()
        /** Delegated work still outstanding or still to be told: this is what ordinary navigation does not touch. */
        fun carriesWork()=returning||routing.isNotEmpty()||works.isNotEmpty()||notices.isNotEmpty()||workRows.any{it in owed}
        /** A later reply in a bound conversation is this follow's while it returns that session's replies, or while no work of its own is out and its call did not end by a hang-up. */
        fun following()=returning||(!hungUp&&works.isEmpty()&&routing.isEmpty())
        fun due(id:Long)=hydrated && id>suppressedThrough && id !in suppressedRows && (id>through || id in known) && id !in handed && completions.values.none{it.row==id}
        fun high()=maxOf(owed.lastOrNull()?:0L,rangeHigh)
        fun noticeHigh()=notices.lastEntry()?.key?:0L
        fun rowsDue()=(high()>through&&high()>attemptedHigh)||(updates.isNotEmpty()&&revision>attemptedRevision)
        fun isDue()=rowsDue()||noticeHigh()>attemptedNotice
        /** Fixed at creation: a compression move does not orphan an alert already shown under it. */
        private val tag="live-${(key.session+"|"+key.origin+"|"+key.node).hashCode()}"
        fun alertTag()=tag
        /** Moved along a compression edge: its row cursor is kept untranslated and has not yet met the continuation's own numbers. */
        var numberingUnchecked=false
    }
    private val leases=ArrayList<Lease>()
    /** The debt the connection that is up, or being admitted, was reopened for. */
    private var woken:Lease?=null
    private var nextSeq=1L
    private var forgotten=false
    private var loadedScope:String?=null
    private var expiry:Job?=null
    private fun find(key:LiveDebtKey)=leases.firstOrNull{it.key==key}
    private fun onCall(scope:String?,session:String?)=scope?.let{find(LiveDebtKey(it,session,controller.callOrigin(),controller.callNode()))}
    private fun newLease(key:LiveDebtKey,now:Long,hydrated:Boolean,through:Long=0L)=run{forgotten=false;Lease(key,app.selectedConversationId,app.settings.useHeadset,app.headset.output()?.id,
        now+app.settings.laterReplyWindowMillis,through,hydrated).also{leases+=it}}

    fun armed()=leases.isNotEmpty()
    /** The repository moved [old] to its compression continuation: its debts move, keeping account, device, node and everything owed. Nothing else is ever substituted. */
    fun rekeyed(scope:String,old:String,new:String){
        load(scope)
        var moved=false
        for(l in leases.toList())if(l.scope==scope&&l.session==old){
            moved=true
            val target=l.key.copy(session=new)
            val there=find(target)
            if(there==null){l.key=target;l.numberingUnchecked=true}
            else{merge(there,l);leases-=l;if(woken===l)woken=there}
        }
        if(moved)save()
        resumeNext()
    }
    private fun merge(into:Lease,from:Lease){
        into.suppressedThrough=maxOf(into.suppressedThrough,from.suppressedThrough)
        into.suppressionRevision=maxOf(into.suppressionRevision,from.suppressionRevision);into.suppressedRows+=from.suppressedRows
        into.owed+=from.owed;into.workRows+=from.workRows;into.handed+=from.handed;into.told+=from.told;into.known+=from.known;into.updates+=from.updates
        into.messageRows.putAll(from.messageRows)
        for((uid,c)in from.completions){val old=into.completions[uid];if(old==null)into.completions[uid]=c else{
            old.row=old.row?:c.row;old.suppressed=old.suppressed||c.suppressed
            if(old.suppressed||c.notice==null)old.notice=null
        }}
        into.trimCompletions()
        into.notices.putAll(from.notices);into.routing+=from.routing;into.works.putAll(from.works);into.dropped+=from.dropped
        into.returning=into.returning||from.returning;into.returnSeq=maxOf(into.returnSeq,from.returnSeq);into.delegated=into.delegated||from.delegated
        into.through=maxOf(into.through,from.through);into.until=maxOf(into.until,from.until);into.alias=into.alias?:from.alias
        into.numberingUnchecked=true
        if(from.rangeHigh>into.rangeHigh)into.rangeHigh=from.rangeHigh
        from.rangeLow?.let{into.rangeLow=minOf(into.rangeLow?:it,it)}
    }
    /** Every number in the continuation is below what this debt's cursor or told rows reached: no rule here can say which of its rows are new, and none is made up. The user is told, as this debt can no longer say it. */
    private fun cannotFollow(l:Lease){
        val line="Live can't tell what is new after this conversation was compressed. Read its replies in the conversation"
        addNotice(l,null,"","$line.",line)
        lapse(l)
    }
    fun owesTo(origin:VoiceOrigin,node:String?)=leases.any{it.origin==origin&&it.node==node&&it.owes()}
    /** A lease with nothing owed is a newer manual call's to replace; debt is parked. */
    fun newManualCall(){if(leases.removeAll{!it.owes()})save()}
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
        var changed=false
        for(l in leases)if(l.scope==scope&&l.session==session){
            val c=l.completions[row.messageUid]?:continue
            if(c.row==row.rowId)continue
            c.row=row.rowId;l.messageRows[row.messageUid]=row.rowId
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
        val existing=find(key)
        val l=existing?:newLease(key,now,true,top).also{it.idle=!attached;it.hungUp=!attached}
        for(row in page.messages)observeIdentity(key.scope,key.session!!,row)
        if(!l.hydrated){l.through=top;l.hydrated=true}
        else if(existing!=null&&l.attempting&&l.following())for(f in page.messages)if(f.final&&l.due(f.rowId)&&mayOwe(l,f.rowId))owe(l,f.rowId)
        remember(l,page)
        l.until=maxOf(l.until,now+app.settings.laterReplyWindowMillis)
        if(attached){l.idle=false;l.attempting=false;l.refused=false;if(l!==woken)l.hungUp=false}
        find(key.copy(session=null))?.let{pending->
            l.notices.putAll(pending.notices);l.routing+=pending.routing;l.works.putAll(pending.works);l.dropped+=pending.dropped
            l.delegated=l.delegated||pending.delegated;l.attemptedNotice=maxOf(l.attemptedNotice,pending.attemptedNotice)
            leases-=pending;if(woken===pending)woken=l
        }
        if(attached)leases.removeAll{it!==l&&it.scope==l.scope&&it.origin==l.origin&&it.node==l.node&&!it.owes()}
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
    fun workMaySpeak(id:String)=holder(id)?.works?.get(id)?.let{it.speechRevision>=app.replyInput.state().textRevision}==true
    /** Suppression keeps subscriptions and accepted-work custody, but consumes no provider ACK.
     * Kept on each lease so a process replacement cannot resurrect pre-TEXT queued debt. */
    fun suppressBefore(revision:Long){
        var changed=false
        for(l in leases)if(l.scope==app.bodyScope()&&l.suppressionRevision<revision){
            changed=true
            l.suppressionRevision=revision
            l.suppressedThrough=maxOf(l.suppressedThrough,l.high(),l.through)
            l.suppressedRows+=l.known
            l.owed.clear();l.workRows.clear();l.known.clear();l.updates.clear();l.rangeLow=null;l.rangeHigh=0
            l.notices.clear();l.dropped=0;controller.noticeSettled(l.alertTag())
            for(c in l.completions.values){c.suppressed=true;c.notice=null;c.row?.let{l.suppressedRows+=it}}
        }
        if(changed)save()
    }
    fun suppressRow(scope:String?,session:String?,row:Long){
        for(l in leases)if(l.scope==scope&&l.session==session){l.suppressedRows+=row;l.owed.remove(row);l.updates.remove(row);l.workRows.remove(row);l.known.remove(row)}
        save()
    }
    /** The work was really cancelled: its session no longer reopens Live for it. A hang-up, navigation or a service Stop never comes here. */
    fun workCancelled(id:String){val l=holder(id)?:return;l.returning=l.works.values.any{it.id!=id&&it.accepted};workSettled(id)}
    /** The sessions whose replies this account's debts are waiting for. */
    fun returnSessions(scope:String?)=leases.filter{it.scope==scope&&it.returning&&it.session!=null}.map{it.session!!}.toSet()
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
    fun workResult(id:String,row:Long):Boolean {
        val l=holder(id)?:return true
        l.works.remove(id)
        val elsewhere=others(l).any{holds(it,row)}
        if(!elsewhere&&l.due(row)){if(row>l.through)l.workRows+=row;owe(l,row)}
        settled(l);resumeNext()
        return !elsewhere
    }
    /** The outcome of this exact work: [text] is owed as an ACK-tracked notice, a named [row] will not be told again, and the work is settled. A rowless UID retains that custody until its row can bind. False when nothing here holds it any more. */
    fun workTold(id:String,row:Long?,text:String?,human:String?,messageUid:String="",delegation:String?=null):Boolean {
        val l=holder(id)?:return false
        val allowed=workMaySpeak(id)&&!app.replyInput.state().text
        val call=l.works[id]?.call.orEmpty()
        l.works.remove(id)
        val uid=messageUid.takeIf{it.isNotBlank()}
        val known=uid!=null&&leases.any{it.scope==l.scope&&it.session==l.session&&uid in it.completions}
        if(!allowed){
            if(row!=null)suppressRow(l.scope,l.session,row)
            if(uid!=null&&!known){l.completions[uid]=Completion(null,row,true);l.trimCompletions()}
            settled(l);return true
        }
        // Pending notices, actual ACKs and text suppression retain the same UID custody.
        val taken=known||(row!=null&&leases.any{it.scope==l.scope&&it.session==l.session&&holds(it,row)})
        if(row!=null&&!taken){l.handed+=row;l.remembersTelling(row,pendingWorkFor(l))}
        if(text!=null&&!taken){
            val seq=addNotice(l,delegation,call,text,human?:text,delegationFinal=delegation!=null)
            if(uid!=null&&row==null&&seq!=null){l.completions[uid]=Completion(seq);l.trimCompletions()}
        }
        settled(l);resumeNext()
        return true
    }
    /** An owed fact about delegated work. False when nothing here can hold it (revoked, expired, or another account): the caller says it some other way. */
    fun notice(key:LiveDebtKey,delegation:String,call:String,text:String,human:String,wakeAcknowledgement:Boolean=false):Boolean {
        val l=leases.firstOrNull{delegation in it.routing}?:find(key)?:leases.lastOrNull{it.scope==key.scope&&it.origin==key.origin&&it.node==key.node}?:return false
        addNotice(l,if(delegation.isEmpty())null else delegation,call,text,human,wakeAcknowledgement=wakeAcknowledgement)
        save()
        resumeNext()
        return true
    }
    private fun addNotice(l:Lease,delegation:String?,call:String,text:String,human:String,delegationFinal:Boolean=false,
                          wakeAcknowledgement:Boolean=false):Long?{
        if(app.replyInput.state().text)return null
        val beforeDrop=l.dropped
        while(l.notices.values.count{!it.aggregate}>=MAX_NOTICES){
            val oldest=l.notices.values.first{!it.aggregate};l.notices.remove(oldest.seq);l.dropped++
            for(c in l.completions.values)if(c.notice==oldest.seq){c.notice=null;c.suppressed=true}
        }
        val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,call,delegation,text,human,delegationFinal=delegationFinal,wakeAcknowledgement=wakeAcknowledgement)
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
    /** What this connection may say: a call it was reopened for hears its device's debt, and a call the user started hears its own and what a failed reopen saved. */
    fun noticesFor(scope:String?,origin:VoiceOrigin,node:String?,call:String,reopened:Boolean)=leases.filter{it.scope==scope&&it.origin==origin&&it.node==node}
        .flatMap{l->l.notices.values.filter{reopened||it.call==call||l.refused}}.sortedBy{it.seq}
    fun noticeDelivered(seq:Long){
        val l=leases.firstOrNull{seq in it.notices}?:return
        for(c in l.completions.values)if(c.notice==seq){c.notice=null;c.row?.let{row->
            l.owed.remove(row);l.workRows.remove(row);l.known.remove(row);l.updates.remove(row)
            l.handed+=row;l.remembersTelling(row,pendingWorkFor(l))
        }}
        if(l.notices.remove(seq)?.aggregate==true)l.dropped=0
        if(l.notices.isEmpty())controller.noticeSettled(l.alertTag())
        settled(l)
    }
    /** A reopened connection with no conversation to bind is connected as it stands. */
    fun connected(){woken?.let{it.idle=false;it.attempting=false;it.refused=false}}
    /** What a failed reopen saved by row, for the user's Talk on this device: its conversation and the rows to read. */
    fun refusedRows(scope:String?,origin:VoiceOrigin,node:String?)=leases.filter{it.scope==scope&&it.origin==origin&&it.node==node&&it.refused&&it.session!=null&&it.owed.isNotEmpty()}.map{it.session!!}
    fun rowsOwed(key:LiveDebtKey)=find(key)?.owed?.toSet().orEmpty()
    /** A saved row told by the user's Talk as text; it stays this debt's until acknowledged. */
    fun rowAsNotice(key:LiveDebtKey,row:Long,text:String,human:String){
        val l=find(key)?:return
        if(!l.owed.remove(row))return
        l.handed+=row;l.remembersTelling(row,pendingWorkFor(l))
        val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,"",null,text,human);save()
    }
    /**
     * A media call ended. [PRESERVING] ends keep what is owed and may reopen Live for it; a hang-up with nothing owed leaves nothing behind. [SILENT] ends left the account, so nothing of it is shown. Any other end
     * took the authority away, and what was owed is told as text first.
     */
    fun ended(kind:String,wasActive:Boolean){
        if(kind in SILENT){forgetEverything();return}
        if(kind==AUTH){quarantine();return}
        if(kind !in PRESERVING&&kind!="fence"){revoke();return}
        if(!wasActive){app.mainScope.launch(Dispatchers.Main){resumeNext()};return}
        val w=woken;val neverConnected=w?.attempting==true
        woken=null;w?.attempting=false
        if(kind=="fence"&&w!=null&&w in leases&&!w.carriesWork()){lapse(w);app.mainScope.launch(Dispatchers.Main){resumeNext()};return}
        val attached=leases.filter{!it.idle}
        for(l in attached){
            if(!l.owes()&&(kind!="idle"||l.session==null)){leases-=l;continue}
            l.idle=true;l.attempting=false;l.hungUp=kind!="idle"
        }
        save()
        // After the end's own status: the fallback's is the one that stays.
        app.mainScope.launch(Dispatchers.Main){
            if(w!=null&&w in leases&&(neverConnected||w.notices.isNotEmpty())&&!(w.isDue()&&!neverConnected))fallback(w)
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
        woken=null;authHold=scope
        runCatching{app.localStore.putString(AUTH_HOLD_KEY,scope.orEmpty())}
        save()
    }
    /** R146 F11: a call of [scope] read its complete fresh catalogue: the account's authority is proven again and the kept debts may reopen. */
    fun authorityRevalidated(scope:String?){
        if(scope==null||authHold!=scope)return
        authHold=null;runCatching{app.localStore.putString(AUTH_HOLD_KEY,"")}
    }
    /** A real revocation with the account unchanged: what was owed stays readable, and nothing reopens. */
    fun revoke(){app.bodyScope()?.let{load(it)};for(l in leases.toList())lapse(l);woken=null;forgetIfEmpty()}
    fun revokeOrigin(origin:VoiceOrigin){for(l in leases.toList())if(l.origin==origin)lapse(l);if(woken?.origin==origin)woken=null;forgetIfEmpty()}
    /** The account is gone: nothing of it stays or is shown, except that a request was not sent. */
    private fun forgetEverything(){
        // Sign-out ends the call more than once: what the first end said stays.
        if(forgotten&&leases.isEmpty())return
        forgotten=true
        authHold=null;runCatching{app.localStore.putString(AUTH_HOLD_KEY,"")}
        val unsent=leases.any{unsent(it)}
        leases.clear();woken=null;expiry?.cancel();expiry=null;forget();controller.sessionFeedsChanged();controller.noticeSettled(null)
        if(unsent){controller.continuationPending(NOT_SUBMITTED);controller.noticeUnspoken("live-unsent",NOT_SUBMITTED)}
    }
    private fun unsent(l:Lease)=l.routing.isNotEmpty()||l.works.values.any{it.sending&&!it.accepted}
    /** A service Stop or the later-reply toggle: only a follow with no delegated work ends. */
    fun dropFollows(){if(leases.removeAll{!it.carriesWork()&&it!==woken})save()}
    private fun forgetIfEmpty(){if(leases.isEmpty()){expiry?.cancel();expiry=null;forget();controller.sessionFeedsChanged()}else save()}
    /** Ordinary navigation takes no delegated debt away. A context-only follow, which owes nobody a delegated result, ends with the screen it belonged to. */
    fun navigated():Boolean {
        leases.removeAll{!it.carriesWork()&&!(it.delegated&&it===woken)}
        save()
        return woken?.let{it in leases}==true
    }
    /** The Watch moved on with nothing owed to its control. */
    fun watchNavigated(node:String){if(leases.removeAll{it.origin==VoiceOrigin.WATCH&&it.node==node&&!it.carriesWork()&&!(it.delegated&&it===woken)})save()}
    fun routedOpened(session:String){for(l in leases)if(!l.idle)l.routed=session}
    /** Live OFF for a device takes back that device's debts, and only those. */
    fun settingsChanged(){
        val s=app.settings.watchSettings()
        app.bodyScope()?.let{load(it)}
        for(l in leases.toList())if(!s.liveEnabled(l.origin))lapse(l)
        forgetIfEmpty()
    }
    /** A new final of a followed session is that session's reply: it is owed by its row, to this session's return target. It settles no work: a work is settled by its own completion. */
    fun page(scope:String,page:HistoryPage,now:Long){
        for(row in page.messages)observeIdentity(scope,page.sessionId,row)
        var any=false
        for(l in leases.toList())if(scope==l.scope&&page.sessionId==l.session&&l.hydrated){
            any=true
            if(app.replyInput.state().text){
                l.suppressedThrough=maxOf(l.suppressedThrough,page.rawIds.maxOrNull()?:0L,page.messages.maxOfOrNull{it.rowId}?:0L)
                l.owed.clear();l.workRows.clear();l.known.clear();l.updates.clear();l.rangeLow=null;l.rangeHigh=0
                continue
            }
            if(l.numberingUnchecked&&page.rawIds.isNotEmpty()){
                l.numberingUnchecked=false
                if(page.rawIds.maxOrNull()!!<maxOf(l.through,l.handed.maxOrNull()?:0L,l.told.maxOrNull()?:0L)){cannotFollow(l);continue}
            }
            for(f in page.messages)if(f.final){
                if(l.following()&&l.due(f.rowId)&&mayOwe(l,f.rowId))owe(l,f.rowId)
                else if(l.idle&&f.rowId>l.through&&l.owed.isEmpty())l.through=f.rowId
            }
            remember(l,page)
        }
        if(any)save()
        resumeNext()
    }
    private fun others(l:Lease)=leases.filter{it!==l&&it.scope==l.scope&&it.session==l.session}
    /** This debt owes this row, has it on its way, or told it. */
    private fun holds(l:Lease,row:Long)=row in l.owed||row in l.handed||row in l.told||l.completions.values.any{it.row==row}
    private fun returnTarget(scope:String?,session:String?)=leases.filter{it.scope==scope&&it.session==session&&it.returning}.maxByOrNull{it.returnSeq}
    /** One row goes to one device: not one another debt holds, and only to the session's newest return target. It does not wait for any work's completion: a session's reply needs no task to answer. */
    private fun mayOwe(l:Lease,row:Long):Boolean{
        if(others(l).any{holds(it,row)})return false
        val target=returnTarget(l.scope,l.session)
        return target==null||target===l
    }
    private fun owe(l:Lease,id:Long){
        if(id<=l.through){if(id in l.known&&l.updates.add(id))l.revision++;return}
        if(id in l.owed)return
        if(l.owed.size<WINDOW)l.owed+=id
        else {l.rangeLow=minOf(l.rangeLow?:id,id);l.rangeHigh=maxOf(l.rangeHigh,id)}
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
        if(leases.any{it.scope==scope&&it.session==session&&it.completions.values.any{c->c.row==row}})return LiveRowRule.SKIP
        if(mine!=null&&(row<=mine.suppressedThrough||row in mine.suppressedRows))return LiveRowRule.SKIP
        if(mine!=null&&row in mine.owed)return LiveRowRule.TELL
        val same=leases.filter{it.scope==scope&&it.session==session}
        if(same.any{it!==mine&&holds(it,row)})return LiveRowRule.SKIP
        val target=returnTarget(scope,session)
        if(target!=null&&target!==mine)return LiveRowRule.SKIP
        return LiveRowRule.TELL
    }
    /** This connection's acknowledgement settles this connection's debt, and no other device's. */
    fun handed(scope:String?,session:String?,row:Long){
        val l=onCall(scope,session)?:return
        l.remembersTelling(row,pendingWorkFor(l))
        l.known.remove(row);l.updates.remove(row)
        if(row<=l.through)return
        l.owed.remove(row);l.workRows.remove(row);l.handed+=row
        if(l.owed.isEmpty()&&l.notices.isEmpty())controller.noticeSettled(l.alertTag())
        settled(l)
    }
    /** Only ordered delivery PLUS exact final append ACK may advance this raw frontier, and only this connection's. */
    fun checkpoint(scope:String?,session:String,through:Long){
        val l=onCall(scope,session)?.takeIf{it.hydrated&&through>=it.through}?:return
        l.through=through;l.owed.removeIf{it<=through};l.handed.removeIf{it<=through};l.workRows.removeIf{it<=through}
        if(l.rangeHigh<=through){l.rangeLow=null;l.rangeHigh=0}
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
    private fun sweep(now:Long){
        var lapsed=false
        for(l in leases.toList())if(now>=l.until&&l!==woken&&l.idle){lapse(l);lapsed=true}
        if(lapsed)forgetIfEmpty()
    }
    /** One timer to the next window's end, so that saved notices are told when it passes. It is no polling and no activity, and only a change arms it again. */
    private fun schedule(now:Long){
        expiry?.cancel();expiry=null
        val next=leases.filter{it.idle}.minOfOrNull{it.until}?:return
        expiry=app.mainScope.launch{delay((next-now).coerceAtLeast(1000L));expiry=null;sweep(controller.clockNow())}
    }
    private fun resumeNext(){
        if(authHold!=null&&authHold==app.bodyScope())return // R146 F11: no automatic reopen before authority is proven again
        if(!controller.sessionAudioAllowed())return
        if(controller.active||leases.any{it.attempting})return
        val now=controller.clockNow()
        sweep(now)
        for(l in leases.toList()){
            if(!l.idle||!l.isDue())continue
            if(l.scope!=app.bodyScope()||!app.settings.watchSettings().liveEnabled(l.origin))continue
            if(l.origin==VoiceOrigin.WATCH&&!controller.canReopenWatch(l.node)){watermark(l);fallback(l);continue}
            // Delegated work keeps its debt until it can be told; a follow that owes nobody a result just ends.
            if(!valid(l,now)){if(l.carriesWork()){watermark(l);fallback(l)}else lapse(l);continue}
            attempt(l);return
        }
    }
    private fun watermark(l:Lease){l.attemptedHigh=l.high();l.attemptedRevision=l.revision;l.attemptedNotice=l.noticeHigh()}
    private fun attempt(l:Lease){
        val before=Triple(l.attemptedHigh,l.attemptedRevision,l.attemptedNotice)
        l.attempting=true;watermark(l)
        app.mainScope.launch {
            try {
                l.session?.let{app.wiring().core.sessions.requireDeliverable(it)}
                if(l !in leases||!l.attempting)return@launch
                if(!authorizes(l)||!l.idle||controller.active){
                    // Not this debt's turn: it has not been tried.
                    l.attempting=false;l.attemptedHigh=before.first;l.attemptedRevision=before.second;l.attemptedNotice=before.third
                    return@launch
                }
                woken=l
                if(!controller.resumeFromIdle(l.session,l.origin,l.node){authorizes(l)}&&woken===l){
                    woken=null;l.attempting=false;fallback(l);resumeNext()
                }
            }catch(c:CancellationException){l.attempting=false;throw c}
            catch(_:Exception){if(l in leases){woken=null;l.attempting=false;fallback(l);resumeNext()}}
        }
    }
    private fun told(l:Lease):String?{
        val real=l.notices.values.filter{!it.aggregate}
        val latest=real.lastOrNull()?.human?:l.notices.lastEntry()?.value?.human?:return null
        val head=if(real.size>1)"${real.size} Live updates saved here, not spoken. Latest: $latest" else "Live update saved here, not spoken: $latest"
        return if(l.dropped>0)"$head. ${droppedLine(l.dropped)}" else head
    }
    /** The one place a reopen that did not happen ends: the debt stays, and the user reads what was not spoken. */
    private fun fallback(l:Lease){
        l.refused=true;save()
        val notices=told(l)
        val saved=listOfNotNull("Late answer saved.".takeIf{notices==null||l.owed.isNotEmpty()},notices?.let{"$it."}).joinToString(" ")
        controller.continuationPending("$saved Live could not start; allow the originating device's access and use Talk to continue.")
        if(notices!=null)controller.noticeUnspoken(l.alertTag(),notices)
        else if(l.owed.isNotEmpty())controller.noticeUnspoken(l.alertTag(),"A reply from ${l.alias?:"a conversation"} is saved in that conversation")
    }
    /** This debt can no longer reopen Live: what it held is told as text, on this account only, before it goes. */
    private fun lapse(l:Lease){
        leases-=l;if(woken===l)woken=null
        if(app.bodyScope()!=l.scope)return
        val text=listOfNotNull(told(l),NOT_SUBMITTED.takeIf{unsent(l)}).joinToString(". ").ifEmpty{return}
        // Its own alert: nothing delivered later settles what this debt can no longer say.
        controller.continuationPending(text);controller.noticeUnspoken("${l.alertTag()}-${l.noticeHigh()}",text)
    }
    private fun load(scope:String){if(loadedScope!=scope)restore(scope)}
    /** What a previous process left for this account. Restored only under the holds that still apply, and a cold start never claims the routing it did not see finish. */
    fun restore(scope:String):Boolean {
        if(loadedScope==scope)return leases.any{it.scope==scope}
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
            l.numberingUnchecked=r.optBoolean("numbering_unchecked")||session!=savedSession
            l.suppressedThrough=r.optLong("suppressed_through");l.suppressionRevision=r.optLong("suppression_revision")
            r.optJSONArray("suppressed_rows")?.let{a->for(k in 0 until a.length())l.suppressedRows+=a.getLong(k)}
            l.idle=true;l.hungUp=r.optBoolean("hung_up");l.delegated=r.optBoolean("delegated");l.returning=r.optBoolean("returning");l.returnSeq=r.optLong("return_seq");l.alias=r.optString("alias").ifEmpty{null};l.dropped=r.optInt("dropped");l.refused=r.optBoolean("refused")
            l.rangeLow=if(r.has("range_low"))r.getLong("range_low") else null;l.rangeHigh=r.optLong("range_high")
            r.optJSONArray("owed")?.let{a->for(k in 0 until a.length())l.owed+=a.getLong(k)}
            r.optJSONArray("work_rows")?.let{a->for(k in 0 until a.length())l.workRows+=a.getLong(k)}
            r.optJSONArray("handed")?.let{a->for(k in 0 until a.length())l.handed+=a.getLong(k)}
            r.optJSONArray("told")?.let{a->for(k in 0 until a.length())l.told+=a.getLong(k)}
            r.optJSONArray("message_rows")?.let{a->for(k in 0 until a.length()){val m=a.getJSONObject(k);val uid=m.optString("uid");if(uid.isNotBlank())l.messageRows[uid]=m.getLong("row")}}
            r.optJSONArray("completions")?.let{a->for(k in 0 until a.length()){val c=a.getJSONObject(k);val uid=c.optString("uid");if(uid.isNotBlank())l.completions[uid]=Completion(if(c.has("notice"))c.getLong("notice")else null,if(c.has("row"))c.getLong("row")else null,c.optBoolean("suppressed"))}}
            l.trimCompletions()
            // A send whose process died: if Hermes took it the reconciler finds it by this identity; its window bounds it otherwise.
            r.optJSONArray("works")?.let{a->for(k in 0 until a.length()){val w=a.getJSONObject(k);l.works[w.getString("id")]=LiveWork(w.getString("id"),w.getString("alias"),"",false,true).also{work->work.speechRevision=w.optLong("speech_revision");if(w.has("sent_after"))work.sentAfter=w.getLong("sent_after")}}}
            r.optJSONArray("notices")?.let{a->for(k in 0 until a.length()){val n=a.getJSONObject(k);l.notices[n.getLong("seq")]=LiveNotice(n.getLong("seq"),"",null,n.getString("text"),n.getString("human"),n.optBoolean("aggregate"))}}
            val cut=r.optJSONArray("routing")?.length()?:0
            if(cut>0){val seq=nextSeq++;l.notices[seq]=LiveNotice(seq,"",null,"The app restarted while the routing agent was deciding an earlier request, so that request is not known to have been submitted. Ask the user whether to try again.","An earlier request is not known to have been submitted")}
            val same=find(key)
            if(same!=null)merge(same,l) else leases+=l
        }
        val kept=leases.filter{it.scope==scope}.toList()
        for(l in kept)if(!app.settings.watchSettings().liveEnabled(l.origin))lapse(l)
        sweep(now)
        controller.sessionFeedsChanged()
        resumeNext()
        return leases.any{it.scope==scope}
    }
    private fun save(){
        controller.sessionFeedsChanged()
        val saved=leases.filter{it.owes()||it.idle}
        if(saved.isEmpty()){forget();return}
        val scope=saved.first().scope
        val rows=JSONArray()
        for(l in saved)if(l.scope==scope){
            val r=JSONObject().put("session",l.session.orEmpty()).put("origin",l.origin.name).put("node",l.node.orEmpty()).put("headset",l.headset)
                .put("until_wall",System.currentTimeMillis()+(l.until-controller.clockNow())).put("through",l.through).put("hydrated",l.hydrated).put("hung_up",l.hungUp)
                .put("delegated",l.delegated).put("returning",l.returning).put("return_seq",l.returnSeq).put("alias",l.alias.orEmpty()).put("dropped",l.dropped).put("refused",l.refused).put("range_high",l.rangeHigh).put("numbering_unchecked",l.numberingUnchecked)
                .put("owed", JSONArray().apply { l.owed.forEach { put(it) } })
                .put("work_rows", JSONArray().apply { l.workRows.filter { it in l.owed }.forEach { put(it) } })
                .put("routing", JSONArray().apply { l.routing.forEach { put(it) } })
                .put("handed", JSONArray().apply { l.handed.toList().takeLast(MAX_HANDED).forEach { put(it) } })
                .put("told", JSONArray().apply { l.told.forEach { put(it) } })
                .put("message_rows", JSONArray().apply {
                    l.messageRows.forEach { (uid, row) -> put(JSONObject().put("uid", uid).put("row", row)) }
                })
                .put("completions", JSONArray().apply {
                    l.completions.forEach { (uid, completion) ->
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
                    l.notices.values.forEach { notice ->
                        put(JSONObject().put("seq", notice.seq).put("text", notice.text)
                            .put("human", notice.human).put("aggregate", notice.aggregate))
                    }
                })
            l.rangeLow?.let{r.put("range_low",it)}
            l.privateId?.let{r.put("private",it)}
            rows.put(r)
        }
        app.localStore.putString(STORE_KEY,JSONObject().put("scope",scope).put("next_seq",nextSeq).put("leases",rows).toString())
        schedule(controller.clockNow())
    }
    private fun forget(){if(!app.localStore.getString(STORE_KEY).isNullOrEmpty())app.localStore.putString(STORE_KEY,"")}
    private fun authorizes(l:Lease)=controller.sessionAudioAllowed()&&l in leases&&valid(l,controller.clockNow())
    /** Navigation binds only a follow that owes nobody a delegated result. Everything else here is the user's account, device, private output and window. */
    private fun valid(l:Lease,now:Long)=app.bodyScope()==l.scope&&app.settings.watchSettings().liveEnabled(l.origin)&&
        (l.carriesWork()||(l.delegated&&l===woken)||app.selectedConversationId==l.navigation||(l.routed!=null&&app.selectedConversationId==l.routed))&&app.settings.useHeadset==l.headset&&app.headset.output()?.id==l.privateId&&now<l.until
    private companion object{
        const val WINDOW=32
        const val MAX_NOTICES=32
        const val MAX_HANDED=64
        const val NOT_SUBMITTED="A request still being organized was not submitted"
        const val STORE_KEY="live_returns_v1"
        /** R146 F11: the account scope whose rejected session holds its debts back from reopening (empty: none). */
        const val AUTH_HOLD_KEY="live_auth_hold_v1"
        const val AUTH="auth"
        /** The user hanging up, a refused newer start and the ends nobody chose. None of these says anything about the work. */
        val PRESERVING=setOf("hangup","declined","idle","cap","provider","failure")
        /** The account is gone: nothing of it is shown. */
        val SILENT=setOf("signout","scope")
    }
}
