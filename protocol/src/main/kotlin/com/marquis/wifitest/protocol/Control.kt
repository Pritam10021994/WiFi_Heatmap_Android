package com.marquis.wifitest.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.SocketFactory

/**
 * Master ⇄ slave control protocol: newline-delimited JSON over TCP on the ONT LAN.
 *
 * Why the slave is the TCP client: a slave switches its own Wi-Fi off during the test, so it
 * loses the link. It therefore receives a complete plan (timers, iterations…), runs it
 * autonomously, reconnects to the master by itself and uploads any results it queued while offline.
 */
object Ports {
    const val CONTROL = 47877
    const val BEACON = 47878
    const val THROUGHPUT = 5299
}

const val PROTO_VERSION = 1

@Serializable
enum class SlaveState { IDLE, STARTING, RUNNING, WIFI_OFF_TIMER, STOPPING, ERROR }

@Serializable
sealed class Msg

/** slave → master, first message after connecting. */
@Serializable
@SerialName("hello")
data class Hello(
    val deviceId: String,
    val name: String,
    val model: String = "",
    val android: String = "",
    val firmware: String = "",
    val appVersion: String = "",
    val proto: Int = PROTO_VERSION,
) : Msg()

/** slave → master, every ~2 s while connected. */
@Serializable
@SerialName("status")
data class Status(
    val deviceId: String,
    val state: SlaveState = SlaveState.IDLE,
    val runId: String = "",
    val iteration: Int = 0,
    val total: Int = 0,
    val phase: String = "",
    val phaseElapsedSec: Int = 0,
    val passed: Int = 0,
    val failed: Int = 0,
    val wifi: WifiBrief = WifiBrief(),
    val pendingUploads: Int = 0,
    val message: String = "",
    val ts: Long = 0,
) : Msg()

/** slave → master: one finished iteration (re-sent until acknowledged by a later status). */
@Serializable
@SerialName("result")
data class ResultMsg(val deviceId: String, val runId: String, val iteration: CdIteration) : Msg()

/** slave → master: the complete run (on finish / stop). */
@Serializable
@SerialName("run")
data class RunMsg(val run: CdRun) : Msg()

@Serializable
@SerialName("ack")
data class Ack(val cmd: String, val ok: Boolean, val message: String = "") : Msg()

@Serializable
@SerialName("hb")
data class Heartbeat(val ts: Long = 0) : Msg()

/** master → slave: start Test Case 3 with this plan. */
@Serializable
@SerialName("cmd_start")
data class CmdStart(val runId: String, val config: CdConfig, val source: String = "Master", val ont: OntInfo = OntInfo()) : Msg()

@Serializable
@SerialName("cmd_stop")
data class CmdStop(val reason: String = "Stopped by master") : Msg()

/** master → slave: one-shot "Wi-Fi OFF for N s, then back ON" (the slave turns itself back on). */
@Serializable
@SerialName("cmd_wifi_off")
data class CmdWifiOff(val seconds: Int) : Msg()

/** master → slave: vibrate + flash so the tester can find the phone. */
@Serializable
@SerialName("cmd_identify")
data class CmdIdentify(val seconds: Int = 3) : Msg()

/** master → slave: rename the device as shown on the master. */
@Serializable
@SerialName("cmd_rename")
data class CmdRename(val name: String) : Msg()

/** master → slave: send the lower-layer log (logcat capture) of a run back in chunks. */
@Serializable
@SerialName("cmd_get_log")
data class CmdGetLog(val runId: String) : Msg()

/** slave → master: one piece of a run's log file (text, ≤ 48 KB per chunk). [total] = number of chunks; 0 = no log. */
@Serializable
@SerialName("log_chunk")
data class LogChunk(val deviceId: String, val runId: String, val seq: Int, val total: Int, val text: String = "", val note: String = "") : Msg()

/** UDP broadcast from the master so slaves find it without typing an IP. */
@Serializable
data class Beacon(
    val t: String = BEACON_TAG,
    val name: String = "",
    val port: Int = Ports.CONTROL,
    val tputPort: Int = Ports.THROUGHPUT,
    val proto: Int = PROTO_VERSION,
) {
    companion object { const val BEACON_TAG = "ontwifi-master" }
}

object Proto {
    val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    fun encode(m: Msg): String = json.encodeToString(Msg.serializer(), m)
    fun decode(line: String): Msg? = runCatching { json.decodeFromString(Msg.serializer(), line) }.getOrNull()

    fun encodeRun(r: CdRun): String = json.encodeToString(CdRun.serializer(), r)
    fun decodeRun(s: String): CdRun? = runCatching { json.decodeFromString(CdRun.serializer(), s) }.getOrNull()
}

// =============================================================================== connection

class LineConnection(val socket: Socket) : Closeable {
    private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    private val writeLock = Any()
    val remoteHost: String = socket.inetAddress?.hostAddress ?: ""

    @Volatile
    var isClosed = false
        private set

