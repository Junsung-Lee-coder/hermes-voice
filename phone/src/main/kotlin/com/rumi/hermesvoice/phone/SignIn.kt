package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.rumi.hermesvoice.core.auth.HermesNativeSignIn
import com.rumi.hermesvoice.core.auth.LoopbackCallbackResult
import com.rumi.hermesvoice.core.auth.LoopbackCallbackServer
import com.rumi.hermesvoice.core.auth.PkcePair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * RFC 8252 native sign-in: the system browser opens the dashboard's `/auth/native/authorize`
 * (the dashboard's own password form or IdP collects credentials; the app never sees them), the
 * dashboard redirects to this app's 127.0.0.1 loopback listener, and the one-time code is
 * redeemed with the PKCE verifier. Returns a short status for the settings screen.
 */
suspend fun runNativeSignIn(context: Context, timeoutMs: Long = 5 * 60_000L): String {
    val app = PhoneApp.from(context)
    val wiring = app.wiring()
    val origin = app.asyncActionOrigin(wiring)
    val pkce = PkcePair.generate()
    val state = HermesNativeSignIn.newState()
    return runSignInWithForegroundService(
        context,
        awaitCallback = { foreground ->
            withContext(Dispatchers.IO) {
                LoopbackCallbackServer().use { server ->
                    val url = HermesNativeSignIn.authorizeUrl(wiring.endpoint, pkce, server.redirectUri, state)
                    awaitBrowserCallback(context, Uri.parse(url.toString()), server, state, timeoutMs, foreground)
                }
            }
        },
        exchangeCode = { result ->
            // Stage the exchange result: an old browser callback may not overwrite a new login.
            val session = wiring.dashboard.exchangeNativeCode(result.code, pkce.verifier, persist = false)
            check(app.completeNativeSignIn(origin, session)) { "Sign-in connection changed" }
            "Signed in as ${session.userId.ifBlank { "dashboard user" }}"
        },
    )
}

internal suspend fun runSignInWithForegroundService(
    context: Context,
    awaitCallback: suspend (Deferred<Boolean>) -> LoopbackCallbackResult,
    exchangeCode: suspend (LoopbackCallbackResult.Code) -> String,
): String = withContext(Dispatchers.Main.immediate) {
    val foreground = SignInWaitService.begin(context)
    try {
        when (val result = awaitCallback(foreground)) {
            is LoopbackCallbackResult.Failed -> "Sign-in failed: ${result.reason}"
            is LoopbackCallbackResult.Code -> {
                var exchangeResult = "failed"
                try {
                    exchangeCode(result).also { exchangeResult = "ok" }
                } catch (cancelled: CancellationException) {
                    exchangeResult = "cancelled"
                    throw cancelled
                } finally {
                    Log.i(SIGN_IN_TAG, "sign-in exchange result=$exchangeResult")
                }
            }
        }
    } finally {
        SignInWaitService.end()
    }
}

private suspend fun awaitBrowserCallback(
    context: Context,
    authorizeUri: Uri,
    server: LoopbackCallbackServer,
    state: String,
    timeoutMs: Long,
    foreground: Deferred<Boolean>,
): LoopbackCallbackResult = withContext(Dispatchers.Main.immediate) {
    var reason = "error"
    try {
        var started = false
        try {
            started = withTimeoutOrNull(3_000L) { foreground.await() } == true
        } finally {
            Log.i(SIGN_IN_TAG, "sign-in wait started fgs=${if (started) "started" else "failed"}")
        }
        context.startActivity(Intent(Intent.ACTION_VIEW, authorizeUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val result = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<LoopbackCallbackResult> { continuation ->
                // Closing the sockets unblocks both accept() and reads as soon as the job is cancelled.
                continuation.invokeOnCancellation { runCatching { server.close() } }
                continuation.resumeWith(runCatching { server.awaitCallback(state, timeoutMs) })
            }
        }
        reason = when (result) {
            is LoopbackCallbackResult.Code -> "code"
            is LoopbackCallbackResult.Failed -> if (result.reason == "timeout") "timeout" else "failed"
        }
        result
    } catch (cancelled: CancellationException) {
        reason = "cancelled"
        throw cancelled
    } finally {
        Log.i(SIGN_IN_TAG, "sign-in wait ended reason=$reason")
    }
}
