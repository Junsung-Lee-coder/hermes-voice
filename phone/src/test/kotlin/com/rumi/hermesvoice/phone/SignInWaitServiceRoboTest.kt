package com.rumi.hermesvoice.phone

import android.app.Application
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import com.rumi.hermesvoice.core.auth.LoopbackCallbackResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SignInWaitServiceRoboTest {
    @Test
    fun waitPromotesServiceAndKeepsItThroughExchange() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(SignInWaitService::class.java).create()
        try {
            val service = controller.get()
            val result = runBlocking {
                runSignInWithForegroundService(
                    app,
                    awaitCallback = { foreground ->
                        startPendingService(app, service)
                        assertTrue(foreground.isCompleted)
                        assertTrue(foreground.await())
                        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
                        LoopbackCallbackResult.Code("fixture")
                    },
                    exchangeCode = {
                        assertFalse(shadowOf(service).isStoppedBySelf)
                        "completed"
                    },
                )
            }
            assertEquals("completed", result)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun cancellingSuspendedExchangeStopsService() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(SignInWaitService::class.java).create()
        try {
            val service = controller.get()
            runBlocking {
                var exchanging = false
                val signIn = launch(start = CoroutineStart.UNDISPATCHED) {
                    runSignInWithForegroundService(
                        app,
                        awaitCallback = {
                            startPendingService(app, service)
                            assertTrue(it.isCompleted)
                            assertTrue(it.await())
                            LoopbackCallbackResult.Code("fixture")
                        },
                        exchangeCode = {
                            exchanging = true
                            awaitCancellation()
                        },
                    )
                }
                assertTrue(exchanging)
                assertFalse(shadowOf(service).isStoppedBySelf)
                signIn.cancel()
                shadowOf(Looper.getMainLooper()).idle()
                signIn.join()
                assertTrue(signIn.isCancelled)
            }
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun serviceStopsWhenStartedWithoutAWait() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(app, SignInWaitService::class.java)
        val controller = Robolectric.buildService(SignInWaitService::class.java, intent).create()
        try {
            val service = controller.get()
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    private fun startPendingService(app: Application, service: SignInWaitService) {
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(SignInWaitService::class.java.name, intent.component?.className)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
    }
}
