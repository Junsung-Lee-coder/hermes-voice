package com.rumi.hermesvoice.watch

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.*
import io.mockk.*
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Job
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.FileInputStream
import java.nio.file.Path



@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk=[34], shadows=[RecordingVibratorShadow::class])
class WatchLiveLifetimeC130RoboTest {
    private lateinit var original: WatchApp
    private val apps = ArrayList<WatchApp>()
    private val requests = ConcurrentLinkedQueue<ReaderRequest>()
    @Volatile private var online = true
    private val account = "b".repeat(64)
    private val phone = "phone-node"
    private fun pump() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    private fun await(done: () -> Boolean): Boolean {
        val end = System.nanoTime()+10_000_000_000L
        do { pump(); if (done()) return true; Thread.sleep(10) } while (System.nanoTime()<end)
        return done()
    }
    private fun until(why: String, done: () -> Boolean) { if (!await(done)) throw C130Setup(why) }
    private fun stop(app: WatchApp) {
        app.onForeground(false)
        val job = app.scope.coroutineContext[Job] ?: throw C130Setup("Watch scope has no Job")
        job.cancel(); until("Watch fixture lifetime not closed") { job.isCompleted }
        val executor=app.javaClass.getDeclaredField("diagExecutor").also { it.isAccessible=true }.get(app) as java.util.concurrent.ExecutorService
        executor.shutdown()
        if(!executor.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)) throw C130Setup("test-owned Watch diagnostic executor not closed")
    }
    @Before fun setup() {
        original = RuntimeEnvironment.getApplication() as WatchApp
        mockkStatic(Wearable::class)
        val node = mockk<Node>(); every { node.id } returns phone; every { node.isNearby } returns true; every { node.displayName } returns "synthetic Phone"
        val info = mockk<CapabilityInfo>(); every { info.nodes } answers { if (online) setOf(node) else emptySet() }; every { info.name } returns WatchLinkPaths.CAPABILITY_PHONE
        val caps = mockk<CapabilityClient>()
        every { caps.addListener(any<CapabilityClient.OnCapabilityChangedListener>(), any<String>()) } returns Tasks.forResult(null)
        every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (!online) Tasks.forException<Int>(IOException("C130 no Phone")) else {
                if (secondArg<String>() == WatchLinkPaths.READER_REQUEST) ReaderRequest.decode(thirdArg<ByteArray>())?.let { requests += it }
                Tasks.forResult(1)
            }
        }
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun cleanup() {
        try { (apps+original).distinct().forEach { stop(it) } } finally { unmockkAll() }
    }
    private fun cold(): WatchApp {
        val fresh = WatchApp(); val context = object:ContextWrapper(original.baseContext) { override fun getApplicationContext():Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh,"attach",ClassParameter.from(Context::class.java,context))
        fresh.onCreate(); apps += fresh; return fresh
    }
    private fun take(kind: ReaderKind): ReaderRequest {
        var found: ReaderRequest? = null
        until("supported reader request missing: ${kind.wire}") { found=requests.firstOrNull { it.kind == kind }; found != null }
        return found!!.also { requests.remove(it) }
    }
    private fun rows(app: WatchApp) = app.reader.value.fixed?.history?.messages.orEmpty()
    private fun response(app: WatchApp, r: ReaderResponse) { app.onReaderResponse(phone,r.encode()); pump() }
    private fun mirror() = WatchLiveMirror(File(original.noBackupFilesDir,"live_mirror_v1"))
    @Test fun M01_allShownLiveRowsPageOfflinePastTwoHundredAfterFreshApplication() {
        val all = (0 until 300).map { ReaderMessageRow(10_000L+it,if(it%2==0) "user" else "assistant","c130-mirror-$it",false) }
        val app=cold(); app.loadSessions(); pump()
        val listed=take(ReaderKind.SESSIONS)
        response(app,ReaderResponse(listed.reqId,ReaderKind.SESSIONS,true,scope=account,sessions=listOf(ReaderSessionRow("20260101_120000_c130","Chat","c130","",1.0))))
        until("stable Phone/account title binding did not commit before cold restore") {
            original.localStore.getString("reader_session_titles_v1")?.let {
                val saved=org.json.JSONObject(it)
                saved.optString("phone")==phone && saved.optString("scope")==account
            }==true
        }
        app.openFixedReader(FixedReader.LIVE); pump()
        var request=take(ReaderKind.LIVE)
        val shown=LinkedHashSet<Long>()
        while (shown.size < all.size) {
            val end=(all.size-request.offset).coerceAtLeast(0); val from=(end-request.limit).coerceAtLeast(0); val page=all.subList(from,end)
            if(page.isEmpty()) throw C130Setup("online page walk did not advance")
            response(app,ReaderResponse(request.reqId,ReaderKind.LIVE,true,scope=account,messages=page,offset=request.offset,nextOffset=request.offset+page.size,hasOlder=from>0))
            if (!rows(app).map { it.rowId }.containsAll(page.map { it.rowId })) throw C130Setup("online Live page was not actually shown")
            shown += rows(app).map { it.rowId }
            until("shown page did not commit to this Watch's own public mirror") { mirror().read("$phone|$account")?.rows?.map { it.rowId }?.containsAll(shown) == true }
            if (shown.size == all.size) break
            app.loadFixedOlder(); pump(); request=take(ReaderKind.LIVE)
        }
        if (shown.size <= 200) throw C130Setup("deep cohort never exercised")
        stop(app); online=false
        val fresh=cold(); fresh.openFixedReader(FixedReader.LIVE); pump()
        until("no positive restored offline Live window") { rows(fresh).isNotEmpty() && fresh.reader.value.fixed?.history?.pendingReqId == null }
        val seen=LinkedHashSet(rows(fresh).map { it.rowId })
        repeat(16) {
            fresh.loadFixedOlder(); pump()
            until("offline older request failed to settle") { fresh.reader.value.fixed?.history?.pendingReqId == null }
            seen += rows(fresh).map { it.rowId }
        }
        assertEquals("every genuinely shown Live row can be paged locally without the Phone, not only newest200", all.map { it.rowId }.toSet(), seen.toSet())
        assertFalse(fresh.live.state.value.active)
        assertFalse(fresh.talk.value.phase == WatchPhase.RECORDING)
    }
    @Test fun M02_newShownLivePageDoesNotReadAndRewriteOneGrowingWholeAccountFile() {
        val root=File(original.noBackupFilesDir,"c130-mirror-io"); val mirror=WatchLiveMirror(root); val key="$phone|$account"
        val all=(0 until 1200).map { ReaderMessageRow(20_000L+it,"user","saved-$it|"+"x".repeat(1000),false) }
        if(all.any { it.text.length>WatchReaderLimits.MAX_TEXT_CHARS }) throw C130Setup("fixture exceeds current reader text shape")
        val pages=all.chunked(WatchReaderLimits.MAX_PAGE_MESSAGES).asReversed()
        pages.forEachIndexed { i,page ->
            if(!mirror.put(key,page,emptySet(),i>0,i<pages.lastIndex)) throw C130Setup("supported bounded page seed refused")
        }
        if(mirror.read(key)?.rows?.size!=all.size) throw C130Setup("whole fixture not genuinely saved/read")
        val added=ReaderMessageRow(30_000L,"assistant","new-shown-words",false)
        val io=FixtureIO130.measure(root) { mirror.put(key,listOf(added),emptySet(),false,true) }
        if(!io.value) throw C130Setup("new page refused rather than exercising IO budget")
        assertEquals(1201,WatchLiveMirror(root).read(key)?.rows?.size)
        assertTrue("one new shown row cannot reread whole account body: ${io.readBytes}",io.readBytes<=512L*1024)
        assertTrue("one new shown row cannot rewrite whole account body: ${io.writtenBytes}",io.writtenBytes<=512L*1024)
    }
}


