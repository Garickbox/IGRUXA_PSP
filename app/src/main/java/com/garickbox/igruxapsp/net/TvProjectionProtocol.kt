package com.garickbox.igruxapsp.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredTvHost(
    val name: String,
    val address: String,
    val tcpPort: Int = TvProjectionProtocol.TCP_GAME_PORT
)

data class TvStreamTransfer(
    val romId: String,
    val title: String,
    val fileName: String,
    val gameFile: File,
    val sramBytes: ByteArray?,
    val biosName: String?,
    val biosBytes: ByteArray?
)

data class RemotePadFrame(
    val port: Int,
    val buttonsMask: Int,
    val leftX: Float,
    val leftY: Float,
    val rightX: Float,
    val rightY: Float,
    val l2: Float,
    val r2: Float
)

data class MirrorStreamSession(
    val title: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val hasAudio: Boolean,
    val sampleRate: Int,
    val channels: Int,
    val socket: Socket,
    val input: DataInputStream
)

object TvProjectionProtocol {

    const val NSD_SERVICE_TYPE = "_igruxapsp._tcp."
    const val NSD_SERVICE_NAME = "IGRUXA_PSP_TV"
    const val TCP_GAME_PORT = 45935
    const val UDP_INPUT_PORT = 45936
    const val UDP_DISCOVERY_PORT = 45937
    private const val STREAM_MAGIC = 0x50535831
    private const val MIRROR_MAGIC = 0x50534D56
    private const val INPUT_MAGIC = 0x50534453
    private const val DISCOVERY_REQ = "IGRUXA_PSP_FIND_TV"
    private const val DISCOVERY_ACK_PREFIX = "IGRUXA_PSP_TV_HERE|"

    const val PKT_VIDEO_CONFIG: Byte = 1
    const val PKT_VIDEO_FRAME: Byte = 2
    const val PKT_AUDIO_PCM: Byte = 3
    const val PKT_STOP: Byte = 4

