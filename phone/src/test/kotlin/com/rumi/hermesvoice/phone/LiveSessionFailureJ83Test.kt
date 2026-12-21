package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.HermesHttpException
import com.rumi.hermesvoice.phone.live.liveSessionFailureCause
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveSessionFailureJ83Test {
    private class PrivateMarker : IOException("secret host, token and SDP")

    @Test fun wrappersExposeOnlyFixedNetworkCategories() {
        assertEquals("IO", liveSessionFailureCause(PrivateMarker()))
        assertEquals("IO>DNS", liveSessionFailureCause(IOException("secret", UnknownHostException("private"))))
        assertEquals("OTHER>IO>SOCKET_TIMEOUT", liveSessionFailureCause(
            IllegalStateException("secret", IOException("private", SocketTimeoutException("host")))))
        assertEquals("IO>TLS_HANDSHAKE", liveSessionFailureCause(IOException("token", SSLHandshakeException("cert"))))
        assertEquals("IO", liveSessionFailureCause(IOException("HTTP 503 timeout DNS")))
    }

    @Test fun onlyTypedHttpStatusWithinRangeIsPrinted() {
        assertEquals("IO>HTTP http=503", liveSessionFailureCause(IOException("secret", HermesHttpException(503, "body"))))
        assertEquals("HTTP", liveSessionFailureCause(HermesHttpException(600, "HTTP 401")))
    }

    @Test fun cyclicCausesAreBounded() {
        val outer = IOException("private")
        outer.initCause(IOException("secret", outer))
        assertEquals("IO>IO>IO>IO>IO>IO", liveSessionFailureCause(outer))
    }
}
