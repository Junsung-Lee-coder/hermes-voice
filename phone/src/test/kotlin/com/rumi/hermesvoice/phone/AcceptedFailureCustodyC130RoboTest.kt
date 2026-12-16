package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.SendDelivery
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.net.HistoryMessage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*



@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk=[34])
class AcceptedFailureCustodyC130RoboTest : PhoneRoboBase() {
    @Before fun setup() = baseSetUp()
    @After fun cleanup() {
        fake.messagesHook=null; fake.reconciliationMessagesHook=null
        try { closeFixture130(app) { pump() } } finally { baseTearDown() }
    }
    private fun until(why: String, done: () -> Boolean) { if(!await(15_000,done)) throw C130Setup(why) }
    private fun disk()=MessageArchive(File(app.noBackupFilesDir,"messages_v1"))
    private fun failedAccepted(canonical: Boolean) {
        val target=conversation("c130-failure") // C136: a valid alias (the earlier one, with a space, failed setup before any assertion)
        val wiring=app.wiring(); val origin=app.asyncActionOrigin(wiring)
        val stable=app.sessionListScope() ?: throw C130Setup("no stable scope")
        val words="c130 accepted user words, canonical=$canonical"
        val id=app.textSends.ids.incrementAndGet()
        val send=DispatchedSend(id,target,words,emptyList())
        val result=AtomicReference<ChatSendResult?>()
        val screen=object:TextSends.Screen {
            override fun accepted(send: DispatchedSend,origin: PhoneApp.AsyncActionOrigin) = Unit
            override fun finished(send: DispatchedSend,value: ChatSendResult,origin: PhoneApp.AsyncActionOrigin) { result.set(value) }
        }
        app.textSends.attach(screen) { app.asyncActionCurrent(it) }
        try {
            fake.turnBehavior={ if(it==target) "hold" else "start_first" }
            // C136: the gateway's own failure of a started turn is a bare "error" event (Conversations: HermesTurnFailedException after
            // acceptance -> Failed(ACCEPTED)); a "message.complete" with status "error" is a completed reply, never this failure path.
            fake.scripts[target]={ listOf("error" to org.json.JSONObject().put("message","synthetic agent failure")) }
            app.textSends.start(wiring.core.chat,PendingSend(send,0),origin)
            until("real request not accepted and held") { fake.heldTurns.containsKey(target) && disk().keptSends().any { it.id==id && it.state==MessageArchive.ACCEPTED && it.text==words } }
            if(fake.rawPrompts.count { it.first==target }!=1) throw C130Setup("not one actual prompt")
            if(disk().count(stable,target)!=0) throw C130Setup("canonical copy already present before controlled handoff")
            if(canonical) {
                val row=HistoryMessage(fake.rows.getValue(target).messages.last().getLong("id"),"user",words,1.0)
                if(!app.messageArchive.putRow(stable,target,row)) throw C130Setup("positive canonical handoff did not commit")
                app.textSends.archived(target,listOf(row))
            }
            // Only AFTER acceptance: source lookup failures cannot turn this into a pre-submit/NOT_SENT test.
            fake.messagesHook={ s,_,_ -> if(s==target) 503 else 0 }
            fake.reconciliationMessagesHook=fake.messagesHook
            fake.finishHeldTurnWithoutCommit(target) // supported terminal wire, no invented canonical final.
            until("own completion did not finish final store operation") { app.textSends.completion(id)?.isCompleted==true && result.get()!=null }
            val failed=result.get() as? ChatSendResult.Failed ?: throw C130Setup("terminal event did not produce Failed")
            if(failed.delivery!=SendDelivery.ACCEPTED) throw C130Setup("wrong failure branch: ${failed.delivery}")
            val cold=disk()
            val ownedCanonical=cold.window(stable,target,Long.MAX_VALUE,50)?.messages?.any { it.role=="user" && it.text==words }==true
            val retained=cold.keptSends().any { it.id==id && it.text==words }
            println("C130_ACCEPTED_FAILURE canonical=$ownedCanonical retained=$retained prompts=${fake.rawPrompts.count { it.first==target }} completion=true")
            assertTrue("a shown accepted request must have a durable canonical OR retained body before unkeep/dropSends",ownedCanonical || retained)
            if(!canonical) {
                val reopened=TextSends(app.appScope,app)
                val restored=reopened.attach(screen) { app.asyncActionCurrent(it) }
                try {
                    assertTrue("cold restoration is visible, never silently lost",restored.kept.any { it.send.id==id })
                    assertFalse("accepted failure never offers Retry",restored.failed.any { it.send.id==id })
                    assertTrue(restored.active.isEmpty())
                } finally { reopened.detach(screen) }
            }
            assertEquals("no automatic resubmission",1,fake.rawPrompts.count { it.first==target })
        } finally { app.textSends.detach(screen) }
    }
    @Test fun T01_failedAcceptedWithoutDurableCanonicalCannotDropItsOnlyLocalBody() = failedAccepted(false)
    @Test fun T02_failedAcceptedWithVerifiedDurableCanonicalHasNoBodyLoss_control() = failedAccepted(true)
}