    fun getLocalIpv4Address(): String? {
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .firstOrNull { addr ->
                    addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress
                }?.hostAddress
        }.getOrNull()
    }

    fun startDiscoveryBroadcaster(
        deviceLabel: String,
        running: AtomicBoolean
    ): Thread {
        val t = Thread {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(UDP_DISCOVERY_PORT).apply {
                    broadcast = true
                    soTimeout = 1000
                }
                val buf = ByteArray(256)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        if (msg == DISCOVERY_REQ) {
                            val ack = "$DISCOVERY_ACK_PREFIX$deviceLabel|$TCP_GAME_PORT".toByteArray(Charsets.UTF_8)
                            socket.send(DatagramPacket(ack, ack.size, pkt.address, pkt.port))
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { socket?.close() }
            }
        }
        t.isDaemon = true
        t.start()
        return t
    }

    fun registerNsdService(
        context: Context,
        serviceName: String
    ): Pair<NsdManager, NsdManager.RegistrationListener>? {
        return runCatching {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                this.serviceName = serviceName
                this.serviceType = NSD_SERVICE_TYPE
                this.port = TCP_GAME_PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsd to listener
        }.getOrNull()
    }

    fun discoverTvHostsUdp(timeoutMs: Int = 1800): List<DiscoveredTvHost> {
        val found = linkedMapOf<String, DiscoveredTvHost>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 400
            }
            val req = DISCOVERY_REQ.toByteArray(Charsets.UTF_8)
            val targets = buildSet<InetAddress> {
                add(InetAddress.getByName("255.255.255.255"))
                runCatching {
                    NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                        ni.interfaceAddresses.forEach { ia ->
                            ia.broadcast?.let { add(it) }
                        }
                    }
                }
            }
            for (addr in targets) {
                runCatching { socket.send(DatagramPacket(req, req.size, addr, UDP_DISCOVERY_PORT)) }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(512)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    if (msg.startsWith(DISCOVERY_ACK_PREFIX)) {
                        val parts = msg.removePrefix(DISCOVERY_ACK_PREFIX).split("|")
                        val ip = pkt.address.hostAddress ?: continue
                        val name = parts.getOrNull(0)?.ifBlank { "Android TV" } ?: "Android TV"
                        val port = parts.getOrNull(1)?.toIntOrNull() ?: TCP_GAME_PORT
                        found[ip] = DiscoveredTvHost(name, ip, port)
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket?.close() }
        }
        return found.values.toList()
    }

    fun openMirrorHandshake(
        host: String,
        port: Int = TCP_GAME_PORT,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        hasAudio: Boolean,
        sampleRate: Int = 44100,
        channels: Int = 2
    ): Pair<Socket, DataOutputStream> {
        val sock = Socket()
        sock.connect(java.net.InetSocketAddress(host, port), 8000)
        sock.tcpNoDelay = true
        sock.soTimeout = 15000
        sock.sendBufferSize = 128 * 1024
        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 32768))
        out.writeInt(MIRROR_MAGIC)
        out.writeUTF(title)
        out.writeInt(width)
        out.writeInt(height)
        out.writeInt(fps)
        out.writeBoolean(hasAudio)
        out.writeInt(sampleRate)
        out.writeInt(channels)
        out.flush()
        val ack = DataInputStream(sock.getInputStream()).readUTF()
        if (ack != "OK") {
            runCatching { sock.close() }
            error("ТВ отклонил стрим: $ack")
        }
        return sock to out
    }

    fun streamGameToTv(
        host: String,
        port: Int = TCP_GAME_PORT,
        romId: String,
        title: String,
        fileName: String,
        fileToStream: File,
        sramBytes: ByteArray?,
        biosPair: Pair<String, ByteArray>?,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit
    ) {
        Socket(host, port).use { sock ->
            sock.soTimeout = 30000
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 65536))
            out.writeInt(STREAM_MAGIC)
            out.writeUTF(romId)
            out.writeUTF(title)
            out.writeUTF(fileName)

            val sram = sramBytes ?: ByteArray(0)
            out.writeInt(sram.size)
            if (sram.isNotEmpty()) out.write(sram)

            val bName = biosPair?.first ?: ""
            val bData = biosPair?.second ?: ByteArray(0)
            out.writeUTF(bName)
            out.writeInt(bData.size)
            if (bData.isNotEmpty()) out.write(bData)

            val total = fileToStream.length()
            out.writeLong(total)

            fileToStream.inputStream().use { input ->
                val buf = ByteArray(65536)
                var sent = 0L
                var lastReport = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    sent += n
                    val now = System.currentTimeMillis()
                    if (now - lastReport >= 120L) {
                        lastReport = now
                        onProgress(sent, total)
                    }
                }
                onProgress(sent, total)
            }
            out.flush()
            val ack = DataInputStream(sock.getInputStream()).readUTF()
            if (ack != "OK") error("ТВ не подтвердил приём: $ack")
        }
    }

    fun startTcpGameReceiver(
        destDir: File,
        running: AtomicBoolean,
        onStatus: (String) -> Unit,
        onGameReceived: (TvStreamTransfer) -> Unit,
        onMirrorStreamConnected: ((MirrorStreamSession) -> Unit)? = null
    ): ServerSocket {
        val server = ServerSocket(TCP_GAME_PORT)
        val t = Thread {
            while (running.get() && !server.isClosed) {
                try {
                    val client = server.accept()
                    Thread {
                        handleIncomingConnection(client, destDir, onStatus, onGameReceived, onMirrorStreamConnected)
                    }.apply { isDaemon = true }.start()
                } catch (_: Exception) {
                }
            }
        }
        t.isDaemon = true
        t.start()
        return server
    }

    private fun handleIncomingConnection(
        client: Socket,
        destDir: File,
        onStatus: (String) -> Unit,
        onGameReceived: (TvStreamTransfer) -> Unit,
        onMirrorStreamConnected: ((MirrorStreamSession) -> Unit)?
    ) {
        var transferOwnershipToMirror = false
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30000
            val inp = DataInputStream(BufferedInputStream(client.getInputStream(), 65536))
            val magic = inp.readInt()
            if (magic == MIRROR_MAGIC) {
                if (onMirrorStreamConnected == null) error("Приём стрима не поддерживается")
                val title = inp.readUTF()
                val width = inp.readInt().coerceIn(320, 1920)
                val height = inp.readInt().coerceIn(240, 1080)
                val fps = inp.readInt().coerceIn(24, 120)
                val hasAudio = inp.readBoolean()
                val sampleRate = inp.readInt().coerceIn(16000, 96000)
                val channels = inp.readInt().coerceIn(1, 2)
                DataOutputStream(client.getOutputStream()).apply {
                    writeUTF("OK")
                    flush()
                }
                transferOwnershipToMirror = true
                onMirrorStreamConnected(
                    MirrorStreamSession(
                        title = title,
                        width = width,
                        height = height,
                        fps = fps,
                        hasAudio = hasAudio,
                        sampleRate = sampleRate,
                        channels = channels,
                        socket = client,
                        input = inp
                    )
                )
                return
            }
            if (magic != STREAM_MAGIC) error("Неизвестный протокол")
            val romId = inp.readUTF()
            val title = inp.readUTF()
            val fileName = inp.readUTF().replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val sramLen = inp.readInt().coerceIn(0, 8 * 1024 * 1024)
            val sram = if (sramLen > 0) ByteArray(sramLen).also { inp.readFully(it) } else null
            val biosName = inp.readUTF()
            val biosLen = inp.readInt().coerceIn(0, 8 * 1024 * 1024)
            val biosBytes = if (biosLen > 0) ByteArray(biosLen).also { inp.readFully(it) } else null
            val gameLen = inp.readLong()
            if (gameLen <= 0L || gameLen > 4L * 1024L * 1024L * 1024L) {
                error("Некорректный размер файла: $gameLen")
            }

            destDir.mkdirs()
            val targetFile = File(destDir, "rx_${System.currentTimeMillis()}_$fileName")
            FileOutputStream(targetFile).use { fos ->
                val buf = ByteArray(65536)
                var remaining = gameLen
                var received = 0L
                var lastUi = 0L
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n < 0) error("Обрыв соединения во время передачи игры")
                    fos.write(buf, 0, n)
                    remaining -= n
                    received += n
                    val now = System.currentTimeMillis()
                    if (now - lastUi >= 250L) {
                        lastUi = now
                        val pct = ((received * 100) / gameLen).toInt().coerceIn(0, 100)
                        onStatus("Приём «$title»: $pct% (${received / (1024 * 1024)} МБ)")
                    }
                }
            }
            DataOutputStream(client.getOutputStream()).apply {
                writeUTF("OK")
                flush()
            }
            onGameReceived(
                TvStreamTransfer(
                    romId = romId,
                    title = title,
                    fileName = fileName,
                    gameFile = targetFile,
                    sramBytes = sram,
                    biosName = biosName.takeIf { it.isNotBlank() },
                    biosBytes = biosBytes
                )
            )
        } catch (t: Throwable) {
            onStatus("Ошибка приёма: ${t.message}")
        } finally {
            if (!transferOwnershipToMirror) {
                runCatching { client.close() }
            }
        }
    }

    fun encodePadFrame(frame: RemotePadFrame): ByteArray {
        return ByteBuffer.allocate(36).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(INPUT_MAGIC)
            putInt(frame.port)
            putInt(frame.buttonsMask)
            putFloat(frame.leftX)
            putFloat(frame.leftY)
            putFloat(frame.rightX)
            putFloat(frame.rightY)
            putFloat(frame.l2)
            putFloat(frame.r2)
        }.array()
    }

    fun decodePadFrame(data: ByteArray, length: Int): RemotePadFrame? {
        if (length < 36) return null
        val buf = ByteBuffer.wrap(data, 0, length).order(ByteOrder.BIG_ENDIAN)
        if (buf.int != INPUT_MAGIC) return null
        return RemotePadFrame(
            port = buf.int.coerceIn(0, 1),
            buttonsMask = buf.int,
            leftX = buf.float.coerceIn(-1f, 1f),
            leftY = buf.float.coerceIn(-1f, 1f),
            rightX = buf.float.coerceIn(-1f, 1f),
            rightY = buf.float.coerceIn(-1f, 1f),
            l2 = buf.float.coerceIn(0f, 1f),
            r2 = buf.float.coerceIn(0f, 1f)
        )
    }

    fun startUdpInputListener(
        running: AtomicBoolean,
        onFrame: (RemotePadFrame) -> Unit
    ): DatagramSocket {
        val sock = DatagramSocket(UDP_INPUT_PORT).apply { soTimeout = 1000 }
        val t = Thread {
            val buf = ByteArray(128)
            while (running.get() && !sock.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    decodePadFrame(pkt.data, pkt.length)?.let(onFrame)
                } catch (_: Exception) {
                }
            }
        }
        t.isDaemon = true
        t.start()
        return sock
    }
}
