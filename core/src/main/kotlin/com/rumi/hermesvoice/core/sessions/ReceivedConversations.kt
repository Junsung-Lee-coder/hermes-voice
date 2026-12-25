package com.rumi.hermesvoice.core.sessions

import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.SuppressedRow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Independent receive/read and alert authority. Body-cache eviction cannot spend any of this state.
 * One committed JSON value includes intake, pending alerts and cursor. Failed writes never publish
 * a newer in-memory checkpoint. Calls run on IO; no network or OS operation holds this monitor.
 */
class ReceivedConversations(private val store: KeyValueStore, private val namespace: () -> String?) {
    private data class Projection(val sequence:Long,val scope:String,val session:String,
        val hidden:List<SuppressedRow>,val shown:List<SuppressedRow>)
    private class Projections {
        val sequence=java.util.concurrent.atomic.AtomicLong()
        val pending=java.util.concurrent.ConcurrentHashMap<Long,Projection>()
    }
    private var projections=Projections()

    private fun matches(row:JSONObject,witness:SuppressedRow):Boolean {
        val uid=row.optString("uid")
        return (uid.isNotEmpty() && witness.uid==uid) ||
            (row.optLong("row_id",-1)==witness.rowId && (uid.isEmpty() || witness.uid.isEmpty() || uid==witness.uid))
    }
    /** A positive display decision may publish before its serialized IO transaction. This is
     * identity-only presentation state, never a read, receive cursor or device receipt. */
    fun projectVisibility(ns:String,id:String,hidden:List<SuppressedRow>,shown:List<HistoryMessage>):Long? {
        if(namespace()!=ns || (hidden.isEmpty() && shown.isEmpty())) return null
        val sequence=projections.sequence.incrementAndGet()
        projections.pending[sequence]=Projection(sequence,ns,id,hidden.toList(),shown.map { SuppressedRow(it.rowId,it.messageUid) })
        return sequence
    }
    fun visibilitySettled(sequence:Long?) { if(sequence!=null) projections.pending.remove(sequence) }
    private fun displayHidden(ns:String,id:String,row:JSONObject):Boolean {
        val pending=projections.pending.values.filter { it.scope==ns && it.session==id }.sortedByDescending { it.sequence }
        for(p in pending) {
            if(p.hidden.any { matches(row,it) }) return true
            if(p.shown.any { matches(row,it) }) return false
        }
        return row.optBoolean("display_hidden")
    }
    /** Persist only positively matched visibility; all receive/read/ack authority stays intact. */
    @Synchronized fun reclassify(id:String,hidden:List<SuppressedRow>,shown:List<HistoryMessage>):Boolean {
        val ns=namespace()?:return false;val r=root(ns)
        val rows=r.getJSONObject("sessions").optJSONObject(id)?.optJSONObject("rows")?:return true
        for(k in rows.keys()) {
            val row=rows.getJSONObject(k)
            if(hidden.any { matches(row,it) }) row.put("display_hidden",true)
            else if(shown.any { matches(row,SuppressedRow(it.rowId,it.messageUid)) }) row.remove("display_hidden")
        }
        return commit(ns,r)
    }
    private val published=java.util.concurrent.atomic.AtomicReference<JSONObject?>()
    private var hint:JSONObject?
        get()=published.get()
        set(value) { published.set(value) }
    // Published snapshots are immutable. UI reads must not wait on an IO commit monitor.
    private fun view(ns:String)=hint?.takeIf { it.optString("scope")==ns }?:root(ns)
    /** Freeze the caller's namespace for this serialized data-only transaction, including commit.
     * The child shares only immutable snapshots; it cannot follow a later login into another root. */
    @Synchronized fun <T> scoped(ns:String,block:ReceivedConversations.()->T):T? {
        val provider=namespace
        if(provider()!=ns) return null
        val child=ReceivedConversations(store) { provider()?.takeIf { it==ns } }
        child.projections=projections
        child.hint=hint
        return try { val result=child.block();if(provider()==ns) result else null }
            finally { hint=if(provider()==ns) child.hint else null }
    }
    private fun root(ns: String): JSONObject {
        val previous=hint
        previous?.takeIf { it.optString("scope")==ns }?.let { return JSONObject(it.toString()) }
        val raw=store.getString(KEY)
        if(raw!=null && raw.toByteArray().size>MAX_BYTES) error("Receive record too large")
        val old=raw?.let { JSONObject(it) }
        val result=if(old?.optString("scope")==ns) old else JSONObject().put("v",1).put("scope",ns).put("sessions",JSONObject())
        published.compareAndSet(previous,JSONObject(result.toString()))
        return result
    }
    private fun session(root: JSONObject,id:String):JSONObject {
        val sessions=root.getJSONObject("sessions")
        if(!sessions.has(id)) {
            check(sessions.length()<1000) { "Receive storage full" }
            sessions.put(id,JSONObject().put("cursor",-1).put("received",0.0).put("rows",JSONObject()).put("expected",JSONArray()))
        }
        // Capture legacy presentation evidence before an intake eviction or
        // cancellation can remove the newest settled final from this session.
        return sessions.getJSONObject(id).also {
            if (!it.has("phone_through")) it.put("phone_through", phoneThrough(it))
        }
    }
    private fun commit(ns:String,r:JSONObject):Boolean {
        if(namespace()!=ns) return false
        val bytes=r.toString();check(bytes.toByteArray().size<=MAX_BYTES) { "Receive storage full" }
        if(hint?.let { it.optString("scope")==ns && it.toString()==bytes }==true) return true
        if(!store.commitString(KEY,bytes)) return false
        if(namespace()!=ns) { hint=null;return false }
        hint=r;return true
    }
    /** Server cutoff for an initially unavailable body, never receive ordering or a read receipt. */
    fun trackingEstablished(id:String,ns:String):Boolean {
        if(namespace()!=ns) return false
        val snapshot=hint?.takeIf { it.optString("scope")==ns }?:return false
        val prior=snapshot.optJSONObject("sessions")?.optJSONObject(id)?:return false
        return prior.optLong("cursor",-1)>=0 || prior.has("tracking_after")
    }
    @Synchronized fun beginTracking(id:String,serverLastActive:Double):Boolean {
        val ns=namespace()?:return false
        if(!serverLastActive.isFinite() || serverLastActive<=0) return true
        val prior=view(ns).getJSONObject("sessions").optJSONObject(id)
        if(prior!=null && (prior.optLong("cursor",-1)>=0 || prior.has("tracking_after"))) return true
        val r=root(ns);session(r,id).put("tracking_after",serverLastActive);return commit(ns,r)
    }
    @Synchronized fun cursor(id:String):Long? {
        val ns=namespace()?:return null
        return root(ns).getJSONObject("sessions").optJSONObject(id)?.optLong("cursor")?.takeIf { it>=0 }
    }
    /** The newest row known in [id], from the published snapshot: like [receivedAt] it never waits for an IO commit. -1: none. */
    fun knownRow(id:String):Long {
        val ns=namespace()?:return -1L
        val s=view(ns).getJSONObject("sessions").optJSONObject(id)?:return -1L
        val rows=s.optJSONObject("rows")
        return maxOf(s.optLong("cursor",-1),rows?.keys()?.asSequence()?.maxOfOrNull { rows.getJSONObject(it).optLong("row_id",-1) }?:-1L)
    }
    /** The received row of [id] that carries the message id [uid], from the same snapshot (null: none). */
    fun rowOf(id:String,uid:String):Long? {
        val rows=view(namespace()?:return null).getJSONObject("sessions").optJSONObject(id)?.optJSONObject("rows")?:return null
        return rows.keys().asSequence().map { rows.getJSONObject(it) }.firstOrNull { it.optString("uid")==uid }?.getLong("row_id")
    }
    /** Whether [node] shows its own alerts: it confirmed one and has not refused one since. The paired Phone alert then stays on the Phone. */
    @Synchronized fun watchShowsAlerts(node:String):Boolean {
        val r=root(namespace()?:return false)
        r.optJSONObject("watch_alerts")?.takeIf { it.has(node) }?.let { return it.optBoolean(node) }
        val sessions=r.getJSONObject("sessions")
        return sessions.keys().asSequence().any { id -> val rows=sessions.getJSONObject(id).getJSONObject("rows")
            rows.keys().asSequence().any { k -> rows.getJSONObject(k).let { it.optBoolean("watch") && it.optBoolean("watch_done") && !it.optBoolean("suppressed") && it.optString("node")==node } } }
    }
    @Synchronized fun noteWatchAlerts(node:String,shown:Boolean):Boolean {
        val ns=namespace()?:return false;val r=root(ns)
        val nodes=r.optJSONObject("watch_alerts")?:JSONObject().also { r.put("watch_alerts",it) }
        if(nodes.has(node) && nodes.optBoolean(node)==shown) return true
        while(!nodes.has(node) && nodes.length()>=8) nodes.remove(nodes.keys().next())
        nodes.put(node,shown);return commit(ns,r)
    }
    fun knownIds():List<String> {
        val raw=hint?:store.getString(KEY)?.let { runCatching { JSONObject(it) }.getOrNull() }?:return emptyList()
        return raw.optJSONObject("sessions")?.keys()?.asSequence()?.toList().orEmpty()
    }
    fun receivedAt(id:String):Double {
        val ns=namespace()?:return 0.0
        return view(ns).getJSONObject("sessions").optJSONObject(id)?.optDouble("received",0.0)?:0.0
    }
    fun unread(id:String):Boolean {
        val ns=namespace()?:return false
        val rows=view(ns).getJSONObject("sessions").optJSONObject(id)?.optJSONObject("rows")?:return false
        return rows.keys().asSequence().any { rows.getJSONObject(it).let { row -> !row.optBoolean("read") && !row.optBoolean("baseline") && !displayHidden(ns,id,row) } }
    }
    /** R92/R102: the unread mark and arrival time of every listed conversation from ONE namespace read and one snapshot (a list revision
     *  decorates the whole list without an exact sign-in check per row). Same meaning as [unread] and [receivedAt]. */
    fun overview(ids:Collection<String>):Map<String,Pair<Boolean,Double>> {
        val ns=namespace()?:return emptyMap()
        val sessions=view(ns).getJSONObject("sessions")
        return ids.associateWith { id ->
            val s=sessions.optJSONObject(id)
            val rows=s?.optJSONObject("rows")
            val unread=rows!=null && rows.keys().asSequence().any { rows.getJSONObject(it).let { row -> !row.optBoolean("read") && !row.optBoolean("baseline") && !displayHidden(ns,id,row) } }
            unread to (s?.optDouble("received",0.0)?:0.0)
        }
    }
    /** R92/R102: whether [displayed] of [visible] would mark anything read, from the published immutable snapshot alone: no namespace
     *  read, no monitor, no transaction. A display of rows already read is then a no-op (still a success, as [displayed] says). With no
     *  published snapshot of [ns] the answer is true (the transaction decides). */
    fun displayChanges(ns:String,id:String,visible:List<HistoryMessage>):Boolean {
        val snapshot=hint?.takeIf { it.optString("scope")==ns }?:return true
        val rows=snapshot.optJSONObject("sessions")?.optJSONObject(id)?.optJSONObject("rows")?:return false
        return visible.any { m -> rows.optJSONObject(identity(ns,id,m.rowId,m.messageUid))?.let { !it.optBoolean("read") }==true }
    }
    /** Exact canonical-origin metadata may arrive after a generic history observation/Phone post.
     * Live Watch custody outranks an inferred legacy route, but never another proven original node. */
    @Synchronized fun expect(id:String,rowId:Long,watchNode:String?=null,quiet:Boolean?=null,watchReceipt:Boolean=false):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val s=session(r,id);val key=rowId.toString()
        val targets=s.optJSONObject("expected_nodes")?:JSONObject().also{s.put("expected_nodes",it)}
        val policies=s.optJSONObject("origin_quiet")?:JSONObject().also{s.put("origin_quiet",it)}
        val live=s.optJSONObject("live_watch_nodes")?:JSONObject().also{s.put("live_watch_nodes",it)}
        if(watchReceipt && !watchNode.isNullOrBlank()){
            val previous=live.optString(key)
            check(previous.isBlank()||previous==watchNode){"Conflicting original Watch custody"}
            live.put(key,watchNode)
        }
        val original=live.optString(key).takeIf{it.isNotBlank()}
        if(quiet!=null)policies.put(key,policies.optBoolean(key)||quiet)
        val privateOrigin=policies.optBoolean(key)&&original==null
        targets.put(key,original?:if(privateOrigin) "" else watchNode.orEmpty())
        val rows=s.getJSONObject("rows")
        for(k in rows.keys()){
            val row=rows.getJSONObject(k);if(row.optLong("row_id",-1)!=rowId)continue
            if(original!=null){
                val wasOriginal=row.optBoolean("live_watch")
                check(!wasOriginal||row.optString("node")==original){"Conflicting original Watch custody"}
                row.put("live_watch",true).put("node",original).put("watch",true).put("private_origin",false)
                if(!wasOriginal)row.put("watch_done",false)
                if(policies.optBoolean(key))row.put("quiet",true)
            }else if(privateOrigin&&!row.optBoolean("live_watch"))row.put("quiet",true).put("private_origin",true).put("watch",false).put("watch_done",true).put("node","")
        }
        val expected=s.getJSONArray("expected")
        if((0 until expected.length()).none{expected.getLong(it)==rowId}){check(expected.length()<256);expected.put(rowId)}
        return commit(ns,r)
    }
    @Synchronized fun expected(id:String):Set<Long> {
        val ns=namespace()?:return emptySet();val a=root(ns).getJSONObject("sessions").optJSONObject(id)?.optJSONArray("expected")?:return emptySet()
        return (0 until a.length()).map { a.getLong(it) }.toSet()
    }
    /** Bootstrap is historical, never a mass arrival. Only an explicit canonical final-event address
     * may create a pending alert inside that baseline. Re-reading old history does not invent activity. */
    @Synchronized fun ingest(id:String,messages:List<HistoryMessage>,baseline:Boolean,watch:Boolean,watchNode:String?=null):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val s=session(r,id);val rows=s.getJSONObject("rows")
        val cursor=s.optLong("cursor",-1);val expected=s.getJSONArray("expected").let { a -> (0 until a.length()).map { a.getLong(it) }.toSet() }
        for(m in messages) {
            if(m.rowId<0 || !m.received) continue
            val key=identity(ns,id,m.rowId,m.messageUid)
            val legacy=rows.keys().asSequence().firstOrNull { k -> rows.getJSONObject(k).let { it.optLong("row_id",-1)==m.rowId && it.optString("uid").isBlank() } }
            val old=rows.optJSONObject(key)?:legacy?.let { rows.remove(it) as JSONObject }.also { if(it!=null) { it.put("identity",key).put("uid",m.messageUid);rows.put(key,it) } }
            val targets=s.optJSONObject("expected_nodes")
            val original=s.optJSONObject("live_watch_nodes")?.optString(m.rowId.toString())?.takeIf{it.isNotBlank()}
                ?:old?.takeIf{it.optBoolean("live_watch")}?.optString("node")?.takeIf{it.isNotBlank()}
            val node=original?:if(targets?.has(m.rowId.toString())==true) targets.optString(m.rowId.toString()) else watchNode.orEmpty()
            val toWatch=original!=null || if(targets?.has(m.rowId.toString())==true) node.isNotBlank() else watch && node.isNotBlank()
            val final=m.final || m.rowId in expected
            val policies=s.optJSONObject("origin_quiet")
            val policy=if(policies?.has(m.rowId.toString())==true) policies.optBoolean(m.rowId.toString()) else null

            if(m.timestamp.isFinite() && m.timestamp>0) s.put("received",maxOf(s.optDouble("received",0.0),m.timestamp))
            val privateOrigin=policy==true && original==null
            if(old!=null) {
                if(privateOrigin) old.put("quiet",true).put("private_origin",true).put("watch",false).put("watch_done",true).put("node","")
                if(original!=null){
                    old.put("live_watch",true).put("private_origin",false)
                    // A Phone post may already have retired the body before original-Watch metadata arrived.
                    if(final&&!old.optBoolean("watch_done")&&old.optString("text").isBlank())old.put("text",m.text.take(3000))
                }
                val freshFinal = final && ((!old.optBoolean("final") && !old.optBoolean("baseline")) || (old.optBoolean("baseline") && m.rowId in expected))
                if(final) old.put("final",true)
                if(freshFinal) old.put("phone",false).put("watch",toWatch && !old.optBoolean("private_origin")).put("node",if(old.optBoolean("private_origin")) "" else node).put("watch_done",!toWatch || old.optBoolean("private_origin")).put("text",m.text.take(3000)).put("baseline",false)
                continue
            }
            // Never evict unread content or a pending device obligation to make room.
            if(rows.length()>=MAX_ROWS) {
                val disposable=rows.keys().asSequence().firstOrNull { k -> rows.getJSONObject(k).let { (it.optBoolean("read")||it.optBoolean("baseline"))&&it.optBoolean("phone")&&it.optBoolean("watch_done") } }
                    ?:retirableHidden(ns,id,rows)
                check(disposable!=null) { "Read messages to continue recovery" };rows.remove(disposable)
            }
            val after=s.optDouble("tracking_after",0.0)
            val historic=((baseline && (after<=0 || !m.timestamp.isFinite() || m.timestamp<=after)) || m.rowId<=cursor) && m.rowId !in expected
            rows.put(key,JSONObject().put("identity",key).put("session_id",id).put("row_id",m.rowId).put("uid",m.messageUid)
                .put("timestamp",m.timestamp.takeIf { it.isFinite() }?:0.0).put("final",final).put("read",false).put("baseline",historic)
                .put("quiet",policy!=false).put("private_origin",privateOrigin).put("live_watch",original!=null)
                .put("phone",historic || !final).put("watch",toWatch && !historic && final).put("node",node).put("watch_done",!toWatch || historic || !final)
                .put("text",if(final && !historic) m.text.take(3000) else ""))
        }
        val consumed=messages.filter { it.received && (it.final || it.rowId in expected) }.map { it.rowId }.toSet()
        val cancelled=s.optJSONArray("cancelled")?.let { a -> (0 until a.length()).map { a.getLong(it) }.toSet() }.orEmpty()
        for(k in rows.keys()) if(rows.getJSONObject(k).optLong("row_id",-1) in cancelled) rows.getJSONObject(k).put("suppressed",true).put("phone",true).put("watch_done",true).put("text","")
        s.put("expected",JSONArray(expected.filter { it !in consumed }));consumed.forEach {
            s.optJSONObject("expected_nodes")?.remove(it.toString())
            s.optJSONObject("origin_quiet")?.remove(it.toString())
            s.optJSONObject("live_watch_nodes")?.remove(it.toString())
        }
        return commit(ns,r)
    }
    /**
     * C138 (review137 F1): the awaited final addresses ([expect]) of [id] that the server's own page shows can never become a reply this phone
     * receives: a row the page returned ([rawIds]) that is not a received reply on it ([shown]): a row of an internal or hidden kind, a silent
     * control, a tool step, a row of another role or without text, or a finish that is not a reply. Each is no longer awaited (no alert is owed
     * for it; a kept row is not changed). An address the page did not return stays awaited. Call after [ingest] of the same page (a received
     * reply at an awaited address is consumed there). The settled addresses (empty: none), or null when the change could not be saved.
     */
    @Synchronized fun settleUnreceivable(id:String,rawIds:List<Long>,shown:List<HistoryMessage>):List<Long>? {
        val ns=namespace()?:return null;val r=root(ns)
        val s=r.getJSONObject("sessions").optJSONObject(id)?:return emptyList()
        val a=s.optJSONArray("expected")?:return emptyList()
        val expected=(0 until a.length()).map { a.getLong(it) }
        if(expected.isEmpty()) return emptyList()
        val returned=rawIds.toHashSet();val receivable=shown.filter { it.received }.map { it.rowId }.toHashSet()
        val settled=expected.filter { it in returned && it !in receivable }
        if(settled.isEmpty()) return emptyList()
        s.put("expected",JSONArray(expected.filter { it !in settled }))
        settled.forEach { k -> listOf("expected_nodes","origin_quiet","live_watch_nodes").forEach { s.optJSONObject(it)?.remove(k.toString()) } }
        return if(commit(ns,r)) settled else null
    }
    /** Capacity only. A positively hidden row can never be read, and it is never pending, so the disposal rule above
     * cannot free it. When nothing else is disposable the oldest one is dropped, unchanged, to make room. A row the
     * current page shows, or any row that was never named hidden, is not a candidate. Neither is a row whose Watch
     * obligation is still outstanding: the Watch's delayed posted receipt needs it (see [watchReceiptAllowed]). */
    private fun retirableHidden(ns:String,id:String,rows:JSONObject):String? =
        rows.keys().asSequence().filter { k -> rows.getJSONObject(k).let { it.optBoolean("display_hidden") && !(it.optBoolean("watch") && !it.optBoolean("watch_done")) && displayHidden(ns,id,it) } }
            .minWithOrNull(compareBy<String>({ rows.getJSONObject(it).optLong("row_id",-1) },{ it }))
    /** Latch stricter current private-output policy before any external post/relay effect. */
    @Synchronized fun restrictQuiet(identity:String):Boolean {
        val ns=namespace()?:return false;val r=root(ns)
        val sessions=r.getJSONObject("sessions")
        for(id in sessions.keys()) {
            val row=sessions.getJSONObject(id).getJSONObject("rows").optJSONObject(identity)?:continue
            row.put("quiet",true)
            // A known original Watch still owes its own posted receipt. Quiet is audibility, not delivery.
            if(!row.optBoolean("live_watch")) row.put("private_origin",true).put("watch",false).put("watch_done",true).put("node","")
            return commit(ns,r)
        }
        return false
    }
    @Synchronized fun canonicalRow(id:String,rowId:Long):JSONObject? {
        val ns=namespace()?:return null;val rows=root(ns).getJSONObject("sessions").optJSONObject(id)?.optJSONObject("rows")?:return null
        return rows.keys().asSequence().map { rows.getJSONObject(it) }.firstOrNull { it.optLong("row_id",-1)==rowId }?.let { JSONObject(it.toString()) }
    }
    @Synchronized fun suppress(id:String,rowId:Long):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val s=session(r,id)
        val old=s.optJSONArray("cancelled")?:JSONArray();val ids=(0 until old.length()).map { old.getLong(it) }
        if(rowId !in ids) { check(ids.size<256);old.put(rowId) };s.put("cancelled",old)
        val rows=s.getJSONObject("rows")
        for(k in rows.keys()) if(rows.getJSONObject(k).optLong("row_id",-1)==rowId) rows.getJSONObject(k).put("suppressed",true).put("phone",true).put("watch_done",true).put("text","")
        return commit(ns,r)
    }
    @Synchronized fun checkpoint(id:String,cursor:Long):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val s=session(r,id);s.put("cursor",maxOf(cursor,s.optLong("cursor",-1)));return commit(ns,r)
    }
    @Synchronized fun cohortCursor():Int = namespace()?.let { root(it).optInt("cohort_cursor",0).coerceAtLeast(0) }?:0
    @Synchronized fun checkpointCohort(next:Int):Boolean {
        val ns=namespace()?:return false;val r=root(ns);r.put("cohort_cursor",next);return commit(ns,r)
    }
    @Synchronized fun pending(watch:Boolean=false):List<JSONObject> {
        val ns=namespace()?:return emptyList();val sessions=root(ns).getJSONObject("sessions")
        return sessions.keys().asSequence().flatMap { id -> val rows=sessions.getJSONObject(id).getJSONObject("rows");rows.keys().asSequence().map { rows.getJSONObject(it) } }
            .filter { it.optBoolean("final") && !(it.optBoolean(if(watch) "watch_done" else "phone")) && !displayHidden(ns,it.getString("session_id"),it) }.map { JSONObject(it.toString()) }.toList()
    }
    @Synchronized fun watchReceiptAllowed(identity:String,node:String):Boolean {
        val ns=namespace()?:return false;val sessions=root(ns).getJSONObject("sessions")
        return sessions.keys().asSequence().any { id -> sessions.getJSONObject(id).getJSONObject("rows").optJSONObject(identity)?.let { it.optBoolean("watch") && it.optString("node")==node }==true }
    }
    /** Per-session canonical ordering survives swipes and row eviction. For an upgrade
     * use only actual settled finals, never the historical baseline or a cancellation. */
    private fun phoneThrough(session: JSONObject): Long {
        if (session.has("phone_through")) return session.getLong("phone_through")
        val rows = session.getJSONObject("rows")
        return rows.keys().asSequence().map { rows.getJSONObject(it) }
            .filter { it.optBoolean("phone") && it.optBoolean("final") && !it.optBoolean("baseline") &&
                !it.optBoolean("suppressed") }
            .maxOfOrNull { it.getLong("row_id") } ?: -1L
    }

    @Synchronized fun phoneAlertCovered(id: String, rowId: Long): Boolean {
        val ns = namespace() ?: return false
        val session = view(ns).getJSONObject("sessions").optJSONObject(id) ?: return false
        return rowId <= phoneThrough(session)
    }

    @Synchronized fun acknowledge(identity:String,watch:Boolean,read:Boolean=false,phonePost:Boolean=false):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val sessions=r.getJSONObject("sessions")
        for(id in sessions.keys()) {
            val session=sessions.getJSONObject(id)
            val row=session.getJSONObject("rows").optJSONObject(identity)?:continue
            if (!read && !watch) {
                val through = phoneThrough(session)
                session.put("phone_through", if (phonePost) maxOf(through, row.getLong("row_id")) else through)
            }
            row.put(if(read) "read" else if(watch) "watch_done" else "phone",true)
            if(row.optBoolean("phone")&&row.optBoolean("watch_done")) row.put("text","")
            return commit(ns,r)
        }
        return false
    }
    @Synchronized fun displayed(id:String,visible:List<HistoryMessage>):Boolean {
        val ns=namespace()?:return false;val r=root(ns);val s=r.getJSONObject("sessions").optJSONObject(id)?:return true
        val rows=s.getJSONObject("rows")
        for(m in visible) rows.optJSONObject(identity(ns,id,m.rowId,m.messageUid))?.put("read",true)
        return commit(ns,r)
    }
    @Synchronized fun remove(ids:Set<String>):Boolean {
        val ns=namespace()?:return false;val r=root(ns);ids.forEach { r.getJSONObject("sessions").remove(it) };return commit(ns,r)
    }
    fun invalidate() { hint=null;projections.pending.clear() }
    companion object {
        const val KEY="received_conversations_v1"
        const val MAX_ROWS=256
        const val MAX_BYTES=4_194_304
        fun identity(scope:String,session:String,rowId:Long,uid:String=""):String = "f"+MessageDigest.getInstance("SHA-256")
            .digest("$scope|$session|${uid.ifBlank { "row:$rowId" }}".toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
