package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class J89HttpProfileTest {
    @Test fun isolatedStockDashboardPlainHttp() = runBlocking {
        val origin = System.getenv("J89_HTTP_ORIGIN")
        val bearer = System.getenv("J89_HTTP_BEARER")
        assumeTrue(!origin.isNullOrBlank() && !bearer.isNullOrBlank())
        val port = requireNotNull(Regex("""http://127[.]0[.]0[.]1:([1-9][0-9]{0,4})""")
            .matchEntire(checkNotNull(origin))).groupValues[1].toInt()
        require(port in 1..65535)
        val posts = CopyOnWriteArrayList<Pair<JSONObject, Int>>()
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val sent = if (request.method == "POST") JSONObject(Buffer().apply {
                    checkNotNull(request.body).writeTo(this)
                }.readUtf8()) else null
                chain.proceed(request).also { response -> sent?.let { posts.add(it to response.code) } }
            }.build()
        val client = HermesDashboardClient(HermesDashboardEndpoint.parse(checkNotNull(origin)), http,
            InMemoryHermesTokenStore(HermesBearerSession(checkNotNull(bearer), "", null, "basic", "fixture",
                liveProfileLogin = null)), "j78", liveProfileEnabled = true)
        val rows = listOf(HistoryMessage(1, "user", "Public fixture question", 0.0),
            HistoryMessage(2, "assistant", "Public fixture answer", 0.0))
        val context = client.readLiveStartupProfile().also { assertNotNull(it.profile) }
            .withSelectedChat(HistoryPage("fixture", rows, 2), "fixture", null) { true }
        val history = JSONArray().put(LiveStartupBudget.message("developer", "Fixture rules"))
        val expected = linkedMapOf("SOUL.md" to "J78 public soul", "USER.md" to "J78 public user", "MEMORY.md" to "J78 public memory")
        for ((index, phoneOrigin) in listOf(true, false).withIndex()) {
            val result = client.createLiveSession("offer", history, null, { true }, phoneOrigin, context)
            assertEquals("id", result.id)
            assertEquals("answer", result.sdp)
            assertEquals(index + 1, posts.size)
            val (body, status) = posts[index]
            assertEquals(200, status)
            val data = JSONObject(LiveStartupBudget.text(body.getJSONArray("history").getJSONObject(1)))
            val docs = data.getJSONObject("profile_documents")
            assertEquals(expected.keys, docs.keys().asSequence().toSet())
            for ((name, value) in expected) {
                val doc = docs.getJSONObject(name)
                assertEquals(value, doc.getString("text"))
                assertFalse(doc.getBoolean("truncated"))
            }
            val chat = data.getJSONArray("prior_selected_chat")
            assertEquals(rows.size, chat.length())
            for ((i, row) in rows.withIndex()) {
                assertEquals(row.role, chat.getJSONObject(i).getString("role"))
                assertEquals(row.text, chat.getJSONObject(i).getString("text"))
                assertFalse(chat.getJSONObject(i).getBoolean("truncated"))
            }
            println("origin=${if (phoneOrigin) "PHONE" else "WATCH"} documents=${expected.keys.joinToString(",")} rows=${chat.length()} status=$status")
        }
    }
}
