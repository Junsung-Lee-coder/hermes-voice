package com.rumi.hermesvoice.phone

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.diag.*
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.util.concurrent.ConcurrentLinkedQueue

/** Real Phone export/request and response listener; actual core Watch responder behind a
 * synthetic paired wire preserving the Watch listener's exact path/schema guard. The actual
 * Watch application/listener half is separately exercised by WatchLiveSuccessorR144 W04. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class PhoneWatchDiagR144RoboTest : PhoneRoboBase() {
    @Before fun setup() = baseSetUp()
    @After fun cleanup() = baseTearDown()
    private val requests = ConcurrentLinkedQueue<Pair<String, Int>>()
    private fun export(older: Boolean): JSONObject {
        val node = mockk<Node>(); every { node.id } returns "watch144"; every { node.isNearby } returns true
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(node)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val log = DiagLog(clock = { 9000L }).apply {
            record(DiagCode.LIVE_SETUP_FAILED, DiagOrigin.WATCH, stage = DiagStage.LIVE_ROUTE, fail = DiagFail.REFUSED, n = 17)
        }
        val responder = DiagWatchResponder(log, { DiagPersistStatus.NOT_ENABLED }, { DiagApp("fixture", 44, DiagBuild.UNAVAILABLE) })
        val listener = Robolectric.buildService(PhoneWatchListenerService::class.java).create().get()
        fun receive(source: String, bytes: ByteArray) {
            val event = mockk<MessageEvent>()
            every { event.path } returns WatchLinkPaths.DIAG_RESPONSE
            every { event.sourceNodeId } returns source; every { event.data } returns bytes
            listener.onMessageReceived(event)
        }
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            val path = secondArg<String>(); val bytes = thirdArg<ByteArray>()
            val request = DiagWire.decodeRequestAny(bytes)
            if (request != null) {
                requests += path to request.first
                val guardedSchema = when (path) {
                    "/hv/v1/diag/request3" -> if (older) null else DiagWireV2.SCHEMA_3
                    WatchLinkPaths.DIAG_REQUEST_V2 -> DiagWireV2.SCHEMA
                    WatchLinkPaths.DIAG_REQUEST -> DiagWire.SCHEMA
                    else -> null
                }
                if (guardedSchema == request.first) responder.answer(bytes)?.let { answer ->
                    // A correct salt from a foreign node still must not satisfy this export.
                    receive("foreign144", answer)
                    receive("watch144", answer)
                }
            }
            Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        return try { JSONObject((runBlocking { app.diagnostics.export() } as DiagExportResult.Ready).file.readText()) }
        finally { listener.onDestroy() }
    }
    @Test fun D01_newestPhoneRequestActuallyUsesTheSchema3WatchPathAndExportsItsLiveEvents() {
        val report = export(false); val watch = report.getJSONObject("watch")
        assertEquals("R144 D01: schema3 request must not fall through the schema1 path into a schema2-only export", 3, watch.getInt("schema"))
        assertEquals(listOf("/hv/v1/diag/request3" to 3), requests.toList())
        assertTrue(watch.getJSONArray("events").toString().contains("live_setup_failed"))
        assertFalse(report.toString().contains("watch144")); assertFalse(report.toString().contains("foreign144"))
    }
    @Test fun C01_anOlderWatchStillReceivesTheSchema2FallbackInsteadOfAnInventedSchema3Answer() {
        val watch = export(true).getJSONObject("watch")
        assertEquals(2, watch.getInt("schema")); assertEquals("reachable", watch.getString("status"))
        assertEquals(2, requests.last().second)
        assertFalse(watch.getJSONArray("events").toString().contains("live_setup_failed"))
    }
}
