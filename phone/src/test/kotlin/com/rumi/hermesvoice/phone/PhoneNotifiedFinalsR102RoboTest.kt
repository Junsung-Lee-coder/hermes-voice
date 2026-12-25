package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.sessions.OwnedSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R102 (Owner94/102 coverage): a late final reply this phone only ever showed as a reply notification (the conversation was never opened
 * since it arrived) is kept on its private disk through that notification ingress, and a fresh application object over the same files
 * shows it in the conversation before the server answers. Real list refresh, FinalRecovery reconcile and reply alert against the dashboard
 * contract double; synthetic rows only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneNotifiedFinalsR102RoboTest : PhoneNavRoboBase() {
    class R102Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    private val latches = ArrayList<CountDownLatch>()

    @After fun r102Close() {
        latches.forEach { it.countDown() }
        fake.messagesHook = null
        stores.forEach { it.clear() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R102Setup("not reached: $what")
    }

    private fun answers() = app.getSystemService(NotificationManager::class.java).activeNotifications.filter {
        it.notification.channelId in setOf("reply_arrival", "reply_arrival_quiet") && it.replyIdentity?.endsWith("#notice") == false
    }

    @Test fun F01_aReplyOnlyEverShownAsANotificationComesBackFromDiskInAColdApp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val id = titled("Notified", "r102-notified")
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.clear() }
        val session: OwnedSession = app.wiring().core.sessions.registry.find(id) ?: throw R102Setup("not owned")
        val vm = showing()
        fake.injectFinalRow(id, "r102 notified final words", 500.0, "r102-notified-final")
        vm.refresh()
        until("the final reply is alerted as a notification") { answers().isNotEmpty() }
        if (vm.state.value.history.any { it.text == "r102 notified final words" }) throw R102Setup("the reply was shown in a chat, not only notified")
        settle()
        val entered = AtomicInteger(); val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, _, _ -> entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)); 0 }
        // A fresh application object over this app's files that is its own application context (R29's construction): the screen model
        // made from it ([PhoneApp.from]) uses only it and what it reads from disk, never the first object's memory.
        val next = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = next }
        ReflectionHelpers.callInstanceMethod<Void>(next, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(next) !== next) throw R102Setup("the cold application is not its own application context")
        next.onCreate()
        colds += next
        val store = ViewModelStore(); stores += store
        val restored = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(next))[PhoneViewModel::class.java]
        restored.open(session)
        until("the cold app's read waits for the server") { entered.get() > 0 }
        assertTrue("the reply shown only as a notification is back from this phone's disk: ${restored.state.value.history.map { it.text }}",
            restored.state.value.history.any { it.text == "r102 notified final words" })
    }
}
