package com.rumi.hermesvoice.core.live

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.net.HistoryPage
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

enum class StartupContextReason(val code: String) {
    OK("ok"), CACHED("cached"), DISABLED("disabled"), AUTOMATIC("automatic"), NO_LOGIN("no_login"),
    REFRESH_FAILED("refresh_failed"), UNAUTHORIZED("unauthorized"), TIMEOUT("timeout"),
    LOGIN_CHANGED("login_changed"), NO_SELECTION("no_selection"), NOT_DELIVERABLE("not_deliverable"),
    EMPTY("empty"), BUDGET("budget"), ERROR("error"),
}

private inline fun <T> optionalStartup(onError: (Throwable) -> T, block: () -> T): T = try { block() }
catch (cancelled: CancellationException) { throw cancelled }
catch (error: Throwable) { onError(error) }

data class LiveStartupContext(
    val profile: LiveStartupProfile? = null,
    val profileReason: StartupContextReason = StartupContextReason.EMPTY,
    val chatReason: StartupContextReason = StartupContextReason.NO_SELECTION,
    val wake: Boolean = false,
    val diagnostic: ((String) -> Unit)? = null,
    val reservedHistory: JSONArray? = null,
    val awaitProfile: (suspend () -> LiveStartupContext)? = null,
    val profileError: Class<out Throwable>? = null,
    val chatError: Class<out Throwable>? = null,
    val wireDiagnostic: ((String) -> Unit)? = null,
) {
    fun withSelectedChat(page: HistoryPage?, sessionId: String, wake: String?, isCurrent: () -> Boolean): LiveStartupContext =
        copy(profile = (profile ?: LiveStartupProfile.empty()).withSelectedChat(page, sessionId, wake, isCurrent),
            chatReason = StartupContextReason.EMPTY)

    internal suspend fun resolveProfile(): LiveStartupContext = optionalStartup(
        onError = { copy(profileReason = StartupContextReason.ERROR, awaitProfile = null, profileError = it.javaClass) },
    ) {
        val fetched = awaitProfile?.invoke() ?: return this
        val docs = fetched.profile
        copy(profile = if (docs == null) profile else profile?.withDocuments(docs) ?: docs,
            profileReason = fetched.profileReason, awaitProfile = null, profileError = fetched.profileError)
    }

    internal fun input(history: JSONArray, loginCurrent: (HermesBearerSession) -> Boolean): LiveStartupPostInput {
        val login = profile?.login
        var docError = profileError
        val docReason = optionalStartup(onError = {
            docError = it.javaClass
            StartupContextReason.ERROR
        }) {
            when {
                login == null || profileReason == StartupContextReason.ERROR -> profileReason
                !loginCurrent(login) -> StartupContextReason.LOGIN_CHANGED
                profileReason == StartupContextReason.TIMEOUT || profileReason == StartupContextReason.CACHED -> profileReason
                else -> StartupContextReason.OK
            }
        }
        val docs = login != null && (docReason == StartupContextReason.OK || docReason == StartupContextReason.TIMEOUT ||
            docReason == StartupContextReason.CACHED)
        var selectedError = chatError
        val selected = if (chatReason == StartupContextReason.EMPTY)
            optionalStartup(onError = {
                selectedError = it.javaClass
                StartupContextReason.ERROR
            }) {
                profile?.chatReason() ?: chatReason
            }
        else chatReason
        val candidate = reservedHistory ?: history
        val input = optionalStartup(onError = { return failedStartupPost(history, it) }) {
            profile?.appendTo(candidate, docs, selected == StartupContextReason.OK) ?: candidate
        }
        return LiveStartupPostInput(if (input === candidate) history else input, input !== candidate, docReason, selected,
            profile?.cachedDocuments.orEmpty(), docError, selectedError)
    }
}

private fun failedStartupPost(history: JSONArray, error: Throwable) =
    LiveStartupPostInput(history, false, StartupContextReason.ERROR, StartupContextReason.ERROR,
        profileError = error.javaClass, chatError = error.javaClass)

internal class LiveStartupPostInput(
    val history: JSONArray, private val injected: Boolean,
    private val profileReason: StartupContextReason, private val chatReason: StartupContextReason,
    private val cachedDocuments: Set<String> = emptySet(),
    private val profileError: Class<out Throwable>? = null,
    private val chatError: Class<out Throwable>? = null,
) {
    fun report(baseline: JSONArray, phoneOrigin: Boolean, wake: Boolean, https: Boolean,
               emit: (String) -> Unit): LiveStartupPostInput = optionalStartup(onError = {
        val fallback = failedStartupPost(baseline, it)
        optionalStartup(onError = {}) { emit(fallback.diagnostic(phoneOrigin, wake, https)) }
        fallback
    }) {
        emit(diagnostic(phoneOrigin, wake, https))
        this
    }

    fun diagnostic(phoneOrigin: Boolean, wake: Boolean, https: Boolean): String {
        val data = if (injected) JSONObject(LiveStartupBudget.text(history.getJSONObject(1))) else null
        val docs = data?.optJSONObject("profile_documents")
        val rows = data?.optJSONArray("prior_selected_chat")?.length() ?: 0
        fun doc(name: String): String {
            val entry = docs?.optJSONObject(name)
            return "${LiveStartupBudget.bytes(entry?.optString("text").orEmpty())}/${if (entry?.optBoolean("truncated") == true) 1 else 0}"
        }
        var dev = 0
        var user = 0
        var assistant = 0
        for (i in 0 until history.length()) when (history.optJSONObject(i)?.optString("role")) {
            "developer" -> dev++
            "user" -> user++
            "assistant" -> assistant++
        }
        fun presence(present: Boolean) = if (present) "INJECTED" else "NONE"
        fun reason(present: Boolean, absent: StartupContextReason) = when (absent) {
            StartupContextReason.TIMEOUT, StartupContextReason.CACHED, StartupContextReason.BUDGET -> absent
            else -> when {
                present -> StartupContextReason.OK
                absent == StartupContextReason.OK -> StartupContextReason.BUDGET
                else -> absent
            }
        }.code
        val hasDocs = (docs?.length() ?: 0) > 0
        val documentReason = when {
            profileReason != StartupContextReason.CACHED -> profileReason
            cachedDocuments.any { docs?.has(it) == true } -> StartupContextReason.CACHED
            else -> StartupContextReason.BUDGET
        }
        val profileCode = reason(hasDocs, documentReason)
        val chatCode = reason(rows > 0, chatReason)
        fun errorField(key: String, code: String, error: Class<out Throwable>?) =
            if (code == StartupContextReason.ERROR.code && error != null) " $key=${error.simpleName.ifEmpty { "Throwable" }}" else ""
        return "startup_context origin=${if (phoneOrigin) "PHONE" else "WATCH"} wake=$wake scheme=${if (https) "https" else "http"} " +
            "profile=${presence(hasDocs)} reason=$profileCode " +
            "soul=${doc("SOUL.md")} user=${doc("USER.md")} memory=${doc("MEMORY.md")} " +
            "chat_rows=$rows chat=${presence(rows > 0)} chat_reason=$chatCode " +
            "history=${history.length()} dev=$dev user_msgs=$user assistant=$assistant" +
            errorField("profile_error", profileCode, profileError) + errorField("chat_error", chatCode, chatError)
    }
}
