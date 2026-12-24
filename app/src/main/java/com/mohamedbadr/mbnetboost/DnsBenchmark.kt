package com.mohamedbadr.mbnetboost

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs
import kotlin.random.Random

/** A public DNS resolver we can measure. */
data class DnsServer(val name: String, val ip: String, val note: String)

/**
 * One measurement run against one resolver. Everything here is measured: the
 * round-trip time of real DNS queries sent from this device. Nothing is guessed.
 */
data class DnsResult(
    val server: DnsServer,
    val rtts: List<Double>,
    val lost: Int,
    val sent: Int
) {
    val available: Boolean get() = rtts.isNotEmpty()
    val avg: Double get() = if (rtts.isEmpty()) 0.0 else rtts.sum() / rtts.size
    val min: Double get() = if (rtts.isEmpty()) 0.0 else rtts.min()
    val max: Double get() = if (rtts.isEmpty()) 0.0 else rtts.max()

    /** Jitter = mean absolute difference between consecutive round-trip times. */
    val jitter: Double
        get() = if (rtts.size < 2) 0.0
        else rtts.zipWithNext { a, b -> abs(b - a) }.sum() / (rtts.size - 1)
}

object DnsBenchmark {

    val servers = listOf(
        DnsServer("Cloudflare", "1.1.1.1", "سرعة وخصوصية"),
        DnsServer("Google", "8.8.8.8", "استقرار عالي"),
        DnsServer("Quad9", "9.9.9.9", "حماية من المواقع الضارة")
    )

    private val names = arrayOf(
        "example.com", "wikipedia.org", "github.com", "cloudflare.com",
        "microsoft.com", "apple.com", "stackoverflow.com", "mozilla.org"
    )

    /**
     * Queries every resolver in turn, round by round, so all of them see the same
     * network conditions. A resolver that does not answer counts as a lost query,
     * it is never given a made-up number.
     */
    fun measureAll(rounds: Int): List<DnsResult> {
        val rtts = HashMap<String, MutableList<Double>>()
        val lost = HashMap<String, Int>()
        val sent = HashMap<String, Int>()
        for (s in servers) {
            rtts[s.ip] = mutableListOf()
            lost[s.ip] = 0
            sent[s.ip] = 0
        }
        for (round in 0 until rounds) {
            for ((index, server) in servers.withIndex()) {
                val name = names[(round + index) % names.size]
                sent[server.ip] = (sent[server.ip] ?: 0) + 1
                val ms = query(server.ip, name)
                if (ms == null) {
                    lost[server.ip] = (lost[server.ip] ?: 0) + 1
                } else {
                    rtts[server.ip]?.add(ms)
                }
            }
        }
        return servers.map { server ->
            DnsResult(
                server = server,
                rtts = rtts[server.ip]?.toList() ?: emptyList(),
                lost = lost[server.ip] ?: 0,
                sent = sent[server.ip] ?: 0
            )
        }
    }

    /** Sends one real DNS A query over UDP and returns the round-trip time in ms. */
    private fun query(ip: String, name: String): Double? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = 1500
            val id = Random.nextInt(1, 65535)
            val request = buildQuery(id, name)
            val packet = DatagramPacket(request, request.size, InetAddress.getByName(ip), 53)
            val started = System.nanoTime()
            socket.send(packet)
            val buffer = ByteArray(512)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            if (response.length < 12) return null
            val answeredId = ((buffer[0].toInt() and 0xFF) shl 8) or (buffer[1].toInt() and 0xFF)
            if (answeredId != id) null else elapsed
        } catch (e: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildQuery(id: Int, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id shr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01) // recursion desired
        out.write(0x00)
        out.write(0x00)
        out.write(0x01) // one question
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        for (label in name.split('.')) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(0x00)
        out.write(0x00); out.write(0x01) // type A
        out.write(0x00); out.write(0x01) // class IN
        return out.toByteArray()
    }
}
