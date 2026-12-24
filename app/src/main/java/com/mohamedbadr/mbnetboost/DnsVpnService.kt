package com.mohamedbadr.mbnetboost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A local VPN that does one thing: it sends DNS traffic to the resolver the user
 * picked. Only the route to that resolver's address goes through the tunnel, so
 * no other traffic of the phone is touched.
 *
 * The DNS packets that arrive in the tunnel are forwarded to the real resolver
 * over a protected socket and the answer is written back, so name resolution
 * keeps working while the resolver is changed.
 */
class DnsVpnService : VpnService() {

    companion object {
        const val ACTION_STOP = "com.mohamedbadr.mbnetboost.action.STOP"
        const val EXTRA_DNS = "dns_ip"
        private const val TAG = "MBNetBoost"
        private const val CHANNEL_ID = "mb_netboost_status"
        private const val NOTIFICATION_ID = 1001
        private const val TUN_ADDRESS = "10.111.222.1"
    }

    private var tunnel: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    private val forwarders: ExecutorService = Executors.newFixedThreadPool(4)

    @Volatile
    private var stopped = false

    @Volatile
    private var dnsIp: String = "1.1.1.1"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand action=" + (intent?.action ?: "start"))
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        intent?.getStringExtra(EXTRA_DNS)?.let { dnsIp = it }
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        if (!establish()) {
            Log.w(TAG, "could not establish the tunnel")
            shutdown()
        }
        return START_STICKY
    }

    private fun establish(): Boolean {
        return try {
            closeTunnel()
            stopped = false
            val builder = Builder()
                .setSession(getString(R.string.app_name))
                .addAddress(TUN_ADDRESS, 32)
                .addDnsServer(dnsIp)
                .addRoute(dnsIp, 32)
                .setMtu(1500)
                .allowFamily(OsConstants.AF_INET)
            val descriptor = builder.establish() ?: return false
            tunnel = descriptor
            VpnState.forwarded.set(0)
            VpnState.dnsIp = dnsIp
            VpnState.running = true
            VpnState.notifyChanged()
            worker = Thread { readLoop(descriptor) }.also { it.start() }
            Log.i(TAG, "tunnel established, dns=$dnsIp")
            true
        } catch (e: Exception) {
            Log.w(TAG, "establish failed: " + e.message)
            false
        }
    }

    private fun readLoop(descriptor: ParcelFileDescriptor) {
        val input = FileInputStream(descriptor.fileDescriptor)
        val output = FileOutputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)
        while (!stopped) {
            val read = try {
                input.read(buffer)
            } catch (e: Exception) {
                break
            }
            if (read <= 0) continue
            try {
                handlePacket(buffer, read, output)
            } catch (e: Exception) {
                Log.w(TAG, "packet handling failed: " + e.message)
            }
        }
    }

    private fun handlePacket(buffer: ByteArray, length: Int, output: FileOutputStream) {
        if (length < 28) return
        val version = (buffer[0].toInt() shr 4) and 0x0F
        if (version != 4) return
        val headerLength = (buffer[0].toInt() and 0x0F) * 4
        if (headerLength < 20 || length < headerLength + 8) return
        if ((buffer[9].toInt() and 0xFF) != 17) return // UDP only
        val destinationPort = ((buffer[headerLength + 2].toInt() and 0xFF) shl 8) or
            (buffer[headerLength + 3].toInt() and 0xFF)
        if (destinationPort != 53) return
        val sourcePort = ((buffer[headerLength].toInt() and 0xFF) shl 8) or
            (buffer[headerLength + 1].toInt() and 0xFF)
        val udpLength = ((buffer[headerLength + 4].toInt() and 0xFF) shl 8) or
            (buffer[headerLength + 5].toInt() and 0xFF)
        val end = minOf(length, headerLength + udpLength)
        if (end <= headerLength + 8) return

        val payload = buffer.copyOfRange(headerLength + 8, end)
        val sourceIp = buffer.copyOfRange(12, 16)
        val destinationIp = buffer.copyOfRange(16, 20)
        forwarders.execute {
            forward(payload, sourceIp, sourcePort, destinationIp, destinationPort, output)
        }
    }

    private fun forward(
        payload: ByteArray,
        clientIp: ByteArray,
        clientPort: Int,
        serverIp: ByteArray,
        serverPort: Int,
        output: FileOutputStream
    ) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (!protect(socket)) {
                Log.w(TAG, "protect() refused the socket")
                return
            }
            socket.soTimeout = 4000
            socket.send(DatagramPacket(payload, payload.size, InetAddress.getByAddress(serverIp), serverPort))
            val responseBuffer = ByteArray(4096)
            val response = DatagramPacket(responseBuffer, responseBuffer.size)
            socket.receive(response)
            val reply = buildReply(
                responseBuffer, response.length, clientIp, clientPort, serverIp, serverPort
            )
            synchronized(output) { output.write(reply) }
            val count = VpnState.forwarded.incrementAndGet()
            if (count <= 3L || count % 25L == 0L) {
                Log.i(TAG, "forwarded dns query count=" + count + " to " + dnsIp)
            }
        } catch (e: Exception) {
            // A resolver that does not answer is simply dropped, never faked.
            Log.w(TAG, "forward failed: " + e.message)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildReply(
        data: ByteArray,
        length: Int,
        clientIp: ByteArray,
        clientPort: Int,
        serverIp: ByteArray,
        serverPort: Int
    ): ByteArray {
        val total = 20 + 8 + length
        val packet = ByteArray(total)
        packet[0] = 0x45
        packet[1] = 0
        putShort(packet, 2, total)
        putShort(packet, 4, 0)
        putShort(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 17
        putShort(packet, 10, 0)
        System.arraycopy(serverIp, 0, packet, 12, 4)
        System.arraycopy(clientIp, 0, packet, 16, 4)
        putShort(packet, 10, checksum(packet, 0, 20))
        putShort(packet, 20, serverPort)
        putShort(packet, 22, clientPort)
        putShort(packet, 24, 8 + length)
        putShort(packet, 26, 0)
        System.arraycopy(data, 0, packet, 28, length)
        return packet
    }

    private fun putShort(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value shr 8) and 0xFF).toByte()
        target[offset + 1] = (value and 0xFF).toByte()
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var index = offset
        val end = offset + length
        while (index + 1 < end) {
            sum += ((data[index].toInt() and 0xFF) shl 8) or (data[index + 1].toInt() and 0xFF)
            index += 2
        }
        if (index < end) sum += (data[index].toInt() and 0xFF) shl 8
        while ((sum shr 16) != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        channel.enableVibration(false)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DnsVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("DNS شغال: $dnsIp — VPN محلي")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "إيقاف", stop)
            .build()
    }

    private fun closeTunnel() {
        try {
            tunnel?.close()
        } catch (_: Exception) {
        }
        tunnel = null
        worker = null
    }

    private fun shutdown() {
        Log.i(TAG, "shutdown")
        stopped = true
        VpnState.running = false
        VpnState.notifyChanged()
        closeTunnel()
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        Log.i(TAG, "vpn permission revoked")
        shutdown()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        stopped = true
        VpnState.running = false
        VpnState.notifyChanged()
        closeTunnel()
        forwarders.shutdownNow()
        super.onDestroy()
    }
}
