package com.rumi.hermesvoice.phone

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.attachments.AttachmentRef
import com.rumi.hermesvoice.core.attachments.RefKind
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Actual public Phone send/preview -> real ChatService/repository/client and HTTP refresh.
 * Browser completion, Android keystore and Wear transport are synthetic, as in PhoneRoboBase.
 * No private completion injection. Every held HTTP worker and caller is released/joined in finally. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[34],qualifiers="w411dp-h1280dp")
class PhoneAsyncAuthOriginR9hRoboTest : PhoneNavRoboBase() {
    private val key="session_list_titles_v1"
    private val ref=AttachmentRef(RefKind.FILE,"/synthetic/r9h.txt","r9h.txt")
    private fun listJob(m: PhoneViewModel)=PhoneViewModel::class.java.getDeclaredField("listJob").also { it.isAccessible=true }.get(m) as? Job
    private fun viewerJob(m: PhoneViewModel)=PhoneViewModel::class.java.getDeclaredField("viewerJob").also { it.isAccessible=true }.get(m) as? Job
    /** R102 (Native88 C01): the completion of this send's own exact request by causal identity ([exactSendOf]: its request id until the
     * application's send custody releases it), not "the only new application-scope child", which other concurrent work can break. */
    private fun sendJob(m: PhoneViewModel): Job = exactSendOf(app, m, "synthetic r9h text")
    private fun signInB(m: PhoneViewModel, b: String): HermesBearerSession {
        m.signOut()
        fake.rows.keys.filter { it!=b }.forEach { fake.setCreatedSource(it,"discord") }
        fake.accessToken="synthetic-B-access";fake.refreshToken="synthetic-B-refresh"
        val auth=HermesBearerSession(fake.accessToken,fake.refreshToken,null,"basic","account-B")
        mockkStatic("com.rumi.hermesvoice.phone.SignInKt")
        try {
            coEvery { runNativeSignIn(any(),any()) } coAnswers { app.tokens.save(auth);"Signed in (synthetic browser completion)" }
            m.signIn()
            waitFor("B public sign-in actually publishes real list") { m.state.value.signedIn && shown(m)==listOf(b) && listJob(m)?.isCompleted==true }
            waitFor("B durable title snapshot") { app.localStore.getString(key)?.contains(b)==true && app.localStore.getString(key)?.contains(app.sessionListScope()!!)==true }
        } finally { unmockkStatic("com.rumi.hermesvoice.phone.SignInKt") }
        return auth
    }
    private fun stale(status: Int, preview: Boolean, replace: Boolean=false) {
        val a=titled("A title","r9h-a");val b=titled("B title","r9h-b")
        seed(a,2,"A");seed(b,2,"B")
        var m=showWith(a,b);openSettled(m,a)
        waitFor("A initial list closes") { listJob(m)?.isCompleted==true }
        fake.storedFiles[ref.path]="text/plain" to "A file".toByteArray()
        val original=fake.server.dispatcher
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val bEntered=CountDownLatch(1);val bRelease=CountDownLatch(1)
        fake.server.dispatcher=object: Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response=original.dispatch(request)
                if(request.requestUrl!!.encodedPath=="/auth/native/refresh") {
                    entered.countDown();check(release.await(30,TimeUnit.SECONDS)) { "A release timeout" }
                    return if(status==400) MockResponse().setResponseCode(400).setBody("{\"error\":\"session_expired\"}") else response
                }
                return response
            }
        }
        fake.refreshAccepted=status==200
        fake.rejectAccessTokens=setOf(fake.accessToken)
        var old: Job?=null;var currentList: Job?=null
        try {
            old=if(preview) { openStoredAttachmentFixture(fake,m,a,ref);viewerJob(m)!! } else sendJob(m)
            waitFor("A real REST rejection/refresh is held before response") { entered.count==0L }
            check(!old.isCompleted && fake.refreshes==1)
            if(replace) {
                check(!preview)
                controller!!.get().viewModelStore.clear()
                m=ViewModelProvider(controller!!.get())[PhoneViewModel::class.java]
                check(m.state.value.pendingSends.isNotEmpty())
            }
            val auth=signInB(m,b)
            m.open(m.state.value.conversations.single().owned)
            waitFor("B real selection and history published") { m.state.value.selected?.storedSessionId==b && m.state.value.history.any { it.text.startsWith("B-") } }
            val history=m.state.value.history;val saved=app.localStore.getString(key)
            fake.listPageHook={ _,_ -> bEntered.countDown();check(bRelease.await(30,TimeUnit.SECONDS)) { "B release timeout" } }
            m.refresh();waitFor("B current independent list refresh held") { bEntered.count==0L }
            currentList=listJob(m)!!
            val viewer=m.state.value.viewer
            release.countDown();waitFor("A old caller naturally completes") { old.isCompleted };settle()
            assertEquals("real token compare-commit preserves B",auth,app.tokens.load())
            assertTrue("old A auth result must not invalidate B signed-in UI",m.state.value.signedIn)
            assertEquals(listOf(b),shown(m));assertEquals(b,m.state.value.selected?.storedSessionId)
            assertEquals(history,m.state.value.history);assertEquals(saved,app.localStore.getString(key))
            assertFalse("A cannot cancel B refresh",currentList.isCancelled)
            if(preview) assertEquals("A cannot publish its viewer into B",viewer,m.state.value.viewer)
            assertTrue("A must not submit a prompt",fake.prompts.isEmpty())
            bRelease.countDown();waitFor("B refresh naturally completes") { currentList.isCompleted }
        } finally {
            release.countDown();bRelease.countDown();fake.listPageHook=null
            old?.let { waitFor("finally joins old caller") { it.isCompleted } }
            currentList?.let { waitFor("finally joins B refresh") { it.isCompleted } }
            fake.server.dispatcher=original
        }
    }
    @Test fun H01_oldSendRefresh401CannotInvalidatePublishedB()=stale(401,false)
    @Test fun H02_oldSendRefresh200ToReplacementListenerCannotInvalidateB()=stale(200,false,true)
    @Test fun H03_oldSendRefresh400CannotInvalidatePublishedB()=stale(400,false)
    @Test fun H04_oldPreviewRefresh401CannotInvalidatePublishedB()=stale(401,true)
    @Test fun H05_oldPreviewRefresh200CannotInvalidatePublishedB()=stale(200,true)
    @Test fun H06_oldPreviewRefresh400CannotInvalidatePublishedB()=stale(400,true)

    private fun current(preview: Boolean, loss: Boolean) {
        val a=titled("Current title","r9h-current");seed(a,2,"current")
        val m=showWith(a);openSettled(m,a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        fake.storedFiles[ref.path]="text/plain" to "current file".toByteArray()
        val scope=app.sessionListScope()
        fake.refreshAccepted=!loss;fake.rejectAccessTokens=setOf(fake.accessToken)
        if(!preview && !loss) fake.scripts[a]={ listOf(com.rumi.hermesvoice.core.FakeHermesDashboard.complete("current exact answer")) }
        val job=if(preview) { openStoredAttachmentFixture(fake,m,a,ref);viewerJob(m)!! } else sendJob(m)
        waitFor("current caller completes") { job.isCompleted };settle()
        // R124 (R121 F14): the exact request's observer must have completed normally (its send really finished), never by a timeout.
        if(!preview) assertFalse("the exact request completed normally",job.isCancelled)
        assertEquals(1,fake.refreshes)
        if(loss) {
            assertNull(app.tokens.load());assertFalse("genuine current auth loss still invalidates",m.state.value.signedIn)
            if(preview) assertEquals(ViewerPhase.FAILED,m.state.value.viewer?.phase)
            else assertTrue(m.state.value.failedSends.isNotEmpty())
        } else {
            assertNotNull(app.tokens.load());assertTrue(m.state.value.signedIn);assertEquals(scope,app.sessionListScope())
            if(preview) { assertEquals(ViewerPhase.READY,m.state.value.viewer?.phase);assertEquals("current file",m.state.value.viewer?.file?.text) }
            else { assertEquals(1,fake.prompts.size);assertTrue(m.state.value.failedSends.isEmpty()) }
        }
    }
    @Test fun C01_currentSendRealRefreshTokenClearStillInvalidates()=current(false,true)
    @Test fun C02_currentPreviewRealRefreshTokenClearStillInvalidates()=current(true,true)
    @Test fun C03_currentSendOrdinaryTokenRotationStillSucceeds()=current(false,false)
    @Test fun C04_currentPreviewOrdinaryTokenRotationStillSucceeds()=current(true,false)
    /** The rejected refresh clears the login on a worker. Whatever asks for the wiring next builds a new one for the signed-out state;
     * here that happens before the screen is told, because this thread does not run the main looper while it waits. */
    private fun lossAfterWiringReplaced(preview: Boolean) {
        val a=titled("Current title","r9h-replaced");seed(a,2,"current")
        val m=showWith(a);openSettled(m,a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        fake.storedFiles[ref.path]="text/plain" to "current file".toByteArray()
        val original=app.wiring()
        fake.refreshAccepted=false;fake.rejectAccessTokens=setOf(fake.accessToken)
        val job=if(preview) { openStoredAttachmentFixture(fake,m,a,ref);viewerJob(m)!! } else sendJob(m)
        val end=System.nanoTime()+20_000_000_000L
        while((app.tokens.load()!=null || (!preview && !job.isCompleted)) && System.nanoTime()<end) Thread.sleep(10)
        assertNull("the real rejected refresh cleared the login",app.tokens.load())
        assertNotSame("the signed-out state has a wiring of its own",original,app.wiring())
        assertTrue("the screen was not told yet",m.state.value.signedIn)
        waitFor("current caller completes") { job.isCompleted };settle()
        assertFalse("the auth loss reaches the screen",m.state.value.signedIn)
        if(preview) assertEquals(ViewerPhase.FAILED,m.state.value.viewer?.phase)
        else {
            assertEquals("the unsent words stay with their Retry",listOf("synthetic r9h text"),m.state.value.failedSends.map { it.send.text })
            assertTrue(m.state.value.pendingSends.isEmpty());assertEquals(0,m.state.value.sendsInFlight)
        }
        assertTrue("nothing was submitted",fake.prompts.isEmpty())
    }
    @Test fun C07_currentSendAuthLossKeepsItsRetryAfterTheWiringWasReplaced()=lossAfterWiringReplaced(false)
    @Test fun C08_currentPreviewAuthLossIsShownAfterTheWiringWasReplaced()=lossAfterWiringReplaced(true)
    @Test fun C09_sendOfASignedOutLoginCannotPublishItsLateAuthLoss() {
        val a=titled("Current title","r9h-signed-out");seed(a,2,"current")
        val m=showWith(a);openSettled(m,a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        val original=fake.server.dispatcher;val entered=CountDownLatch(1);val release=CountDownLatch(1)
        fake.server.dispatcher=object: Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response=original.dispatch(request)
                if(request.requestUrl!!.encodedPath=="/auth/native/refresh") { entered.countDown();check(release.await(30,TimeUnit.SECONDS)) }
                return response
            }
        }
        // Only once the refresh is held: any other request of the app may be the one that asks for it.
        fake.refreshAccepted=false;fake.rejectAccessTokens=setOf(fake.accessToken)
        var job: Job?=null
        try {
            job=sendJob(m)
            waitFor("send refresh held") { entered.count==0L }
            m.signOut();settle()
            val status=m.state.value.status;val failure=m.state.value.failure
            release.countDown();waitFor("old send completes") { job.isCompleted };settle()
            assertNull(app.tokens.load());assertTrue("no row of the ended login",m.state.value.failedSends.isEmpty())
            assertTrue(m.state.value.pendingSends.isEmpty());assertEquals(status,m.state.value.status);assertEquals(failure,m.state.value.failure)
            assertTrue(fake.prompts.isEmpty())
        } finally { release.countDown();job?.let { waitFor("finally joins old send") { it.isCompleted } };fake.server.dispatcher=original }
    }
    /** Another request of the app finds the sign-in expired; the send in this test never asks Hermes itself. */
    private fun expireElsewhere() {
        val wiring=app.wiring()
        fake.refreshAccepted=false;fake.rejectAccessTokens=setOf(fake.accessToken)
        Thread { runCatching { runBlocking { wiring.core.sessions.listConversations(false) } } }.apply { start();join(20_000) }
        assertNull("the real rejected refresh cleared the login",app.tokens.load())
        assertNotSame("the signed-out state has a wiring of its own",wiring,app.wiring())
    }
    private fun assertKeptUnsent(m: PhoneViewModel) {
        assertEquals("the unsent words stay with their Retry",listOf("synthetic r9h text"),m.state.value.failedSends.map { it.send.text })
        assertTrue(m.state.value.pendingSends.isEmpty());assertEquals(0,m.state.value.sendsInFlight)
        assertFalse("the auth loss reaches the screen",m.state.value.signedIn)
        assertTrue("the reason is the sign-in: ${m.state.value.failedSends.single().reason}",m.state.value.failedSends.single().reason.contains("sign-in"))
        assertTrue("nothing was submitted",fake.prompts.isEmpty())
    }
    @Test fun C10_sendWhoseSignInExpiresBeforeItLeavesKeepsItsRetry() {
        val a=titled("Current title","r9h-before");seed(a,2,"current")
        val m=showWith(a);openSettled(m,a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        // The send's own input record waits for this monitor, so the login ends after the tap and before anything of it leaves.
        val job=synchronized(app.replyInput) { sendJob(m).also { expireElsewhere() } }
        waitFor("current caller completes") { job.isCompleted };settle()
        assertKeptUnsent(m)
    }
    @Test fun C11_sendWhoseConnectionClosesWithItsExpiredSignInKeepsItsRetry() {
        val a=titled("Current title","r9h-closed-under");seed(a,2,"current")
        val m=showWith(a);openSettled(m,a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        fake.beforeResumeReply={ r -> if(r.optString("stored_session_id")==a) { entered.countDown();release.await(30,TimeUnit.SECONDS) } }
        try {
            val job=sendJob(m)
            waitFor("the send is on its way") { entered.count==0L }
            expireElsewhere();release.countDown()
            waitFor("current caller completes",60_000) { job.isCompleted };settle()
            assertKeptUnsent(m)
        } finally { release.countDown();fake.beforeResumeReply=null }
    }
    @Test fun C12_anOriginTakenWhileTheSignInEndsStillReportsItsAuthLossButNotASignOut() {
        val a=titled("Current title","r9h-while");val m=showWith(a)
        waitFor("initial list closes") { listJob(m)?.isCompleted==true }
        val wiring=app.wiring()
        fake.refreshAccepted=false;fake.rejectAccessTokens=setOf(fake.accessToken)
        Thread { runCatching { runBlocking { wiring.core.sessions.listConversations(false) } } }.apply { start();join(20_000) }
        assertNull(app.tokens.load())
        val origin=app.asyncActionOrigin(wiring) // the caller had read the wiring just before the login was cleared
        assertNotSame(wiring,app.wiring())
        assertTrue(app.asyncActionCurrent(origin,authLost=true));assertTrue(app.signInExpired(origin))
        assertFalse("only its auth loss is current",app.asyncActionCurrent(origin))
        m.signOut();settle()
        assertFalse(app.asyncActionCurrent(origin,authLost=true));assertFalse(app.signInExpired(origin))
    }
    @Test fun C05_previewOfflineFailureKeepsAuth() {
        val a=titled("Current","r9h-offline");val m=showWith(a)
        waitFor("list closes") { listJob(m)?.isCompleted==true }
        fake.storedFileStatus=503
        openStoredAttachmentFixture(fake,m,a,ref);val job=viewerJob(m)!!
        waitFor("offline preview completes") { job.isCompleted }
        assertEquals(ViewerPhase.FAILED,m.state.value.viewer?.phase);assertTrue(m.state.value.signedIn);assertNotNull(app.tokens.load())
    }
    @Test fun C06_closedPreviewCannotPublishLateAuthFailure() {
        val a=titled("Current","r9h-closed");val m=showWith(a)
        waitFor("list closes") { listJob(m)?.isCompleted==true }
        val original=fake.server.dispatcher;val entered=CountDownLatch(1);val release=CountDownLatch(1)
        fake.server.dispatcher=object: Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response=original.dispatch(request)
                if(request.requestUrl!!.encodedPath=="/auth/native/refresh") { entered.countDown();check(release.await(30,TimeUnit.SECONDS)) }
                return response
            }
        }
        // Only once the refresh is held: any other request of the app may be the one that asks for it.
        fake.refreshAccepted=false;fake.rejectAccessTokens=setOf(fake.accessToken)
        var job: Job?=null
        try {
            openStoredAttachmentFixture(fake,m,a,ref);job=viewerJob(m)!!
            waitFor("preview refresh held") { entered.count==0L }
            m.closeViewer();release.countDown();waitFor("cancelled preview joins") { job.isCompleted }
            assertTrue(job.isCancelled);assertNull(m.state.value.viewer);assertTrue(m.state.value.signedIn)
        } finally { release.countDown();job?.let { waitFor("finally joins preview") { it.isCompleted } };fake.server.dispatcher=original }
    }
}
