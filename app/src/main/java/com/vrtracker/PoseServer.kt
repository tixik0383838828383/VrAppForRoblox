package com.vrtracker

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Крошечный сервер только на 127.0.0.1. WebSocket: шлёт позу до 25 раз в секунду.
 * Обычный GET: отдаёт одну позу (запасной путь, если в экзекуторе нет WebSocket).
 */
class PoseServer(private val port: Int, private val pose: () -> String) {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    val sockets = AtomicInteger(0)
    val requests = AtomicInteger(0)
    @Volatile var error = ""

    fun start() {
        running = true
        Thread({
            try {
                val s = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
                server = s
                while (running) {
                    val c = s.accept()
                    Thread { serve(c) }.start()
                }
            } catch (e: Exception) {
                if (running) error = "Сервер: ${e.message}"
            }
        }, "pose-server").start()
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
    }

    private fun serve(c: Socket) {
        try {
            c.use { sock ->
                sock.tcpNoDelay = true
                sock.sendBufferSize = 4096 // старые позы не должны копиться
                sock.soTimeout = 3000
                val input = BufferedInputStream(sock.getInputStream())
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n") && head.length < 8192) {
                    val b = input.read()
                    if (b < 0) return
                    head.append(b.toChar())
                }
                val out = sock.getOutputStream()
                val key = head.lines().firstOrNull { it.startsWith("Sec-WebSocket-Key:", true) }
                    ?.substringAfter(':')?.trim()
                if (key == null) {
                    requests.incrementAndGet()
                    val body = pose().toByteArray()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(body)
                    out.flush()
                } else {
                    push(out, key)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun push(out: OutputStream, key: String) {
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
        out.flush()
        sockets.incrementAndGet()
        try {
            var last = ""
            var sentAt = 0L
            while (running) {
                val text = pose()
                val now = System.nanoTime()
                // одинаковое повторяем редко, чтобы в игре не копилась очередь
                if (text == last && now - sentAt < 200_000_000L) {
                    Thread.sleep(40)
                    continue
                }
                last = text
                sentAt = now
                val body = text.toByteArray() // всегда короче 65536 байт
                if (body.size < 126) out.write(byteArrayOf(0x81.toByte(), body.size.toByte()))
                else out.write(byteArrayOf(0x81.toByte(), 126, (body.size shr 8).toByte(), body.size.toByte()))
                out.write(body)
                out.flush()
                Thread.sleep(40)
            }
        } finally {
            sockets.decrementAndGet()
        }
    }
}
