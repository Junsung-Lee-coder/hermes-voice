package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.LoopbackCallbackResult
import com.rumi.hermesvoice.core.auth.LoopbackCallbackServer
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackCallbackServerTest {
    @Test
    fun `idle preconnect does not block the real callback`() {
        LoopbackCallbackServer().use { server ->
            connect(server).use {
                val (pending, worker) = startWait(server)
                awaitRead(worker)
                assertEquals("HTTP/1.1 200 OK", sendRequest(server, callbackTarget(server)))
                assertEquals(CALLBACK, pending.get(1, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `reset and incomplete requests do not abort the wait`() {
        LoopbackCallbackServer().use { server ->
            val reset = connect(server)
            val (pending, worker) = startWait(server)
            reset.use {
                awaitRead(worker)
                it.getOutputStream().write("GET ".toByteArray(Charsets.US_ASCII))
                it.setSoLinger(true, 0)
            }
            connect(server).use { incomplete ->
                val truncated = "GET ${callbackTarget(server)}"
                incomplete.getOutputStream().write(truncated.toByteArray(Charsets.US_ASCII))
                incomplete.shutdownOutput()
                assertEquals(-1, incomplete.getInputStream().read())
            }
            assertEquals("HTTP/1.1 404 Not Found", sendRequest(server, "/favicon.ico"))
            assertEquals("HTTP/1.1 200 OK", sendRequest(server, callbackTarget(server)))
            assertEquals(CALLBACK, pending.get(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `overall deadline applies while an idle socket is open`() {
        LoopbackCallbackServer().use { server ->
            connect(server).use {
                val (pending, _) = startWait(server, timeoutMs = 250)
                assertEquals(LoopbackCallbackResult.Failed("timeout"), pending.get(1, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `close unblocks an idle accept`() {
        LoopbackCallbackServer().use { server ->
            val (pending, worker) = startWait(server)
            awaitCall(worker, ServerSocket::class.java.name, "accept")
            assertClosed(server, pending)
        }
    }

    @Test
    fun `close unblocks an idle client read`() {
        LoopbackCallbackServer().use { server ->
            connect(server).use {
                val (pending, worker) = startWait(server)
                awaitRead(worker)
                assertClosed(server, pending)
            }
        }
    }

    private fun connect(server: LoopbackCallbackServer): Socket {
        val uri = URI(server.redirectUri)
        return Socket(uri.host, uri.port).apply { soTimeout = 5_000 }
    }

    private fun sendRequest(server: LoopbackCallbackServer, target: String): String? =
        connect(server).use { client ->
            client.getOutputStream().write("GET $target HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.US_ASCII))
            client.getInputStream().bufferedReader().readLine()
        }

    private fun callbackTarget(server: LoopbackCallbackServer): String =
        "${URI(server.redirectUri).path}?code=${CALLBACK.code}&state=$STATE"

    private fun startWait(server: LoopbackCallbackServer, timeoutMs: Long = 10_000):
        Pair<FutureTask<LoopbackCallbackResult>, Thread> {
        val pending = FutureTask { server.awaitCallback(STATE, timeoutMs) }
        val worker = Thread(pending, "loopback-callback-test").apply {
            isDaemon = true
            start()
        }
        return pending to worker
    }

    private fun awaitRead(worker: Thread) =
        awaitCall(worker, LoopbackCallbackServer::class.java.name, "readLine")

    private fun awaitCall(worker: Thread, className: String, methodName: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (System.nanoTime() < deadline) {
            if (worker.stackTrace.any { it.className == className && it.methodName == methodName }) return
            Thread.sleep(5)
        }
        throw AssertionError("Callback worker did not reach $methodName")
    }

    private fun assertClosed(server: LoopbackCallbackServer, pending: FutureTask<LoopbackCallbackResult>) {
        server.close()
        val error = assertThrows(ExecutionException::class.java) { pending.get(1, TimeUnit.SECONDS) }
        assertTrue(error.cause is SocketException)
    }

    private companion object {
        const val STATE = "fixture-state"
        val CALLBACK = LoopbackCallbackResult.Code("fixture-code")
    }
}
