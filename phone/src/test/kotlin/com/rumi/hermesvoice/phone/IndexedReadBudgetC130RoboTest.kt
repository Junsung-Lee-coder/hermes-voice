package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import java.io.File
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.FileInputStream
import java.nio.file.Path
import java.time.Duration
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import kotlinx.coroutines.Job



@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class IndexedReadBudgetC130RoboTest : PhoneRoboBase() {
    @Before fun setup() = baseSetUp()
    @After fun cleanup() { try { closeFixture130(app) { pump() } } finally { baseTearDown() } }
    private val budget = 512L * 1024
    @Test fun I01_coldNewInitAndFirstOfferDoNotReadWholeTurnsAndLinesCorpus() {
        app.wiring()
        val stable = app.sessionListScope() ?: throw C130Setup("no stable account")
        val ns = app.bodyScope() ?: throw C130Setup("no namespace")
        repeat(400) { i ->
            if (!app.messageArchive.keepTurn(MessageArchive.KeptTurn(100_000L+i, stable, ns, "new-$i|"+"x".repeat(2048), null, NewChatPhase.NOT_SENT.name))) throw C130Setup("turn fixture not committed")
            if (app.messageArchive.keepLine(stable, ns, "New chat: line-$i|"+"y".repeat(2048)) == null) throw C130Setup("line fixture not committed")
        }
        // All fixture bodies were genuinely written through the current public store API.
        val root = File(app.noBackupFilesDir, "messages_v1")
        val measured = FixtureIO130.measure(root) {
            val cold = NewChatSends(app.appScope, app)
            val offered = cold.takeRetained { app.asyncActionCurrent(it) }
            val unsaid = cold.takeUnsaid { app.asyncActionCurrent(it) }
            offered to unsaid
        }
        assertEquals((100_000L..100_007L).toList(), measured.value.first.map { it.id })
        assertTrue(measured.value.second?.contains("line-0|") == true)
        assertTrue("an 8-request/4-line head cannot hydrate 800 retained body files: ${measured.readBytes}", measured.readBytes <= budget)
        assertTrue("reading New never submits", fake.rawPrompts.isEmpty())
    }
    private fun corpus(): Pair<File, FileBodyArchive> {
        val root = File(app.noBackupFilesDir, "c130-older-corpus")
        val archive = FileBodyArchive(root)
        val rows = (1L..12_800L).map { HistoryMessage(it, "user", "older-$it|"+"z".repeat(512), it.toDouble()) }
        if (!archive.putPage("stable", "conversation", rows, rows.map { it.rowId }, rows.size, false, true)) throw C130Setup("older corpus not committed")
        if (archive.count("stable", "conversation") != rows.size) throw C130Setup("fixture count not complete")
        return root to archive
    }
    @Test fun I02_olderWindowDoesNotRereadEveryNewerRawBucket() {
        val (root, _) = corpus()
        val cold = FileBodyArchive(root)
        val measured = FixtureIO130.measure(root) { cold.window("stable", "conversation", 1281L, 50) }
        assertEquals((1231L..1280L).toList(), measured.value?.messages?.map { it.rowId })
        assertTrue("a 50-row older page cannot reread the whole newer corpus: ${measured.readBytes}", measured.readBytes <= budget)
    }
    @Test fun I03_newestBoundedBodyReadIsAPositiveObserverControl() {
        val (root, _) = corpus()
        val measured = FixtureIO130.measure(root) { FileBodyArchive(root).window("stable", "conversation", Long.MAX_VALUE, 50) }
        assertEquals(50, measured.value?.messages?.size)
        assertTrue("positive target body reads, not an unexercised observer", measured.readBytes > 0)
        assertTrue("newest body-byte control", measured.readBytes <= budget)
        // This does NOT prove bounded directory listing or parse counts. UidIndex256split is not targeted.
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




/** Test-owned Application shutdown only, not runtime/service administration. */
internal fun closeFixture130(app: PhoneApp, pump: () -> Unit) {
    app.live.end()
    PhoneLiveVoiceService.running?.finish()
    PhoneWakeService.running?.finish()
    val jobs = listOfNotNull(app.mainScope.coroutineContext[Job], app.appScope.coroutineContext[Job])
    jobs.forEach { it.cancel() }
    app.existingWiring()?.connector?.close()
    app.http.dispatcher.cancelAll()
    val end = System.nanoTime() + 10_000_000_000L
    while (jobs.any { !it.isCompleted } && System.nanoTime() < end) { pump(); Thread.sleep(10) }
    if (jobs.any { !it.isCompleted }) throw C130Setup("test-owned Application coroutine lifetime not closed")
    app.http.connectionPool.evictAll()
    app.http.dispatcher.executorService.shutdown()
    if(!app.http.dispatcher.executorService.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)) throw C130Setup("test-owned HTTP executor not closed")
}
