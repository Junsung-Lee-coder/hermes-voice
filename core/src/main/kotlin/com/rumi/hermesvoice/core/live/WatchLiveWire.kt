package com.rumi.hermesvoice.core.live

import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagClassified
import com.rumi.hermesvoice.core.diag.DiagFail
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.diag.LiveBound
import org.json.JSONObject
import java.util.Base64

/** App-internal controls only; default provider media/network belongs to Phone, Watch PCM uses its separate duplex channel.
 * Base64 bounds escape expansion below MessageClient's 100 KiB message limit. No PCM or key here.
 */
object WatchLiveWire {
    const val MAX_PAYLOAD = 65536
    const val MAX_PACKET = 90000
    // Optional app-internal refusal evidence. Older peers still receive the unchanged display body.
    data class Refusal(val step: Int, val stage: DiagStage, val result: DiagClassified, val bound: LiveBound)
    private fun refusal(json: JSONObject): Refusal? {
        val step = json.optInt("step").takeIf { it in 1..999 } ?: return null
        val stage = DiagStage.fromWire(json.optString("stage"))?.takeIf { it.wire.startsWith("live_") } ?: return null
        val fail = DiagFail.fromWire(json.optString("fail")) ?: return null
        val cause = DiagCause.fromWire(json.optString("cause")) ?: return null
        val bound = LiveBound.values().firstOrNull { it.wire == json.optString("bound") } ?: LiveBound.NONE
        return Refusal(step, stage, DiagClassified(fail, cause, null), bound)
    }
    fun packet(id: String, media: String, epoch: String, seq: Long, op: String, payload: String = "", refusal: Refusal? = null): ByteArray {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        require(id.length in 1..80 && media.length in 1..80 && epoch.length in 1..80 && seq > 0 && bytes.size <= MAX_PAYLOAD)
        return JSONObject().put("v",2).put("id",id).put("media",media).put("epoch",epoch).put("seq",seq).put("op",op)
            .apply {
                if (op == "refused" && refusal != null) {
                    put("step", refusal.step).put("stage", refusal.stage.wire).put("fail", refusal.result.fail.wire)
                        .put("cause", refusal.result.cause.wire).put("bound", refusal.bound.wire)
                }
            }
            .put("body",Base64.getEncoder().encodeToString(bytes)).toString().toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_PACKET) }
    }
    data class Packet(val id:String,val media:String,val epoch:String,val seq:Long,val op:String,val body:String,val refusal:Refusal? = null)
    fun parse(bytes:ByteArray):Packet? = try {
        if(bytes.size > MAX_PACKET) null else {
            val j=JSONObject(bytes.toString(Charsets.UTF_8))
            val id=j.getString("id");val media=j.getString("media");val epoch=j.getString("epoch");val seq=j.getLong("seq")
            val body=Base64.getDecoder().decode(j.getString("body"))
            if(j.getInt("v")!=2 || id.length !in 1..80 || media.length !in 1..80 || epoch.length !in 1..80 || seq<=0 || body.size>MAX_PAYLOAD) null
            else Packet(id,media,epoch,seq,j.getString("op"),body.toString(Charsets.UTF_8), if (j.getString("op") == "refused") refusal(j) else null)
        }
    } catch(_:Exception){null}
}
