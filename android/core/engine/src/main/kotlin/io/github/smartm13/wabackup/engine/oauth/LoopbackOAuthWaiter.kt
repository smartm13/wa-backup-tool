package io.github.smartm13.wabackup.engine.oauth

import io.github.smartm13.wabackup.engine.api.OAuthRedirectResult
import io.github.smartm13.wabackup.engine.api.OAuthRedirectWaiter
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives the OAuth redirect on `http://127.0.0.1:<random port>/`; unreachable from other devices.
 *
 * Other apps on the device can connect too. They can occupy at most 4 connections, each for at most
 * [clientDeadlineMs] in total, while further ones wait in the backlog.
 */
class LoopbackOAuthWaiter(private val clientDeadlineMs: Long = CLIENT_DEADLINE_MS) : OAuthRedirectWaiter {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1")).apply { soTimeout = POLL_MS }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    override val redirectUri: String = "http://127.0.0.1:${server.localPort}/"

    // The timeout sits inside withContext so that it always runs on real time.
    override suspend fun awaitRedirect(expectedState: String, timeoutMs: Long): OAuthRedirectResult =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                val result = CompletableDeferred<OAuthRedirectResult>()
                val acceptor = launch { acceptClients(expectedState, result) }
                try {
                    result.await()
                } finally {
                    acceptor.cancel()
                    closeClients() // their blocking reads do not notice cancellation
                }
            } ?: OAuthRedirectResult.TimedOut
        }

    /** Each client gets its own coroutine: browsers also open idle connections, which must not block. */
    private suspend fun CoroutineScope.acceptClients(expectedState: String, result: CompletableDeferred<OAuthRedirectResult>) {
        val slots = Semaphore(MAX_CLIENTS)
        while (true) {
            slots.acquire()
            val client = accept()
            if (client == null) {
                result.cancel() // close() was called, or nobody is waiting any more.
                return
            }
            // Registered first and checked second, so that whoever stops us either finds it or is seen.
            clients += client
            if (!isActive || server.isClosed) {
                release(client)
                result.cancel()
                return
            }
            launch {
                val deadline = launch {
                    delay(clientDeadlineMs)
                    closeQuietly(client) // ends a blocked read or write
                }
                try {
                    serve(client, expectedState)?.let(result::complete)
                } finally {
                    deadline.cancel()
                    release(client)
                    slots.release()
                }
            }
        }
    }

    /** The next connection, or `null` once cancelled or closed. */
    private fun CoroutineScope.accept(): Socket? {
        while (isActive) {
            try {
                return server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                return null
            }
        }
        return null
    }

    private fun serve(client: Socket, expectedState: String): OAuthRedirectResult? {
        var redirect: OAuthRedirectResult? = null
        try {
            val requestLine = readRequestLine(client)?.split(' ') ?: return null
            if (requestLine.size == 3 && requestLine[0] == "GET") {
                redirect = parseOAuthRedirect(requestLine[1], expectedState)
            }
            respond(client, redirect)
        } catch (_: IOException) {
            // The browser went away; the outcome is still valid if it was parsed.
        }
        return redirect
    }

    /** Consumes the whole header, since closing a socket with unread data can discard our response. */
    private fun readRequestLine(client: Socket): String? {
        val input = client.getInputStream().buffered()
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || header.length >= MAX_HEADER_BYTES) return null
            header.append(byte.toChar())
        }
        return header.substring(0, header.indexOf("\r\n"))
    }

    private fun respond(client: Socket, redirect: OAuthRedirectResult?) {
        val (status, title) = when (redirect) {
            is OAuthRedirectResult.Success -> "200 OK" to "Sign-in complete \u2014 return to WA Backup Tool"
            is OAuthRedirectResult.Denied -> "200 OK" to "Sign-in was cancelled \u2014 return to WA Backup Tool"
            else -> "404 Not Found" to "Nothing to see here"
        }
        val body = (
            "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>WA Backup Tool</title>" +
                "<style>body{font-family:sans-serif;text-align:center;margin:20vh 1.5rem}</style></head>" +
                "<body><h1>$title</h1></body></html>"
            ).toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII) + body)
            flush()
        }
    }

    override fun close() {
        server.close()
        closeClients()
    }

    private fun closeClients() = clients.forEach(::release)

    private fun release(client: Socket) {
        closeQuietly(client)
        clients -= client
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
            // Nothing left to release.
        }
    }

    private companion object {
        /** How quickly a blocked accept() notices cancellation. */
        const val POLL_MS = 200
        const val CLIENT_DEADLINE_MS = 5_000L
        const val MAX_CLIENTS = 4
        const val BACKLOG = 16
        const val MAX_HEADER_BYTES = 64 * 1024
    }
}
