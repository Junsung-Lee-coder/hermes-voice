package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertOrder
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject

/** Persist -> OS attempt -> persist result -> scoped receipt. Neither fetch nor transport means read.
 * A crash after post but before commit can repeat a stable notification; no exactly-once attention claim.
 */
class WatchFinalIntake(private val app:WatchApp, private val binding:()->Pair<String,String>?,
    private val visible:(String)->Boolean, private val availability:(String?)->Unit,
    private val arrived:(Set<String>)->Unit = {},
    /** Whether this Watch already handled a direct alert of that identity (see [drain]). */
    private val directShown:(String)->Boolean = { false }) {
    private val mutex=Mutex()
    private val notifier=WatchReplyAlertNotifier(app)
    private val epoch=java.util.concurrent.atomic.AtomicLong()
    @Volatile private var blocked=false
    private val revoked=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var hint:JSONObject?=null
    // Same-process privacy knowledge, NOT a committed row/post/read/receipt snapshot.
    // Only identities in the saved hint enter this set (at most its 512 rows).
    // Pair + epoch fence invalidation/rebinding; failed storage cannot promise process-death survival.
    private data class QuietPending(val pair:Pair<String,String>,val version:Long,val keys:MutableSet<String> = HashSet())
    private var quietPending:QuietPending?=null
    /** Alerts this process showed whose record the disk refused: the row number by conversation, for one pair and epoch (under [mutex]). The
     *  record is written again first; neither that row nor an older one of its conversation is shown meanwhile. */
    private class Unrecorded(val pair:Pair<String,String>,val version:Long,val rows:HashMap<String,Long> = HashMap())
    private var unrecorded:Unrecorded?=null
    private fun unrecorded(pair:Pair<String,String>,version:Long):HashMap<String,Long> =
        (unrecorded?.takeIf { it.pair==pair && it.version==version }?:Unrecorded(pair,version).also { unrecorded=it }).rows
    /** The last thing this Watch told its Phone about its own alerts being refused, so that is said once (see [receipt]). */
    private var toldRefused:Pair<String,String>?=null
    /** The newest row known here for [id], from the last saved state (-1: none). */
    fun knownRow(id:String):Long = runCatching {
        val pair=binding()?:return -1L
        val root=hint?:app.localStore.getString(KEY)?.let { JSONObject(it) }?:return -1L
        if(root.optString("phone")!=pair.first || root.optString("scope")!=pair.second) return -1L
        val rows=root.optJSONObject("rows")?:JSONObject()
        maxOf(root.optJSONObject("shown_through")?.optLong(id,-1)?:-1L,
            rows.keys().asSequence().map { rows.getJSONObject(it) }.filter { it.optString("session_id")==id }.maxOfOrNull { it.optLong("row_id",-1) }?:-1L)
    }.getOrDefault(-1L)
    private fun pendingQuiet(pair:Pair<String,String>,version:Long):MutableSet<String> {
        val state=quietPending?.takeIf { it.pair==pair && it.version==version }
            ?:QuietPending(pair,version).also { quietPending=it }
        return state.keys
    }
    private fun current(pair:Pair<String,String>,version:Long)=!blocked && binding()==pair && epoch.get()==version
    private fun map(root:JSONObject,key:String):JSONObject = root.optJSONObject(key)?:JSONObject().also { root.put(key,it) }
    private fun load(pair:Pair<String,String>):JSONObject {
        hint?.takeIf { it.optString("phone")==pair.first && it.optString("scope")==pair.second }?.let { return JSONObject(it.toString()) }
        val raw=app.localStore.getString(KEY)
        check(raw==null || raw.toByteArray().size<=1_048_576)
        val old=raw?.let { JSONObject(it) }
        val result=if(old?.optString("phone")==pair.first && old.optString("scope")==pair.second) old
            else JSONObject().put("v",1).put("phone",pair.first).put("scope",pair.second).put("rows",JSONObject())
        // Migrate before eviction or revocation can remove the newest posted row.
        if (!result.has("shown_through")) {
            val through = map(result, "shown_through")
            val rows = result.getJSONObject("rows")
            for (key in rows.keys()) {
                val row = rows.getJSONObject(key)
                val id = row.getString("session_id")
                if (row.optBoolean("posted")) through.put(id, maxOf(through.optLong(id, -1), row.getLong("row_id")))
            }
        }
        hint=JSONObject(result.toString());return result
    }
    private fun save(pair:Pair<String,String>,version:Long,root:JSONObject):Boolean {
        if(!current(pair,version)) return false
        val pending=pendingQuiet(pair,version)
        // Overlay only privacy onto this transaction; never publish failed general row mutations.
        for(k in pending) root.optJSONObject("rows")?.optJSONObject(k)?.put("quiet",true)
        if(!current(pair,version) || root.toString().toByteArray().size>1_048_576 || !app.localStore.commitString(KEY,root.toString()) || !current(pair,version)) return false
        hint=JSONObject(root.toString());pending.clear();return true
    }
    fun invalidate() {
        blocked=true;val version=epoch.incrementAndGet();hint=null;revoked.clear();app.alertOrder.clear()
        // The binding is fenced before any asynchronous old callback can post.
        val root=runCatching { JSONObject(app.localStore.getString(KEY)?:"{}") }.getOrNull()
        root?.optJSONObject("rows")?.let { rows -> for(k in rows.keys()) notifier.dismissConversation(rows.getJSONObject(k).optString("session_id")) }
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(epoch.get()==version && blocked && !app.localStore.commitString(KEY,"{}")) availability("Reply data not cleared. Check Watch storage.")
        } }
    }
    fun receive(node:String,scope:String?,finals:List<JSONObject>) {
        val pair=binding()?:return
        if(pair.first!=node || pair.second!=scope) return
        blocked=false
        val version=epoch.get()
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(!current(pair,version)) return@withLock
            try {
                val root=load(pair);val rows=root.getJSONObject("rows");val fresh=HashSet<String>()
                for(row in finals.take(100)) {
                    val key=row.optString("identity");val id=row.optString("session_id")
                    if(!row.optBoolean("final") || row.optString("uid").length>1024 || !key.matches(Regex("f[a-f0-9]{64}")) || !com.rumi.hermesvoice.core.voice.DestinationAllowlist.isValidSessionId(id) || row.optLong("row_id",-1)<0) continue
                    if(id in revoked || map(root,"removed").has(id) || map(root,"ignored").has(key)) continue
                    if(key!=com.rumi.hermesvoice.core.sessions.ReceivedConversations.identity(pair.second,id,row.optLong("row_id",-1),row.optString("uid"))) continue
                    val address="$id|${row.optLong("row_id",-1)}"
                    if(row.optBoolean("cancelled")) {
                        val cancelled=map(root,"cancelled_rows");check(cancelled.length()<2048 || cancelled.has(address));cancelled.put(address,true)
                        for(k in rows.keys().asSequence().toList()) if(rows.getJSONObject(k).let { it.optString("session_id")==id && it.optLong("row_id",-1)==row.optLong("row_id",-1) }) {
                            notifier.cancel(ReplyAlert(k,id))
                            map(root,"ignored").put(k,true);rows.remove(k)
                        }
                        continue
                    }
                    if(map(root,"cancelled_rows").has(address)) continue
                    if(rows.has(key)) {
                        // The same authenticated final may return with stricter Phone privacy.
                        // Keep original body/node and every posted/read/ACK bit; only tighten.
                        if(row.optBoolean("quiet",true) || row.optBoolean("private_origin")) {
                            if(hint?.optJSONObject("rows")?.has(key)==true) pendingQuiet(pair,version).add(key)
                            rows.getJSONObject(key).put("quiet",true)
                        }
                        continue
                    }
                    if(rows.length()>=512) {
                        val spent=rows.keys().asSequence().firstOrNull { rows.getJSONObject(it).let { r ->
                            r.optBoolean("read") && ((r.optBoolean("posted") && r.optBoolean("posted_ack")) ||
                                (r.optBoolean("covered") && r.optBoolean("covered_ack")))
                        } }
                        check(spent!=null);rows.remove(spent)
                    }
                    rows.put(key,JSONObject(row.toString()).put("posted",false).put("read",false)
                        .put("covered",false).put("covered_ack",false).put("posted_ack",false).put("read_ack",false))
                    fresh+=id
                }
                check(save(pair,version,root))
                if(fresh.isNotEmpty() && current(pair,version)) withContext(Dispatchers.Main.immediate) { if(current(pair,version)) arrived(fresh) }
                drain(pair,version,root)
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { if(current(pair,version)) availability("Reply recovery not saved. Check Watch storage and reconnect.") }
        } }
    }
    fun remove(ids:Set<String>) {
        if(ids.isEmpty()) return
        revoked.addAll(ids);ids.forEach(notifier::dismissConversation);app.alertOrder.forget(ids)
        val pair=binding()?:return;val version=epoch.get()
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(!current(pair,version)) return@withLock
            try {
                val root=load(pair);val rows=root.getJSONObject("rows");val ignored=map(root,"ignored")
                ids.forEach { map(root,"removed").put(it,true) }
                for(k in rows.keys().asSequence().toList()) if(rows.getJSONObject(k).optString("session_id") in ids) {
                    ignored.put(k,true);rows.remove(k)
                }
                val reads=map(root,"read_rows")
                for(k in reads.keys().asSequence().toList()) if(reads.optString(k) in ids) reads.remove(k)
                while(ignored.length()>2048) ignored.remove(ignored.keys().next())
                check(save(pair,version,root))
            } catch(_:Exception) { if(current(pair,version)) availability("Removed reply state not saved. Check Watch storage.") }
        } }
    }
    fun eligible(ids:Set<String>) {
        ids.forEach { revoked.remove(it) }
        val pair=binding()?:return;val version=epoch.get()
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(!current(pair,version)) return@withLock
            try {
                val root=load(pair);val removed=map(root,"removed");val found=ids.filter { removed.has(it) }
                if(found.isNotEmpty()) { found.forEach { removed.remove(it) };check(save(pair,version,root)) }
            } catch(_:Exception) { if(current(pair,version)) availability("Receive eligibility not saved. Check Watch storage.") }
        } }
    }
    fun recover() {
        if(blocked) return
        val pair=binding()?:return;val version=epoch.get()
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            try { if(current(pair,version)) drain(pair,version,load(pair)) }
            catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { if(current(pair,version)) availability("Reply recovery pending. Check Watch storage and notifications.") }
        } }
    }
    private suspend fun drain(pair:Pair<String,String>,version:Long,root:JSONObject) {
        if(!current(pair,version)) return
        // Foreground/reconnect recovery must recommit observed tightening BEFORE any OS post.
        // A false/throw may have written something, but is never positive durability authority.
        if(pendingQuiet(pair,version).isNotEmpty()) check(save(pair,version,root))
        val rows=root.getJSONObject("rows");var denied=false
        val through = map(root, "shown_through")
        var refused=false
        val kept=unrecorded(pair,version)
        // A shown row that is no longer owed here (cancelled, removed) holds nothing back.
        kept.entries.removeIf { (id,number) -> rows.keys().asSequence().none { rows.getJSONObject(it).let { r -> r.optString("session_id")==id && r.optLong("row_id",-1)==number && !r.optBoolean("posted") } } }
        for(k in rows.keys().asSequence().sortedByDescending { rows.getJSONObject(it).getLong("row_id") }) {
            if(!current(pair,version)) return
            val row=rows.getJSONObject(k)
            if(!row.optBoolean("posted") && !row.optBoolean("covered")) {
                if(row.getString("session_id") in revoked || map(root,"removed").has(row.getString("session_id"))) continue
                val alert=ReplyAlert(k,row.getString("session_id"))
                val number = row.getLong("row_id")
                val shown=kept[alert.storedSessionId]
                if(shown!=null && number<shown) { denied=true;continue }
                val post = when {
                    number <= through.optLong(alert.storedSessionId, -1) -> ReplyAlertOrder.Post.PASSED
                    // Shown already: here with its record refused, before a restart that lost it (still on screen), or as the direct alert the
                    // Phone names for this very answer.
                    shown==number || notifier.isShowing(alert) || row.optString("direct").let { it.isNotEmpty() && directShown(it) } -> ReplyAlertOrder.Post.SHOWN
                    else -> app.alertOrder.row(alert.storedSessionId,number) {
                        notifier.show(alert,null,row.optBoolean("quiet",true) || row.optBoolean("private_origin") || app.settings.value.privateAudio)
                    }
                }
                when(post) {
                    ReplyAlertOrder.Post.PASSED -> {
                        row.put("covered", true)
                        if (!save(pair,version,root)) { row.put("covered",false);denied=true;break }
                    }
                    ReplyAlertOrder.Post.SHOWN -> {
                        if(!current(pair,version) || row.getString("session_id") in revoked) {
                            notifier.cancel(alert);return
                        }
                        through.put(alert.storedSessionId, number)
                        row.put("posted",true)
                        kept[alert.storedSessionId]=number
                        if(!save(pair,version,root)) { row.put("posted",false);denied=true;break }
                        kept.remove(alert.storedSessionId)
                    }
                    ReplyAlertOrder.Post.REFUSED -> { denied=true;refused=true }
                }
            }
        }
        if(!current(pair,version)) return
        availability(if(denied) "Reply alerts pending. Allow Watch notifications and the New replies channel; check storage." else null)
        receipt(pair,version,root)
        // The Phone then keeps its own alert bridged to this Watch. Not a receipt: nothing is settled by it.
        if(!refused) toldRefused=null
        else if(toldRefused!=pair && current(pair,version) && send(pair,JSONObject().put("v",1).put("scope",pair.second).put("refused",true))) toldRefused=pair
    }
    private suspend fun send(pair:Pair<String,String>,json:JSONObject):Boolean =
        try { withTimeout(5_000) { Wearable.getMessageClient(app).sendMessage(pair.first,"/hv/v1/finals/receipt",json.toString().toByteArray()).await() };true }
        catch(cancelled:CancellationException) { if(cancelled !is TimeoutCancellationException) throw cancelled;false }
        catch(_:Exception) { false /* Retry on the next permitted connection/execution. */ }
    private suspend fun receipt(pair:Pair<String,String>,version:Long,root:JSONObject) {
        if(!current(pair,version)) return
        val rows=root.getJSONObject("rows");val reads=map(root,"read_rows")
        for(batch in (rows.keys().asSequence().toList()+reads.keys().asSequence().toList()).distinct().chunked(100)) {
            if(!current(pair,version)) return
            val json=JSONObject().put("v",1).put("scope",pair.second)
                .put("posted",JSONArray(batch.filter { rows.optJSONObject(it)?.let { r -> r.optBoolean("posted")&&!r.optBoolean("posted_ack") }==true }))
                .put("read",JSONArray(batch.filter { reads.has(it) || rows.optJSONObject(it)?.let { r -> r.optBoolean("read")&&!r.optBoolean("read_ack") }==true }))
            val covered = batch.filter { rows.optJSONObject(it)?.let { r -> r.optBoolean("covered") && !r.optBoolean("covered_ack") } == true }
            if (covered.isNotEmpty()) json.put("covered", JSONArray(covered))
            if(covered.isEmpty() && json.getJSONArray("posted").length()==0 && json.getJSONArray("read").length()==0) continue
            send(pair,json)
        }
    }
    fun acknowledged(node:String,bytes:ByteArray) {
        if(blocked || bytes.size>60_000) return
        val pair=binding()?:return;val version=epoch.get()
        val json=runCatching { JSONObject(String(bytes,Charsets.UTF_8)) }.getOrNull()?:return
        if(node!=pair.first || json.optInt("v")!=1 || json.optString("scope")!=pair.second) return
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(!current(pair,version)) return@withLock
            try {
                val root=load(pair);val rows=root.getJSONObject("rows");val reads=map(root,"read_rows")
                val posted=json.optJSONArray("posted")?:JSONArray();val read=json.optJSONArray("read")?:JSONArray()
                for(i in 0 until minOf(posted.length(),100)) rows.optJSONObject(posted.optString(i))?.let { if(it.optBoolean("posted")) it.put("posted_ack",true) }
                val covered=json.optJSONArray("covered")?:JSONArray()
                for(i in 0 until minOf(covered.length(),100)) rows.optJSONObject(covered.optString(i))?.let {
                    if(it.optBoolean("covered")) it.put("covered_ack",true)
                }
                for(i in 0 until minOf(read.length(),100)) { reads.remove(read.optString(i));rows.optJSONObject(read.optString(i))?.put("read_ack",true) }
                check(save(pair,version,root))
                if(read.length()>0 && current(pair,version)) withContext(Dispatchers.Main.immediate) { if(current(pair,version)) app.loadSessions() }
            } catch(_:Exception) { if(current(pair,version)) availability("Read receipt pending. Check Watch storage and reconnect.") }
        } }
    }
    fun displayed(id:String,messages:List<ReaderMessageRow>) {
        if(blocked || !visible(id) || id in revoked) return
        val pair=binding()?:return;val version=epoch.get()
        app.scope.launch(Dispatchers.IO) { mutex.withLock {
            if(!current(pair,version) || !visible(id)) return@withLock
            try {
                val root=load(pair);val rows=root.getJSONObject("rows");val reads=map(root,"read_rows")
                if(map(root,"removed").has(id)) return@withLock
                for(m in messages.filter { it.role=="assistant" && it.received && it.rowId>=0 && !it.truncated }) {
                    val key=com.rumi.hermesvoice.core.sessions.ReceivedConversations.identity(pair.second,id,m.rowId,m.messageUid)
                    check(reads.length()<4096 || reads.has(key)) { "Reconnect Phone to save more reads" }
                    reads.put(key,id);rows.optJSONObject(key)?.put("read",true)
                }
                if(save(pair,version,root)) receipt(pair,version,root)
                else availability("Read state not saved. Check Watch storage and reconnect.")
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { availability("Read state not saved. Check Watch storage and reconnect.") }
        } }
    }
    companion object { const val KEY="received_finals_v1" }
}