    fun send(m: Msg): Boolean = synchronized(writeLock) {
        if (isClosed) return false
        try {
            writer.write(Proto.encode(m))
            writer.write("\n")
            writer.flush()
            true
        } catch (e: Exception) {   // IOException, or a RuntimeException such as NetworkOnMainThreadException
            close()
            false
        }
    }

    /** Blocks until a message arrives; null when the connection is gone (or read timeout). */
    fun read(): Msg? {
        while (!isClosed) {
            val line = try {
                reader.readLine()
            } catch (e: SocketTimeoutException) {
                null
            } catch (e: IOException) {
                null
            } ?: run { close(); return null }
            if (line.isBlank()) continue
            Proto.decode(line)?.let { return it }
        }
        return null
    }

    override fun close() {
        isClosed = true
        runCatching { socket.close() }
    }

    companion object {
        fun connect(host: String, port: Int, factory: SocketFactory = SocketFactory.getDefault(), timeoutMs: Int = 4000, readTimeoutMs: Int = 20_000): LineConnection {
            val s = factory.createSocket()
            try {
                s.connect(InetSocketAddress(host, port), timeoutMs)
                s.tcpNoDelay = true
                s.keepAlive = true
                s.soTimeout = readTimeoutMs
            } catch (e: IOException) {
                runCatching { s.close() }
                throw e
            }
            return LineConnection(s)
        }
    }
}

// =============================================================================== master side

class ControlServer(
    private val port: Int = Ports.CONTROL,
    private val listener: Listener,
    private val readTimeoutMs: Int = 20_000,
) : Closeable {

    interface Listener {
        fun onHello(peer: Peer, hello: Hello)
        fun onMessage(peer: Peer, msg: Msg)
        fun onDisconnected(peer: Peer)
    }

    class Peer(val conn: LineConnection) {
        @Volatile var deviceId: String? = null
        val remoteHost: String get() = conn.remoteHost
        fun send(m: Msg) = conn.send(m)
        fun close() = conn.close()
    }

    private var server: ServerSocket? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "ctl-server").apply { isDaemon = true } }
    private val peers = ConcurrentHashMap.newKeySet<Peer>()

    val boundPort: Int get() = server?.localPort ?: -1
    val isRunning: Boolean get() = server?.isClosed == false

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        pool.execute {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: IOException) { break }
                runCatching { s.tcpNoDelay = true; s.keepAlive = true; s.soTimeout = readTimeoutMs }
                val peer = Peer(LineConnection(s))
                peers += peer
                pool.execute { serve(peer) }
            }
        }
    }

    private fun serve(peer: Peer) {
        try {
            while (true) {
                val m = peer.conn.read() ?: break
                when (m) {
                    is Hello -> { peer.deviceId = m.deviceId; listener.onHello(peer, m) }
                    is Heartbeat -> { peer.send(Heartbeat(System.currentTimeMillis())); listener.onMessage(peer, m) }
                    else -> listener.onMessage(peer, m)
                }
            }
        } catch (_: Exception) {
        } finally {
            peer.close()
            peers -= peer
            listener.onDisconnected(peer)
        }
    }

    override fun close() {
        runCatching { server?.close() }
        peers.forEach { it.close() }
        pool.shutdownNow()
    }
}

// =============================================================================== discovery

class BeaconSender(
    private val beacon: () -> Beacon,
    private val targets: () -> List<InetAddress>,
    private val intervalMs: Long = 2000,
    /** Lets Android bind the socket to the LAN network (so beacons never go out over mobile data). */
    private val binder: (DatagramSocket) -> Unit = {},
) : Closeable {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            val sock = runCatching { DatagramSocket().apply { broadcast = true; runCatching { binder(this) } } }.getOrNull() ?: return@Thread
            sock.use {
                while (running) {
                    val data = Proto.json.encodeToString(Beacon.serializer(), beacon()).toByteArray()
                    val dests = (targets() + InetAddress.getByName("255.255.255.255")).distinct()
                    for (d in dests) runCatching { it.send(DatagramPacket(data, data.size, d, Ports.BEACON)) }
                    try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { break }
                }
            }
        }, "beacon-tx").apply { isDaemon = true; start() }
    }

    override fun close() {
        running = false
        thread?.interrupt()
    }
}

object BeaconListener {
    /** Waits up to [timeoutMs] for a master beacon. Returns master host + payload. */
    fun listen(timeoutMs: Int, binder: (DatagramSocket) -> Unit = {}): Pair<String, Beacon>? {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                binder(this)
                bind(InetSocketAddress(Ports.BEACON))
                soTimeout = 500
            }
        } catch (e: Exception) {
            return null
        }
        sock.use {
            val buf = ByteArray(2048)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try {
                    it.receive(p)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: IOException) {
                    return null
                }
                val text = String(p.data, p.offset, p.length, Charsets.UTF_8)
                val b = runCatching { Proto.json.decodeFromString(Beacon.serializer(), text) }.getOrNull() ?: continue
                if (b.t == Beacon.BEACON_TAG) return (p.address.hostAddress ?: continue) to b
            }
        }
        return null
    }
}
