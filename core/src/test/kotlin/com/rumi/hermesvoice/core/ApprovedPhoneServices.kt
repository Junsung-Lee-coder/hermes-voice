package com.rumi.hermesvoice.core

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.w3c.dom.Element
import org.xml.sax.InputSource

/** The six approved Phone services cover relay, wake, manual capture, the Watch link, Live voice, and dashboard sign-in. */
internal fun assertApprovedPhoneServiceCohort(manifest: String) {
    val approved = setOf(
        ".PhoneRelayService", ".PhoneWakeService", ".PhoneManualService", ".PhoneWatchListenerService",
        ".live.PhoneLiveVoiceService", ".SignInWaitService"
    )
    val actual = Regex("""<service\s+android:name="([^"]+)"""").findAll(manifest).map { it.groupValues[1] }.toSet()
    assertEquals("only the six approved Phone services", approved, actual)
    assertEquals("no duplicate or additional service", approved.size, Regex("<service\\s").findAll(manifest).count())
    val live = manifest.substringAfter("android:name=\".live.PhoneLiveVoiceService\"").substringBefore("/>")
    assertTrue("Live service is not exported", live.contains("android:exported=\"false\""))
    assertTrue("Live service declares paired connectedDevice plus independent Phone microphone/media types", live.contains("android:foregroundServiceType=\"connectedDevice|microphone|mediaPlayback\""))
    assertSignInWaitServiceDeclaration(manifest)
}

internal fun assertSignInWaitServiceDeclaration(manifest: String) {
    val android = "http://schemas.android.com/apk/res/android"
    val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(InputSource(StringReader(manifest)))
    val services = document.getElementsByTagName("service")
    val signInServices = (0 until services.length).map { services.item(it) as Element }
        .filter { it.parentNode.nodeName == "application" && it.getAttributeNS(android, "name") == ".SignInWaitService" }
    assertEquals("one .SignInWaitService declaration", 1, signInServices.size)
    val service = signInServices.single()
    assertEquals(".SignInWaitService is private", "false", service.getAttributeNS(android, "exported"))
    assertEquals(".SignInWaitService has the specialUse type", "specialUse", service.getAttributeNS(android, "foregroundServiceType"))

    val properties = service.getElementsByTagName("property")
    assertTrue(".SignInWaitService declares a non-blank special-use subtype", (0 until properties.length).any {
        val property = properties.item(it) as Element
        property.parentNode == service &&
            property.getAttributeNS(android, "name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" &&
            property.getAttributeNS(android, "value").isNotBlank()
    })
}
