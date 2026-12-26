package com.neutrino.shared.core.keys

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Where the phone delivers its sealed reply: `POST /pair`, once, while the code is on screen.
 *
 * Anyone on the network can connect, so it does as little as possible. It reads a bounded request,
 * hands it to [TvPairing.open], and answers 204 or 400 with no reason. A reply that does not open
 * leaves it listening, so a stray one cannot end the attempt. Plain HTTP, because the body is sealed
 * to a key read off this device's own screen.
 */
class TvPairingListener(private val onOpened: (TvPairing.Opened) -> Unit) : Closeable {

    private val socket = ServerSocket(0)
    private val pool = ThreadPoolExecutor(1, MAX_CONNECTIONS, 5, TimeUnit.SECONDS, ArrayBlockingQueue(1))
    private var current: TvPairing.Offered? = null
    private var done = false

    val port: Int get() = socket.localPort

    init {
        Thread({
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try {
                    pool.execute { client.use { runCatching { serve(it) } } }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }, "tv-pairing").apply { isDaemon = true }.start()
    }

    /** Puts a new code on screen; the one before it stops working. */
    @Synchronized
    fun offer(clientId: String, name: String, addresses: List<String> = privateAddresses()): TvPairing.Offer {
        current?.close()
        return TvPairing.offer(clientId, addresses.map { "$it:$port" }, name).also { current = it }.offer
    }

    private fun serve(client: Socket) {
        val deadline = System.nanoTime() + REQUEST_NANOS
        val input = Bounded(BufferedInputStream(client.getInputStream()), client, deadline)
        val request = input.line().split(' ')
        var length = -1
        var headers = 0
        while (true) {
            val header = input.line()
            if (header.isEmpty()) break
            if (++headers > MAX_HEADERS) return
            if (header.startsWith("content-length:", ignoreCase = true)) length = header.substringAfter(':').trim().toIntOrNull() ?: -1
        }
        val status = when {
            request.size < 2 || request[0] != "POST" || request[1] != PATH -> "404 Not Found"
            length !in 1..MAX_BODY -> "400 Bad Request"
            else -> {
                val opened = accept(input.exactly(length).decodeToString())
                reply(client, if (opened == null) "400 Bad Request" else "204 No Content")
                opened?.let(onOpened)
                return
            }
        }
        reply(client, status)
    }

    /** One winner: the first reply that opens closes the attempt. */
    @Synchronized
    private fun accept(body: String): TvPairing.Opened? {
        val offered = current ?: return null
        if (done) return null
        val opened = runCatching { TvPairing.open(body, offered) }.getOrNull() ?: return null
        done = true
        offered.close()
        current = null
        runCatching { socket.close() }
        return opened
    }

    private fun reply(client: Socket, status: String) = runCatching {
        client.getOutputStream().apply {
            write("HTTP/1.1 $status\r\n${if (status.startsWith("204")) "" else "Content-Length: 0\r\n"}Connection: close\r\n\r\n".toByteArray())
            flush()
        }
    }

    @Synchronized
    override fun close() {
        done = true
        current?.close()
        current = null
        runCatching { socket.close() }
        pool.shutdown()
    }

    /** Reads with one deadline for the whole request, so a client that trickles bytes is cut off. */
    private class Bounded(private val input: InputStream, private val client: Socket, private val deadline: Long) {
        private fun arm() {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) throw java.net.SocketTimeoutException()
            client.soTimeout = left.toInt()
        }

        fun line(): String {
            val out = StringBuilder()
            while (true) {
                arm()
                val c = input.read()
                if (c < 0) throw java.io.EOFException()
                if (c == '\n'.code) return out.toString()
                if (c != '\r'.code) out.append(c.toChar())
                if (out.length > MAX_LINE) throw java.io.IOException("line too long")
            }
        }

        fun exactly(count: Int): ByteArray {
            val out = ByteArray(count)
            var got = 0
            while (got < count) {
                arm()
                val n = input.read(out, got, count - got)
                if (n < 0) throw java.io.EOFException()
                got += n
            }
            return out
        }
    }

    companion object {
        const val PATH = "/pair"
        const val MAX_BODY = 64 * 1024
        private const val MAX_LINE = 4096
        private const val MAX_HEADERS = 50
        private const val MAX_CONNECTIONS = 4
        private const val REQUEST_NANOS = 15_000_000_000L

        /** This device's private IPv4 addresses, the only ones a phone will send a key to. */
        fun privateAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress } }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
}
