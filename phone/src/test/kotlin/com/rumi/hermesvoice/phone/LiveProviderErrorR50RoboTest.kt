package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.phone.live.LiveCallDiagnostics
import com.rumi.hermesvoice.phone.live.LiveFailureStage
import com.rumi.hermesvoice.phone.live.LiveProviderError
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LiveProviderErrorR50RoboTest {
    private fun observe(raw: String): String = checkNotNull(
        LiveCallDiagnostics().failure(LiveFailureStage.PROVIDER_ERROR, false, LiveProviderError.from(raw))
    )

    @Test fun knownFieldFamiliesAndDocumentedCodeAreReportedAsFixedLabels() {
        val fields = mapOf(
            "session.input" to "SESSION_INPUT",
            "delegation_id" to "DELEGATION_ID",
            "content" to "CONTENT",
            "type" to "TYPE",
            "session.delegation.type" to "SESSION_DELEGATION_TYPE",
        )
        for ((rawField, label) in fields) {
            val record = observe("""{"type":"error","error":{"param":"$rawField","code":"immutable_field_update"}}""")
            assertTrue(record.endsWith("provider_field=$label provider_code=IMMUTABLE_FIELD_UPDATE"))
        }
    }

    @Test fun unlistedValuesAndAbsentValuesHaveDistinctFixedLabels() {
        val other = observe("""{"type":"error","error":{"param":"content.private-marker","code":"unlisted-code-marker",
            "message":"private-message-marker","type":"private-type-marker","client_event_id":"private-command-marker"}}""")
        assertTrue(other.endsWith("provider_field=OTHER provider_code=OTHER"))
        assertTrue(other.contains("provider_class=UNKNOWN command_correlated=true"))
        assertFalse(other.contains("marker"))
        for (raw in listOf("""{"type":"error"}""", """{"type":"error","error":{"param":null,"code":null}}""",
            """{"type":"error","error":{"param":"  ","code":""}}""")) {
            assertTrue(observe(raw).endsWith("provider_field=ABSENT provider_code=ABSENT"))
        }
        assertTrue(observe("""{"type":"error","error":{"param":["private-marker"],"code":42}}""")
            .endsWith("provider_field=OTHER provider_code=OTHER"))
    }

    @Test fun exactInvalidRequestCodeSpellingsAreFixedCategoriesWithoutEchoingPayload() {
        val codes = mapOf("invalid_value" to "INVALID_VALUE", "unknown_parameter" to "UNKNOWN_PARAMETER",
            "unsupported_value" to "UNSUPPORTED_VALUE")
        for ((raw, label) in codes) {
            val payload = """{"type":"error","error":{"type":"invalid_request_error","param":"type",
                "code":"$raw","message":"private-message-marker","client_event_id":"private-command-marker"}}"""
            val record = observe(payload)
            assertTrue(record.endsWith("provider_field=TYPE provider_code=$label"))
            assertFalse(record.contains("marker"))
            assertTrue(observe(payload.replace(raw, "$raw-private-marker"))
                .endsWith("provider_field=TYPE provider_code=OTHER"))
        }
    }
}
