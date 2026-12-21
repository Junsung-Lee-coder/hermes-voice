package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.phone.live.LiveCallDiagnostics
import com.rumi.hermesvoice.phone.live.LiveCatalogueDelivery
import com.rumi.hermesvoice.phone.live.LiveFailureStage
import com.rumi.hermesvoice.phone.live.LiveMediaPath
import com.rumi.hermesvoice.phone.live.LiveProviderError
import com.rumi.hermesvoice.phone.live.LiveStartupInput
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LiveCallDiagnosticsR49Test {
    @Test fun startupFlagsFollowSerializedWakeAndCueAtTheBudgetBoundary() {
        val wake = "synthetic wake question"
        val uncued = LiveStartupInput.prepare(emptyList(), null, emptyList(), null)
        val prompt = uncued.history.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        val fillsBudget = LiveStartupInput.MAX_COST - prompt.toByteArray().size - wake.toByteArray().size - 3 * 128
        val replay = listOf(LiveTextMessage("assistant", "r".repeat(fillsBudget)))
        val withoutRoom = LiveStartupInput.prepare(emptyList(), null, replay, wake)
        assertTrue(withoutRoom.wakeSeed)
        assertFalse(withoutRoom.wakeCue)
        assertEquals(prompt, withoutRoom.history.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(wake, withoutRoom.history.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("text"))

        val pending = LiveStartupInput.prepare(null, null, emptyList(), wake)
        val diagnostic = LiveCallDiagnostics()
        assertEquals("stage=SETUP path=WATCH_DIRECT startup_catalog=PENDING wake_seed=true wake_cue=true",
            diagnostic.setup(LiveMediaPath.WATCH_DIRECT, false, pending.wakeSeed, pending.wakeCue))
        assertFalse(uncued.wakeSeed)
        assertFalse(uncued.wakeCue)
    }

    @Test fun providerErrorCarriesOnlyAllowlistedClassAndCorrelationPresence() {
        val raw = """{"type":"error","event_id":"never-log-this-event","error":{"type":"invalid_request_error","code":"never-log-this-code","message":"never-log-this-text","param":"never-log-this-field","client_event_id":"never-log-this-command"}}"""
        val observed = LiveProviderError.from(raw)
        assertEquals(LiveProviderError(LiveProviderError.Category.INVALID_REQUEST, true, LiveProviderError.Field.OTHER, LiveProviderError.Code.OTHER), observed)
        assertEquals(LiveProviderError(LiveProviderError.Category.UNKNOWN, false, LiveProviderError.Field.ABSENT, LiveProviderError.Code.ABSENT), LiveProviderError.from(
            """{"type":"error","error":{"type":"never-log-this-class","client_event_id":{"bad":"shape"}}}"""))
        assertEquals(LiveProviderError(LiveProviderError.Category.UNKNOWN, false, LiveProviderError.Field.ABSENT, LiveProviderError.Code.ABSENT), LiveProviderError.from(
            """{"type":"error","client_event_id":"wrong-level","error":{"client_event_id":"  "}}"""))
        val diagnostic = LiveCallDiagnostics()
        diagnostic.setup(LiveMediaPath.WATCH_DIRECT, false, true, true)
        diagnostic.catalogueDelivery = LiveCatalogueDelivery.SEND_ACCEPTED
        assertEquals("stage=POST_START_FAILURE substage=PROVIDER_ERROR path=WATCH_DIRECT startup_catalog=PENDING " +
            "wake_seed=true wake_cue=true dialect=PUBLIC catalog_send=SEND_ACCEPTED output=NOT_REACHED focus_paused=false " +
            "provider_class=INVALID_REQUEST command_correlated=true provider_field=OTHER provider_code=OTHER",
            diagnostic.failure(LiveFailureStage.PROVIDER_ERROR, false, observed))
    }

    @Test fun iceSignalIsTheExactSharedWebRtcSentinelAndKeepsItsOwnSubstage() {
        assertTrue(LiveProviderError.isIceSignal("""{"type":"error"}"""))
        assertFalse(LiveProviderError.isIceSignal("""{"type":"error","error":{}}"""))
        assertFalse(LiveProviderError.isIceSignal("""{"type":"error","event_id":"synthetic"}"""))
        val diagnostic = LiveCallDiagnostics()
        diagnostic.setup(LiveMediaPath.WATCH_DIRECT, true, true, false)
        assertEquals("stage=POST_START_FAILURE substage=RTC_ICE_SIGNAL path=WATCH_DIRECT startup_catalog=VERIFIED " +
            "wake_seed=true wake_cue=false dialect=PUBLIC catalog_send=NOT_ATTEMPTED output=NOT_REACHED focus_paused=false",
            diagnostic.failure(LiveFailureStage.RTC_ICE_SIGNAL, false, null))
    }

    @Test fun firstOutputAndFailureAreEachReportedOnceWithTheirOwnFacts() {
        val diagnostic = LiveCallDiagnostics()
        diagnostic.setup(LiveMediaPath.WATCH_RELAY, false, false, false)
        assertNull(diagnostic.setup(LiveMediaPath.WATCH_RELAY, false, false, false))
        assertNull(diagnostic.firstOutput(nonblank = false, routeAdmitted = true))
        assertEquals("stage=FIRST_OUTPUT path=WATCH_RELAY startup_catalog=PENDING wake_seed=false wake_cue=false dialect=PUBLIC output=ROUTE_UNADMITTED",
            diagnostic.firstOutput(nonblank = true, routeAdmitted = false))
        assertNull(diagnostic.firstOutput(nonblank = true, routeAdmitted = true))
        diagnostic.catalogueDelivery = LiveCatalogueDelivery.SEND_REFUSED
        assertEquals("stage=POST_START_FAILURE substage=CATALOG_SEND_REFUSED path=WATCH_RELAY startup_catalog=PENDING " +
            "wake_seed=false wake_cue=false dialect=PUBLIC catalog_send=SEND_REFUSED output=ROUTE_UNADMITTED focus_paused=true",
            diagnostic.failure(LiveFailureStage.CATALOG_SEND_REFUSED, true, null))
        assertNull(diagnostic.failure(LiveFailureStage.WATCH_END, false, null))
        val next = LiveCallDiagnostics()
        next.setup(LiveMediaPath.PHONE, true, false, false)
        assertTrue(next.firstOutput(nonblank = true, routeAdmitted = true)?.endsWith("output=ROUTE_ADMITTED") == true)
    }
}