// Test-source only. Reflection keeps jdk.jfr out of the Android compile classpath.


class C130Setup(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Actual JVM read/write byte events, not source grep, elapsed-time performance or file-length estimates.
 * Requires the frozen native JDK17. A missing event/capability is SETUP_ERROR, never behavioral RED.
 * Directory enumeration, JSON parse counts, OS cache misses and physical fsync are NOT measured.
 */
internal object FixtureIO130 {
    data class Sample<T>(val value: T, val readBytes: Long, val writtenBytes: Long, val readEvents: Int, val writeEvents: Int)
    private fun type(name: String): Class<*> = ClassLoader.getSystemClassLoader().loadClass(name)
    fun <T> measure(root: File, op: () -> T): Sample<T> {
        val canary = File(root, "c130-io-canary.bin")
        check(root.isDirectory || root.mkdirs())
        val positive = ByteArray(16_384) { (it % 127).toByte() }
        canary.writeBytes(positive)
        val recordingClass = try { type("jdk.jfr.Recording") } catch (e: Exception) { throw C130Setup("JDK17 JFR missing", e) }
        val recording = recordingClass.getConstructor().newInstance()
        val eventSettings = type("jdk.jfr.EventSettings")
        val dump = File.createTempFile("c130-private-", ".jfr", root.parentFile)
        var started = false
        try {
            for (event in listOf("jdk.FileRead", "jdk.FileWrite")) {
                val settings = recordingClass.getMethod("enable", String::class.java).invoke(recording, event)
                eventSettings.getMethod("withThreshold", Duration::class.java).invoke(settings, Duration.ZERO)
                eventSettings.getMethod("withoutStackTrace").invoke(settings)
            }
            recordingClass.getMethod("start").invoke(recording); started = true
            val observed = FileInputStream(canary).use { it.readBytes() }
            if (!observed.contentEquals(positive)) throw C130Setup("positive read bytes changed")
            val value = op()
            recordingClass.getMethod("stop").invoke(recording); started = false
            recordingClass.getMethod("dump", Path::class.java).invoke(recording, dump.toPath())
            val events = type("jdk.jfr.consumer.RecordingFile").getMethod("readAllEvents", Path::class.java).invoke(null, dump.toPath()) as List<*>
            val eventClass = type("jdk.jfr.consumer.RecordedEvent")
            val objectClass = type("jdk.jfr.consumer.RecordedObject")
            val eventTypeClass = type("jdk.jfr.EventType")
            val prefix = root.absolutePath.replace('\\', '/') + "/"
            val positivePath = canary.absolutePath.replace('\\', '/')
            var positiveBytes = 0L; var reads = 0L; var writes = 0L; var readEvents = 0; var writeEvents = 0
            for (event in events) {
                val et = eventClass.getMethod("getEventType").invoke(event)
                val name = eventTypeClass.getMethod("getName").invoke(et) as String
                if (name != "jdk.FileRead" && name != "jdk.FileWrite") continue
                val path = (objectClass.getMethod("getString", String::class.java).invoke(event, "path") as? String)?.replace('\\', '/') ?: continue
                val n = (objectClass.getMethod("getLong", String::class.java).invoke(event, if (name == "jdk.FileRead") "bytesRead" else "bytesWritten") as Long).coerceAtLeast(0)
                if (path == positivePath) { if (name == "jdk.FileRead") positiveBytes += n; continue }
                if (!path.startsWith(prefix)) continue
                if (name == "jdk.FileRead") { reads += n; readEvents++ } else { writes += n; writeEvents++ }
            }
            if (positiveBytes != positive.size.toLong()) throw C130Setup("JFR positive read event missing/truncated: $positiveBytes")
            println("C130_IO read_bytes=$reads write_bytes=$writes read_events=$readEvents write_events=$writeEvents positive_bytes=$positiveBytes")
            return Sample(value, reads, writes, readEvents, writeEvents)
        } catch (e: C130Setup) { throw e }
        catch (e: ReflectiveOperationException) { throw C130Setup("JFR runtime/decoder not qualified", e) }
        finally {
            if (started) runCatching { recordingClass.getMethod("stop").invoke(recording) }
            recordingClass.getMethod("close").invoke(recording)
            check(dump.delete() || !dump.exists()); check(canary.delete() || !canary.exists())
        }
    }
}
