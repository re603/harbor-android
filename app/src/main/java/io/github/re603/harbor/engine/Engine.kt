package io.github.re603.harbor.engine

import io.github.re603.harbor.core.Crypto
import io.github.re603.harbor.core.ProtocolException
import io.github.re603.harbor.core.SecureChannel
import io.github.re603.harbor.core.Wire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Harbor on an Android device: listens for PCs and other Android devices, finds and
 * calls other Android devices, pairs, keeps links, sends and receives.
 * Plain JVM code; everything that needs the platform comes in through interfaces.
 */
class Engine(
    private val persistence: Persistence,
    private val files: FileGateway,
    defaultName: String,
    private val tcpPort: Int = Wire.PORT,
    private val udpPort: Int = Wire.PORT,
    private val pairTimeoutMs: Long = 60_000,
    /** "phone" or "tablet". */
    private val kind: String = "phone",
) {
    interface Listener {
        /** A transfer reached DONE, FAILED or CANCELLED. Called on a worker thread. */
        fun onFinished(transfer: Transfer) {}
        /** A pairing was added. */
        fun onPaired(pcName: String) {}
        /** Another device asks to pair; the question is open until [onPairRequestGone]. */
        fun onPairRequest(name: String) {}
        fun onPairRequestGone() {}
    }

    /** [addr] is the last known "ip:port" of an Android device (a PC is never called). */
    private class Peer(val id: String, var name: String, val psk: ByteArray, val kind: String, @Volatile var addr: String? = null)

    /** [direct]: the other side is an Android device, reachable at [addr] for sending. */
    private class Link(
        val pcId: String,
        val socket: Socket,
        val channel: SecureChannel,
        val direct: Boolean,
        val addr: InetSocketAddress?,
    ) {
        /** When the PC was last heard on this link (System.nanoTime). */
        @Volatile var heard = System.nanoTime()

        /** When this link was last checked because the other side said it has none (ms). */
        var checked = 0L
        fun close() = closeQuietly(socket)
    }

    private class Job(val id: String, val pcId: String, val source: Source?) {
        @Volatile var socket: Socket? = null
        @Volatile var cancelled = false
        @Volatile var items: List<SourceItem>? = null
        var started = false
        var released = false

        /** How often this send went back to waiting because the other device was gone. */
        var postponed = 0

        /** When the write to the other device that is under way began (System.nanoTime), or 0. */
        @Volatile var writing = 0L
    }

    private class PairSession(val socket: Socket) {
        val answers = LinkedBlockingQueue<Boolean>()
    }

    /** An unpaired device nearby. A PC has no [addr]: it cannot be called, only asked. */
    private class Near(val name: String, val kind: String, val addr: InetSocketAddress?, val seen: Long)

    private val lock = Any()
    private var meId = ""
    private var meName = ""
    private val peers = LinkedHashMap<String, Peer>()
    private val removed = LinkedHashMap<String, Peer>()
    private val links = HashMap<String, Link>()
    private val jobs = HashMap<String, Job>()
    private var pairSession: PairSession? = null
    private val nearby = LinkedHashMap<String, Near>()
    private val dialing = HashSet<String>()
    private val redial = HashMap<String, LongArray>()

    /** The PC this device is asking to pair with, and until when. */
    private var asking: String? = null
    private var askUntil = 0L

    /** The Android device this device is asking to pair with, and the connection for it. */
    private var outPairId: String? = null
    private var outPair: Socket? = null

    @Volatile private var seeking = false

    /** Looking for new devices: the "Add device" screen is open and on screen. */
    private val looking get() = seeking && uiVisible
    @Volatile private var burstUntil = 0L
    private var lastSlow = 0L
    private var lastLinkCheck = 0L

    /** Extra addresses that get every probe and announcement; for tests without a shared network. */
    @Volatile var extraTargets: List<InetSocketAddress> = emptyList()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    @Volatile var listener: Listener? = null

    /** Optional hook for seeing why something failed while developing. */
    @Volatile var trace: ((String, Throwable) -> Unit)? = null

    /** True while the app's main screen is visible. */
    @Volatile var uiVisible = false

    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile var boundPort = 0
        private set
    @Volatile var boundUdpPort = 0
        private set
    private val connections = AtomicInteger(0)
    private val saver = Executors.newSingleThreadExecutor { r -> Thread(r, "harbor-save").apply { isDaemon = true } }
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "harbor-tick").apply { isDaemon = true } }

    init {
        load(defaultName)
    }

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        thread(name = "harbor-listen", isDaemon = true) { listenLoop() }
        thread(name = "harbor-udp", isDaemon = true) { udpLoop() }
        ticker.scheduleWithFixedDelay({ runCatching { tick() } }, 2, 2, TimeUnit.SECONDS)
        wake()
    }

    fun stop() {
        running = false
        closeQuietly(server)
        runCatching { udp?.close() }
        val open = synchronized(lock) { links.values.toList() }
        open.forEach { it.close() }
        ticker.shutdownNow()
    }

    val myId get() = meId

    // ------------------------------------------------------------------ user actions

    fun setName(name: String) {
        val clean = cleanName(name)
        if (clean.isEmpty()) return
        val open = synchronized(lock) {
            if (clean == meName) return
            meName = clean
            links.values.toList()
        }
        _state.update { it.copy(meName = clean) }
        persist()
        for (link in open) worker { link.channel.writeJson(msg("name").put("name", clean)) }
    }

    fun setTarget(id: String) {
        _state.update { it.copy(targetId = id) }
        persist()
    }

    /** Removes a pairing and tells the PC, now or the next time it shows up. */
    fun removeDevice(id: String) {
        val link: Link?
        val waiting: List<Job>
        synchronized(lock) {
            val peer = peers.remove(id) ?: return
            link = links.remove(id)
            if (link == null) removed[id] = peer
            waiting = jobs.values.filter { it.pcId == id }
        }
        waiting.forEach { cancel(it.id) }
        refreshDevices()
        persist()
        if (link != null) worker {
            runCatching { link.channel.writeJson(msg("unpair")) }
            link.close()
        }
    }

    /** The user's answer to "Pair with this device?". */
    fun answerPairing(accept: Boolean) {
        val s = synchronized(lock) { pairSession }
        if (s != null) s.answers.offer(accept) else cancelPairing()
    }

    /** The "Add device" screen is open: look for devices and list the ones that show up. */
    fun setSeeking(on: Boolean) {
        if (seeking == on) return
        seeking = on
        if (on) worker { round() } else clearNearby()
    }

    /** The user picked a device on the "Add device" screen. */
    fun pairWith(id: String) {
        val near: Near
        synchronized(lock) {
            near = nearby[id] ?: return
            val q = _state.value.pairing
            if (q != null && (q.step == PairStep.ASK || q.step == PairStep.WAITING || q.step == PairStep.WORKING)) return
            if (pairSession != null || outPairId != null) return
            if (near.addr == null) {
                asking = id
                askUntil = now() + pairTimeoutMs
            } else {
                outPairId = id
            }
        }
        setPairing(PairingUi(id, near.name, PairStep.WAITING, near.kind))
        val addr = near.addr ?: return
        thread(name = "harbor-pair", isDaemon = true) {
            val outcome = try {
                runPairing(id, near, addr)
            } catch (e: Exception) {
                trace?.invoke("pair", e)
                PairStep.FAILED
            }
            synchronized(lock) {
                if (outPairId == id) {
                    outPairId = null
                    outPair = null
                }
            }
            if (outcome == PairStep.DONE) pairedNow(id) else endPairing(id, outcome)
        }
    }

    /** Stops waiting for the other device, or puts a finished pairing message away. */
    fun cancelPairing() {
        val s = synchronized(lock) {
            asking = null
            outPairId = null
            outPair.also { outPair = null }
        }
        closeQuietly(s)
        _state.update {
            val q = it.pairing
            if (q != null && q.step != PairStep.ASK && q.step != PairStep.WORKING) it.copy(pairing = null) else it
        }
    }

    /** Starts sending [source] to a paired PC. Returns the transfer id. */
    fun send(deviceId: String, source: Source, id: String = Crypto.randomId()): String? {
        val job = Job(id, deviceId, source)
        val name = synchronized(lock) {
            val peer = peers[deviceId] ?: return null
            jobs[id] = job
            peer.name
        }
        val t = Transfer(
            id = id, deviceId = deviceId, deviceName = name, outgoing = true, name = source.hint,
            tops = 1, files = 0, bytes = -1, done = 0, state = TState.WAITING, time = now(),
        )
        _state.update {
            // A send to one device chooses it; "All devices" stays chosen.
            it.copy(transfers = (listOf(t) + it.transfers).take(HISTORY), targetId = if (it.all) it.targetId else deviceId)
        }
        thread(name = "harbor-prepare", isDaemon = true) {
            try {
                val items = source.items()
                if (items.isEmpty()) throw IOException("nothing to send")
                val fileItems = items.filter { !it.isDir }
                val bytes = if (fileItems.any { it.size < 0 }) -1L else fileItems.sumOf { it.size }
                val tops = items.map { it.path.substringBefore('/') }.distinct()
                update(id) { it.copy(name = tops.first(), tops = tops.size, files = fileItems.size, bytes = bytes) }
                job.items = items
                if (job.cancelled) return@thread
                val link = synchronized(lock) { links[deviceId] }
                if (link != null) begin(link, job) else wake()
            } catch (e: Exception) {
                trace?.invoke("prepare", e)
                finish(job, TState.FAILED)
            }
        }
        return id
    }

    fun cancel(transferId: String) {
        val job = synchronized(lock) { jobs[transferId] } ?: return
        job.cancelled = true
        val socket = job.socket
        if (socket != null) {
            // Tell the PC first, so it shows "Cancelled" rather than a failure.
            // (On a worker: this is called from the screen, which may not use the network.)
            val link = synchronized(lock) { links[job.pcId] }
            worker {
                if (link != null) runCatching { link.channel.writeJson(msg("cancel").put("transfer", transferId)) }
                closeQuietly(socket)
            }
        } else {
            finish(job, TState.CANCELLED)
        }
    }

    /**
     * A transfer broke. If the PC cancelled it, its word arrives over the link at about
     * the same moment: give it a little time before calling this a failure.
     */
    private fun wasCancelled(job: Job): Boolean {
        repeat(20) {
            if (job.cancelled) return true
            if (synchronized(lock) { links[job.pcId] } == null) return job.cancelled
            sleep(25)
        }
        return job.cancelled
    }

    /**
     * The app was opened or the network changed: check that the links are really alive
     * (a device may have vanished without a word) and look for the ones that are missing.
     */
    fun checkLinks() {
        val open = synchronized(lock) { links.values.toList() }
        open.forEach { probe(it) }
        wake()
    }

    fun clearNearby() {
        synchronized(lock) { nearby.clear() }
        _state.update { it.copy(nearby = emptyList()) }
    }

    // ------------------------------------------------------------------ listening

    private fun listenLoop() {
        while (running) {
            var s: ServerSocket? = null
            try {
                s = ServerSocket()
                s.reuseAddress = true
                try {
                    s.bind(InetSocketAddress(tcpPort))
                } catch (e: IOException) {
                    s.bind(InetSocketAddress(0))
                }
                server = s
                boundPort = s.localPort
                while (running) {
                    val c = s.accept()
                    if (connections.get() >= MAX_CONNECTIONS) {
                        closeQuietly(c)
                        continue
                    }
                    connections.incrementAndGet()
                    thread(name = "harbor-conn", isDaemon = true) {
                        try {
                            handle(c)
                        } catch (e: Throwable) {
                            // A broken connection never takes the app down.
                        } finally {
                            closeQuietly(c)
                            connections.decrementAndGet()
                        }
                    }
                }
            } catch (e: Throwable) {
                // Fall through and listen again.
            } finally {
                closeQuietly(s)
            }
            if (running) sleep(1000)
        }
    }

    private fun udpLoop() {
        val buf = ByteArray(2048)
        while (running) {
            var s: DatagramSocket? = null
            try {
                s = DatagramSocket(null)
                s.reuseAddress = true
                s.broadcast = true
                s.bind(InetSocketAddress(udpPort))
                udp = s
                boundUdpPort = s.localPort
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    try {
                        val m = Wire.parse(p.data, p.offset, p.length)
                        val id = m.optString("id")
                        if (m.optInt("harbor") != 1 || !Crypto.isId(id) || id == meId) continue
                        when (m.optString("type")) {
                            "probe" -> onProbe(s, m, id, p)
                            "here" -> onHere(m, id, p)
                            "declined" -> onDeclined(id)
                        }
                    } catch (e: Exception) {
                        // Ignore anything that is not a proper message.
                    }
                }
            } catch (e: Throwable) {
                // Fall through and bind again.
            } finally {
                runCatching { s?.close() }
            }
            if (running) sleep(2000)
        }
    }

    /** Another device is looking around. Answer if it may know that we are here. */
    private fun onProbe(s: DatagramSocket, m: JSONObject, id: String, p: DatagramPacket) {
        val pairing = m.optBoolean("pairing")
        val theirKind = kindOf(m.optString("kind"), "pc")
        val addr = if (theirKind == "pc") null else InetSocketAddress(p.address, m.optInt("port", Wire.PORT))
        if (looking) noteNearby(id, cleanName(m.optString("name")), theirKind, addr)
        if (addr != null) found(id, addr)
        val body = Crypto.utf8((answerTo(id, pairing) ?: return).toString())
        s.send(DatagramPacket(body, body.size, p.socketAddress))
    }

    /** An Android device answered our probe, or says by itself that it is here. */
    private fun onHere(m: JSONObject, id: String, p: DatagramPacket) {
        val to = m.optString("to")
        if (to.isNotEmpty() && to != meId) return
        val addr = InetSocketAddress(p.address, m.optInt("port", Wire.PORT))
        val known = synchronized(lock) { peers.containsKey(id) || removed.containsKey(id) }
        if (known) {
            if (m.optBoolean("paired")) found(id, addr)
            // It says "I am here" to us by name, so it has no link to us. If we still
            // hold one, it is probably dead (the device left without a word): check it,
            // and the next "I am here" finds us free to connect again.
            if (to == meId) {
                val stale = synchronized(lock) {
                    links[id]?.takeIf { now() - it.checked > 4000 }?.also { it.checked = now() }
                }
                if (stale != null) probe(stale)
            }
        } else if (looking && to.isEmpty()) {
            noteNearby(id, cleanName(m.optString("name")), kindOf(m.optString("kind"), "phone"), addr)
        }
    }

    /** The PC we asked said no. */
    private fun onDeclined(id: String) {
        synchronized(lock) {
            if (asking != id) return
            asking = null
        }
        endPairing(id, PairStep.DECLINED)
    }

    /**
     * What to tell a device that is looking around, or null to stay silent: we answer the
     * ones we are paired with, the ones looking for new devices, and the PC we are asking.
     */
    private fun answerTo(id: String, pairing: Boolean): JSONObject? {
        val known: Boolean
        val ask: Boolean
        synchronized(lock) {
            known = peers.containsKey(id) || removed.containsKey(id)
            ask = asking == id
        }
        if (!(known || pairing || ask)) return null
        return here(id).also { if (ask) it.put("ask", true) }
    }

    private fun here(pcId: String): JSONObject {
        val paired = synchronized(lock) { peers.containsKey(pcId) }
        return JSONObject().put("harbor", 1).put("type", "here").put("id", meId).put("name", meName)
            .put("kind", kind).put("port", boundPort).put("paired", paired)
    }

    private fun nearbyList() = nearby.map { NearbyUi(it.key, it.value.name, it.value.kind) }

    private fun noteNearby(id: String, name: String, kind: String, addr: InetSocketAddress?) {
        val list = synchronized(lock) {
            if (peers.containsKey(id) || name.isEmpty()) return
            nearby[id] = Near(name, kind, addr, now())
            nearbyList()
        }
        _state.update { if (it.nearby == list) it else it.copy(nearby = list) }
    }

    private fun expireNearby() {
        val list = synchronized(lock) {
            if (nearby.isEmpty()) return
            val limit = now() - NEARBY_TTL
            val waiting = asking ?: outPairId
            nearby.entries.removeAll { it.value.seen < limit && it.key != waiting }
            nearbyList()
        }
        _state.update { if (it.nearby == list) it else it.copy(nearby = list) }
    }

    // ------------------------------------------------------------------ looking for devices

    /** In a pair of Android devices the one with the smaller id makes the calls. */
    private fun dials(peer: Peer) = peer.kind != "pc" && meId < peer.id

    private fun tick() {
        expireNearby()
        val gaveUp = synchronized(lock) {
            val id = asking
            if (id != null && now() > askUntil) {
                asking = null
                id
            } else {
                null
            }
        }
        if (gaveUp != null) endPairing(gaveUp, PairStep.FAILED)
        // A write to a device that vanished blocks for many minutes by itself: after
        // 30 s without getting anything out, the transfer is over.
        val limit = DATA_TIMEOUT * 1_000_000L
        val stuck = synchronized(lock) {
            val t = System.nanoTime()
            jobs.values.filter { val w = it.writing; w != 0L && t - w > limit }
        }
        stuck.forEach { closeQuietly(it.socket) }
        // While the app is on screen "Connected" has to stay true. A PC checks its own
        // link; nobody else checks one between two Android devices.
        if (uiVisible && now() - lastLinkCheck >= 10_000) {
            lastLinkCheck = now()
            synchronized(lock) { links.values.filter { it.direct } }.forEach { probe(it) }
        }
        // Only the screens show this, and only the real app looks at the real network.
        if (uiVisible && udpPort == Wire.PORT) {
            val none = !onLocalNetwork()
            _state.update { if (it.noNetwork == none) it else it.copy(noNetwork = none) }
        }
        round()
    }

    /** Something happened that makes it worth looking for paired devices right now. */
    private fun wake() {
        burstUntil = now() + BURST_MS
        synchronized(lock) { redial.clear() }
        worker { round() }
    }

    /**
     * One round of looking: a probe for everyone, and a call to the last known address of
     * each paired device that we dial and that is not linked. Outside the half minute
     * after [wake] (and while the app is not on screen) this happens only now and then,
     * to save the battery.
     */
    private fun round() {
        if (!running) return
        val t = now()
        val due = ArrayList<Pair<Peer, InetSocketAddress>>()
        val unicast = ArrayList<InetSocketAddress>()
        val probe: Boolean
        val sweep: Boolean
        synchronized(lock) {
            val mine = (peers.values + removed.values).filter { dials(it) && !links.containsKey(it.id) && it.id !in dialing }
            val slow = t - lastSlow >= SLOW_MS
            val active = mine.isNotEmpty() && (uiVisible || t < burstUntil || slow)
            if (active && slow) lastSlow = t
            probe = looking || active
            // Not in the quiet background rounds: a sweep is a few hundred small packets.
            sweep = looking || (active && (uiVisible || t < burstUntil))
            if (active) {
                for (peer in mine) {
                    val addr = parseAddr(peer.addr) ?: continue
                    unicast.add(InetSocketAddress(addr.address, Wire.PORT))
                    val rd = redial.getOrPut(peer.id) { longArrayOf(0, 0) }
                    if (t >= rd[1]) {
                        rd[1] = t + REDIAL_STEPS[minOf(rd[0].toInt(), REDIAL_STEPS.size - 1)]
                        rd[0]++
                        due.add(peer to addr)
                    }
                }
            }
        }
        if (probe) {
            val name = synchronized(lock) { meName }
            val body = JSONObject().put("harbor", 1).put("type", "probe").put("id", meId).put("name", name)
                .put("kind", kind).put("pairing", looking).put("port", boundPort)
            val everyone = if (sweep) sweepTargets() else emptyList()
            sendDatagram(Crypto.utf8(body.toString()), broadcastTargets() + unicast + extraTargets + everyone)
        }
        for ((peer, addr) in due) dial(peer, addr)
        // Said every round of the busy half minute, not once: right after the network
        // changes this device often has no address yet.
        if (uiVisible || t < burstUntil) announce()
    }

    /** Tells the paired devices that dial us where we are; they cannot know we just arrived. */
    private fun announce() {
        val waiting = synchronized(lock) {
            peers.values.filter { it.kind != "pc" && !dials(it) && !links.containsKey(it.id) }
                .map { it.id to parseAddr(it.addr) }
        }
        val everyone = if (waiting.isEmpty()) emptyList() else sweepTargets()
        for ((id, addr) in waiting) {
            val body = Crypto.utf8(here(id).put("to", id).toString())
            val last = if (addr != null) listOf(InetSocketAddress(addr.address, Wire.PORT)) else emptyList()
            sendDatagram(body, last + broadcastTargets() + extraTargets + everyone)
        }
    }

    private fun broadcastTargets(): List<InetSocketAddress> {
        // Only on the real port: a test run must not talk to the devices around it.
        if (udpPort != Wire.PORT) return emptyList()
        val out = ArrayList<InetSocketAddress>()
        runCatching { out.add(InetSocketAddress(InetAddress.getByName("255.255.255.255"), Wire.PORT)) }
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { out.add(InetSocketAddress(it, Wire.PORT)) }
            }
        }
        return out
    }

    /**
     * Every address of the network(s) we are on, one by one. Some routers do not pass a
     * broadcast from one Wi-Fi device to another; a message sent straight to an address
     * always arrives.
     */
    private fun sweepTargets(): List<InetSocketAddress> {
        if (udpPort != Wire.PORT) return emptyList()
        val out = ArrayList<InetSocketAddress>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    // No broadcast address: not a local network (mobile data, a VPN).
                    if (ia.broadcast == null) continue
                    for (a in neighbours(ia.address.address, ia.networkPrefixLength.toInt())) {
                        out.add(InetSocketAddress(a, Wire.PORT))
                    }
                }
            }
        }
        return out
    }

    /** Wi-Fi, or our own hotspot: anything with a broadcast address (mobile data has none). */
    private fun onLocalNetwork(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence().any { ni ->
            ni.isUp && !ni.isLoopback && ni.interfaceAddresses.any { it.broadcast != null }
        }
    }.getOrDefault(true)

    private fun sendDatagram(body: ByteArray, targets: List<InetSocketAddress>) {
        val s = udp ?: return
        for (t in targets.distinct()) runCatching { s.send(DatagramPacket(body, body.size, t)) }
    }

    /** A paired device showed itself at [addr]: connect, if that is our part. */
    private fun found(id: String, addr: InetSocketAddress) {
        val peer = synchronized(lock) {
            (peers[id] ?: removed[id])?.takeIf { dials(it) && !links.containsKey(id) }
        } ?: return
        dial(peer, addr)
    }

    private fun dial(peer: Peer, addr: InetSocketAddress) {
        synchronized(lock) {
            if (links.containsKey(peer.id) || !dialing.add(peer.id)) return
        }
        thread(name = "harbor-dial", isDaemon = true) {
            try {
                outLink(peer, addr)
            } catch (e: Throwable) {
                trace?.invoke("dial", e)
            } finally {
                synchronized(lock) { dialing.remove(peer.id) }
            }
        }
    }

    private fun hello(want: String): JSONObject {
        val name = synchronized(lock) { meName }
        return JSONObject().put("harbor", 1).put("type", "hello").put("want", want).put("id", meId)
            .put("name", name).put("kind", kind).put("port", boundPort)
    }

    /** Opens an encrypted connection to a paired Android device. The caller closes the socket. */
    private fun openSession(peer: Peer, addr: InetSocketAddress, holder: (Socket) -> Unit): SecureChannel {
        val s = Socket()
        holder(s)
        s.connect(addr, CONNECT_TIMEOUT)
        s.tcpNoDelay = true
        s.soTimeout = HANDSHAKE_TIMEOUT
        val kp = Crypto.ecGenerate()
        val ephA = Crypto.ecPublicBytes(kp.public)
        val nonceA = Crypto.randomBytes(32)
        val output = s.getOutputStream()
        Wire.writePlain(output, hello("session").put("nonce", Crypto.b64(nonceA)).put("eph", Crypto.b64(ephA)))
        val input = BufferedInputStream(s.getInputStream(), 32 * 1024)
        val ack = Wire.readPlain(input)
        if (ack.optString("type") != "hello_ack") throw ProtocolException(ack.optString("code", "refused"))
        if (ack.optString("id") != peer.id) throw ProtocolException("another device")
        val nonceB = Crypto.unb64(ack.getString("nonce"))
        val ephB = Crypto.unb64(ack.getString("eph"))
        val shared = Crypto.ecdh(kp.private, Crypto.ecPublicFromBytes(ephB))
        val keys = Crypto.sessionKeys(peer.psk, meId, peer.id, nonceA, nonceB, ephA, ephB, shared)
        if (!Crypto.same(keys.ackMac, Crypto.unb64(ack.getString("mac")))) throw ProtocolException("bad mac")
        return SecureChannel(input, output, sendKey = keys.pcKey, recvKey = keys.phoneKey)
    }

    /** Calls a paired Android device and keeps the link until it breaks. */
    private fun outLink(peer: Peer, addr: InetSocketAddress) {
        var c: Socket? = null
        try {
            val channel = openSession(peer, addr) { c = it }
            val socket = c ?: return
            if (synchronized(lock) { !peers.containsKey(peer.id) }) {
                // We removed this device while it was away: tell it once, then forget it.
                channel.writeJson(msg("unpair"))
                synchronized(lock) { removed.remove(peer.id) }
                persist()
                return
            }
            channel.writeJson(msg("link").put("name", synchronized(lock) { meName }).put("port", boundPort))
            val ok = channel.readJson()
            when (ok.optString("type")) {
                "link_ok" -> {}
                "unpair" -> {
                    forget(peer)
                    return
                }
                else -> return
            }
            rename(peer, ok.optString("name"))
            setAddr(peer, addr)
            runLink(Link(peer.id, socket, channel, true, addr), peer)
        } finally {
            closeQuietly(c)
        }
    }

    private fun setAddr(peer: Peer, addr: InetSocketAddress?) {
        val text = addrText(addr ?: return)
        if (peer.addr == text) return
        peer.addr = text
        persist()
    }

    /** The other side removed the pairing. */
    private fun forget(peer: Peer) {
        val waiting = synchronized(lock) {
            peers.remove(peer.id)
            removed.remove(peer.id)
            jobs.values.filter { it.pcId == peer.id }
        }
        waiting.forEach { cancel(it.id) }
        refreshDevices()
        persist()
    }

    // ------------------------------------------------------------------ one connection

    private fun handle(c: Socket) {
        c.tcpNoDelay = true
        c.soTimeout = HANDSHAKE_TIMEOUT
        val input = BufferedInputStream(c.getInputStream(), 32 * 1024)
        val output = c.getOutputStream()
        val hello = Wire.readPlain(input)
        val pcId = hello.optString("id")
        if (hello.optInt("harbor") != 1 || hello.optString("type") != "hello" || !Crypto.isId(pcId)) {
            error(output, "bad")
            return
        }
        val pcName = cleanName(hello.optString("name")).ifEmpty { "PC" }
        when (hello.optString("want")) {
            "info" -> {
                // The same question as a probe, asked over TCP (used for testing).
                if (looking) noteNearby(pcId, pcName, kindOf(hello.optString("kind"), "pc"), null)
                answerTo(pcId, hello.optBoolean("pairing"))?.let { Wire.writePlain(output, it) }
            }
            "pair" -> pair(c, input, output, pcId, pcName, hello)
            "session" -> session(c, input, output, pcId, hello)
            else -> error(output, "bad")
        }
    }

    private fun error(output: OutputStream, code: String) {
        runCatching { Wire.writePlain(output, msg("error").put("code", code)) }
    }

    // ------------------------------------------------------------------ pairing

    private fun pair(c: Socket, input: InputStream, output: OutputStream, pcId: String, pcName: String, hello: JSONObject) {
        val ephPc: ByteArray
        val theirs: java.security.PublicKey
        try {
            ephPc = Crypto.unb64(hello.getString("eph"))
            theirs = Crypto.ecPublicFromBytes(ephPc)
        } catch (e: Exception) {
            error(output, "bad")
            return
        }
        val theirKind = kindOf(hello.optString("kind"), "pc")
        val theirAddr = if (theirKind == "pc") null else addrText(InetSocketAddress(c.inetAddress, hello.optInt("port", Wire.PORT)))
        val session = PairSession(c)
        var asked = false
        var crossed: Socket? = null
        val free = synchronized(lock) {
            val q = _state.value.pairing
            val elsewhere = q != null && q.pcId != pcId &&
                (q.step == PairStep.ASK || q.step == PairStep.WAITING || q.step == PairStep.WORKING)
            // Both devices picked each other at the same moment: the smaller id's request counts.
            val mineWins = outPairId == pcId && meId < pcId
            if (pairSession != null || elsewhere || mineWins) {
                false
            } else {
                pairSession = session
                // We asked this very PC ourselves: its call is the answer, not a question.
                asked = asking == pcId
                asking = null
                if (outPairId == pcId) {
                    crossed = outPair
                    outPairId = null
                    outPair = null
                }
                true
            }
        }
        if (!free) {
            error(output, "busy")
            return
        }
        var outcome: PairStep? = null
        try {
            val answer = if (asked) {
                true
            } else {
                setPairing(PairingUi(pcId, pcName, PairStep.ASK, theirKind))
                closeQuietly(crossed)
                runCatching { listener?.onPairRequest(pcName) }
                try {
                    waitForAnswer(session, c, input)
                } finally {
                    runCatching { listener?.onPairRequestGone() }
                }
            }
            when (answer) {
                true -> {
                    setPairing(PairingUi(pcId, pcName, PairStep.WORKING, theirKind))
                    outcome = PairStep.FAILED
                    val mine = Crypto.ecGenerate()
                    val ephPhone = Crypto.ecPublicBytes(mine.public)
                    val name = synchronized(lock) { meName }
                    c.soTimeout = HANDSHAKE_TIMEOUT
                    Wire.writePlain(
                        output,
                        msg("pair_ok").put("id", meId).put("name", name).put("kind", kind).put("eph", Crypto.b64(ephPhone)),
                    )
                    val psk = Crypto.pairSecret(pcId, meId, ephPc, ephPhone, Crypto.ecdh(mine.private, theirs))
                    val done = Wire.readPlain(input)
                    if (done.optString("type") == "pair_done" &&
                        Crypto.same(Crypto.pairMac(psk), Crypto.unb64(done.getString("mac")))
                    ) {
                        addPeer(Peer(pcId, pcName, psk, theirKind, theirAddr))
                        outcome = PairStep.DONE
                    }
                }
                false -> runCatching { Wire.writePlain(output, msg("pair_no")) }
                null -> {}
            }
        } catch (e: Exception) {
            // The other device went away or sent nonsense.
        } finally {
            synchronized(lock) { if (pairSession === session) pairSession = null }
        }
        when (outcome) {
            PairStep.DONE -> pairedNow(pcId)
            PairStep.FAILED -> setPairing(PairingUi(pcId, pcName, PairStep.FAILED, theirKind))
            else -> clearPairing(pcId, null)
        }
    }

    private fun addPeer(peer: Peer) {
        val stale = synchronized(lock) {
            // A PC that lost its settings or was set up again comes back as a new device
            // with the old name. Pairing it replaces the old entry, which would otherwise
            // sit there as "Offline" for good. (Not for phones and tablets: two of the
            // same model have the same name.)
            val old = if (peer.kind != "pc") {
                emptyList()
            } else {
                peers.values.filter { it.id != peer.id && it.kind == "pc" && it.name == peer.name && !links.containsKey(it.id) }
            }
            old.forEach {
                peers.remove(it.id)
                removed[it.id] = it
            }
            peers[peer.id] = peer
            removed.remove(peer.id)
            nearby.remove(peer.id)
            jobs.values.filter { j -> old.any { it.id == j.pcId } }
        }
        stale.forEach { cancel(it.id) }
    }

    /** A pairing was just saved: show it, and get the link going. */
    private fun pairedNow(id: String) {
        val peer = synchronized(lock) { peers[id] } ?: return
        val name = peer.name
        refreshDevices()
        val list = synchronized(lock) { nearbyList() }
        _state.update { it.copy(targetId = id, nearby = list) }
        persist()
        setPairing(PairingUi(id, name, PairStep.DONE, peer.kind))
        runCatching { listener?.onPaired(name) }
        // Give the other side a moment to save its half before it is called.
        sleep(300)
        wake()
        sleep(1000)
        clearPairing(id, PairStep.DONE)
    }

    /** Calls an Android device and asks it to pair; waits for its Accept. */
    private fun runPairing(id: String, near: Near, addr: InetSocketAddress): PairStep {
        val s = Socket()
        try {
            synchronized(lock) {
                if (outPairId != id) return PairStep.FAILED
                outPair = s
            }
            s.connect(addr, CONNECT_TIMEOUT)
            s.tcpNoDelay = true
            // The other device shows its question for a minute.
            s.soTimeout = (pairTimeoutMs + 15_000).toInt()
            val output = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream())
            val kp = Crypto.ecGenerate()
            val ephA = Crypto.ecPublicBytes(kp.public)
            Wire.writePlain(output, hello("pair").put("eph", Crypto.b64(ephA)))
            val m = Wire.readPlain(input)
            when (m.optString("type")) {
                "pair_ok" -> {}
                "pair_no" -> return PairStep.DECLINED
                else -> return PairStep.FAILED
            }
            if (m.optString("id") != id) return PairStep.FAILED
            val ephB = Crypto.unb64(m.getString("eph"))
            val psk = Crypto.pairSecret(meId, id, ephA, ephB, Crypto.ecdh(kp.private, Crypto.ecPublicFromBytes(ephB)))
            Wire.writePlain(output, msg("pair_done").put("mac", Crypto.b64(Crypto.pairMac(psk))))
            val name = cleanName(m.optString("name")).ifEmpty { near.name }
            addPeer(Peer(id, name, psk, kindOf(m.optString("kind"), near.kind), addrText(addr)))
            return PairStep.DONE
        } finally {
            closeQuietly(s)
        }
    }

    /** Our own request ended without a pairing: show why. */
    private fun endPairing(id: String, step: PairStep) = _state.update {
        val q = it.pairing
        if (q != null && q.pcId == id && q.step == PairStep.WAITING) it.copy(pairing = q.copy(step = step)) else it
    }

    /** Waits for Accept (true) or Decline (false). Null when the PC closed or time ran out. */
    private fun waitForAnswer(session: PairSession, c: Socket, input: InputStream): Boolean? {
        val deadline = now() + pairTimeoutMs
        while (now() < deadline) {
            val answer = session.answers.poll(200, TimeUnit.MILLISECONDS)
            if (answer != null) return answer
            // The PC says nothing while we wait, so any read result means it is gone.
            c.soTimeout = 1
            try {
                input.read()
                return null
            } catch (e: SocketTimeoutException) {
                // Still there.
            }
        }
        return null
    }

    private fun setPairing(p: PairingUi) = _state.update { it.copy(pairing = p) }

    private fun clearPairing(pcId: String, step: PairStep?) = _state.update {
        val p = it.pairing
        if (p != null && p.pcId == pcId && (step == null || p.step == step)) it.copy(pairing = null) else it
    }

    // ------------------------------------------------------------------ sessions

    private fun session(c: Socket, input: InputStream, output: OutputStream, pcId: String, hello: JSONObject) {
        val peer: Peer?
        val tomb: Peer?
        synchronized(lock) {
            peer = peers[pcId]
            tomb = removed[pcId]
        }
        val known = peer ?: tomb
        if (known == null) {
            error(output, "unpaired")
            return
        }
        val channel: SecureChannel
        try {
            val nonceA = Crypto.unb64(hello.getString("nonce"))
            val ephA = Crypto.unb64(hello.getString("eph"))
            if (nonceA.size != 32) throw ProtocolException("bad nonce")
            val theirs = Crypto.ecPublicFromBytes(ephA)
            val mine = Crypto.ecGenerate()
            val ephB = Crypto.ecPublicBytes(mine.public)
            val nonceB = Crypto.randomBytes(32)
            val keys = Crypto.sessionKeys(
                known.psk, pcId, meId, nonceA, nonceB, ephA, ephB, Crypto.ecdh(mine.private, theirs),
            )
            Wire.writePlain(
                output,
                msg("hello_ack").put("id", meId).put("nonce", Crypto.b64(nonceB))
                    .put("eph", Crypto.b64(ephB)).put("mac", Crypto.b64(keys.ackMac)),
            )
            channel = SecureChannel(input, output, sendKey = keys.phoneKey, recvKey = keys.pcKey)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            error(output, "bad")
            return
        }
        // Being able to read the first record proves the PC knows the secret.
        val first = channel.readJson()
        if (peer == null) {
            // We removed this PC while it was away: tell it once, then forget it.
            channel.writeJson(msg("unpair"))
            synchronized(lock) { removed.remove(pcId) }
            persist()
            return
        }
        when (first.optString("type")) {
            "link" -> link(c, channel, peer, first)
            "send" -> receive(c, channel, peer, first)
            "pull" -> serve(c, channel, peer, first)
            "unpair" -> forget(peer)
            else -> throw ProtocolException("unknown session")
        }
    }

    // ------------------------------------------------------------------ link

    /** The other device called to set up the link. */
    private fun link(c: Socket, channel: SecureChannel, peer: Peer, first: JSONObject) {
        rename(peer, first.optString("name"))
        channel.writeJson(msg("link_ok").put("name", synchronized(lock) { meName }))
        val direct = peer.kind != "pc"
        val port = first.optInt("port", 0)
        val addr = if (direct && port > 0) InetSocketAddress(c.inetAddress, port) else null
        setAddr(peer, addr)
        runLink(Link(peer.id, c, channel, direct, addr), peer)
    }

    /** Keeps a link, whichever side called, until it breaks. */
    private fun runLink(link: Link, peer: Peer) {
        val c = link.socket
        val channel = link.channel
        val old = synchronized(lock) { links.put(peer.id, link) }
        old?.close()
        c.soTimeout = 0
        runCatching { c.keepAlive = true }
        refreshDevices()
        try {
            val waiting = synchronized(lock) { jobs.values.filter { it.pcId == peer.id && it.items != null && !it.started } }
            waiting.forEach { begin(link, it) }
            while (true) {
                val m = channel.readJson()
                link.heard = System.nanoTime()
                when (m.optString("type")) {
                    "ping" -> channel.writeJson(msg("pong"))
                    "name" -> rename(peer, m.optString("name"))
                    "cancel" -> {
                        // Cancelled on the other device: stop our side and show it as cancelled.
                        val job = synchronized(lock) { jobs[m.optString("transfer")] }
                        if (job != null && job.pcId == peer.id) {
                            job.cancelled = true
                            job.socket?.let { closeQuietly(it) }
                        }
                    }
                    "unpair" -> {
                        forget(peer)
                        return
                    }
                }
            }
        } catch (e: Exception) {
            // Link lost.
        } finally {
            synchronized(lock) { if (links[peer.id] === link) links.remove(peer.id) }
            refreshDevices()
        }
    }

    private fun rename(peer: Peer, raw: String) {
        val name = cleanName(raw)
        if (name.isEmpty()) return
        synchronized(lock) {
            if (peer.name == name) return
            peer.name = name
        }
        refreshDevices()
        persist()
    }

    /** Starts a prepared transfer over a link that is up. */
    private fun begin(link: Link, job: Job) {
        if (link.direct) push(link, job) else offer(link, job)
    }

    /** To another Android device: call it and send. */
    private fun push(link: Link, job: Job) {
        val addr = link.addr ?: return
        val peer: Peer
        val items: List<SourceItem>
        synchronized(lock) {
            if (job.started || job.cancelled) return
            items = job.items ?: return
            peer = peers[link.pcId] ?: return
            job.started = true
        }
        thread(name = "harbor-send", isDaemon = true) {
            var c: Socket? = null
            try {
                val open = {
                    openSession(peer, addr) {
                        c = it
                        job.socket = it
                    }
                }
                val channel = try {
                    open()
                } catch (e: IOException) {
                    closeQuietly(c)
                    if (job.cancelled) throw e
                    // Nothing has been sent yet. If the link no longer answers, the other
                    // device left without a word: the send waits for it, like any send to
                    // a device that is away. If it answers, the first connection just
                    // failed (it can, right after a network change): one more try.
                    if (!alive(link)) {
                        link.close()
                        if (postpone(link, job)) return@thread
                        throw e
                    }
                    open()
                }
                if (job.cancelled) throw IOException("cancelled")
                stream(c ?: throw IOException("no connection"), channel, job, items)
            } catch (e: Exception) {
                trace?.invoke("push", e)
                finish(job, if (wasCancelled(job)) TState.CANCELLED else TState.FAILED)
            } finally {
                closeQuietly(c)
            }
        }
    }

    /**
     * Puts a send that could not start back in line: it goes when the device is linked
     * again. False when it should fail instead.
     */
    private fun postpone(link: Link, job: Job): Boolean {
        val next = synchronized(lock) {
            if (job.cancelled || job.released || !peers.containsKey(job.pcId)) return false
            // A link that comes up while sending over it never works is not worth waiting for.
            if (++job.postponed > MAX_POSTPONED) return false
            job.socket = null
            job.started = false
            links[job.pcId]?.takeIf { it !== link }
        }
        if (job.cancelled) {
            // Cancelled at this very moment: nobody else will end it now.
            finish(job, TState.CANCELLED)
            return true
        }
        if (next != null) begin(next, job) else wake()
        return true
    }

    /** To a PC: say there is something to fetch. */
    private fun offer(link: Link, job: Job) {
        try {
            link.channel.writeJson(msg("offer").put("transfer", job.id))
            probe(link)
        } catch (e: Exception) {
            link.close()
        }
    }

    /** Pings the other device; nothing heard from it within 3 seconds means the link is dead. */
    private fun probe(link: Link) = worker {
        if (!alive(link)) link.close()
    }

    /** Pings over [link] and waits up to 3 seconds for anything to come back. */
    private fun alive(link: Link): Boolean {
        val asked = System.nanoTime()
        return try {
            link.channel.writeJson(msg("ping"))
            while (link.heard - asked < 0) {
                if (System.nanoTime() - asked > 3_000_000_000L) return false
                sleep(50)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ receiving

    private fun receive(c: Socket, channel: SecureChannel, peer: Peer, first: JSONObject) {
        val id = first.optString("transfer").ifEmpty { Crypto.randomId() }
        val job = Job(id, peer.id, null)
        job.socket = c
        synchronized(lock) { jobs[id] = job }
        val declaredFiles = first.optInt("files", 0)
        val t = Transfer(
            id = id, deviceId = peer.id, deviceName = synchronized(lock) { peer.name }, outgoing = false,
            name = Paths.cleanName(first.optString("name").ifEmpty { "Files" }),
            tops = first.optInt("items", declaredFiles).coerceAtLeast(1), files = declaredFiles,
            bytes = first.optLong("bytes", -1), done = 0, state = TState.ACTIVE, time = now(),
        )
        _state.update { s -> s.copy(transfers = (listOf(t) + s.transfers.filter { it.id != id }).take(HISTORY)) }

        val sink = files.newSink()
        val tops = LinkedHashSet<String>()
        var out: OutputStream? = null
        var done = 0L
        var count = 0
        var lastUi = 0L
        c.soTimeout = DATA_TIMEOUT
        try {
            loop@ while (true) {
                if (channel.read() == Wire.TYPE_DATA) {
                    val o = out ?: throw ProtocolException("data without a file")
                    o.write(channel.payload, channel.payloadOffset, channel.payloadLength)
                    done += channel.payloadLength
                    val n = System.nanoTime()
                    if (n - lastUi > PROGRESS_NANOS) {
                        lastUi = n
                        val d = done
                        update(id) { it.copy(done = d) }
                    }
                    continue
                }
                val m = channel.json()
                if (out != null) {
                    out = null
                    sink.finishFile()
                    count++
                }
                when (m.optString("type")) {
                    "file" -> {
                        val path = m.getString("path")
                        out = sink.startFile(path, m.optLong("size", -1), m.optLong("mtime", 0))
                        if (tops.add(path.substringBefore('/'))) {
                            val first1 = Paths.cleanName(tops.first())
                            val size = tops.size
                            val declared = first.has("items")
                            update(id) { it.copy(name = first1, tops = if (declared) it.tops else maxOf(1, size)) }
                        }
                    }
                    "dir" -> {
                        val path = m.getString("path")
                        sink.makeDir(path)
                        tops.add(path.substringBefore('/'))
                    }
                    "done" -> break@loop
                    else -> throw ProtocolException("transfer stopped")
                }
            }
            channel.writeJson(msg("done_ok"))
            val single = if (count == 1) sink.single() else null
            val total = done
            val fileCount = count
            val topCount = maxOf(1, tops.size)
            update(id) { it.copy(done = total, bytes = total, files = fileCount, tops = topCount, open = single?.first, mime = single?.second) }
            finish(job, TState.DONE)
        } catch (e: Exception) {
            trace?.invoke("receive", e)
            runCatching { sink.abort() }
            if (e !is ProtocolException && !job.cancelled && e !is SocketTimeoutException && e !is java.io.EOFException) {
                // A local problem such as a full disk: tell the PC why before closing.
                runCatching { channel.writeJson(msg("error").put("message", "The phone could not save the file")) }
            }
            finish(job, if (wasCancelled(job)) TState.CANCELLED else TState.FAILED)
        }
    }

    // ------------------------------------------------------------------ sending

    private fun serve(c: Socket, channel: SecureChannel, peer: Peer, first: JSONObject) {
        val id = first.optString("transfer")
        val job = synchronized(lock) {
            jobs[id]?.takeIf { it.pcId == peer.id && it.items != null && !it.started && !it.cancelled }
                ?.also { it.started = true }
        }
        val items = job?.items
        if (job == null || items == null) {
            channel.writeJson(msg("error").put("code", "gone"))
            return
        }
        job.socket = c
        stream(c, channel, job, items)
    }

    /** Sends the files of [job] and waits for the receiver's confirmation. */
    private fun stream(c: Socket, channel: SecureChannel, job: Job, items: List<SourceItem>) {
        val id = job.id
        c.soTimeout = DATA_TIMEOUT
        // The 30 s limit above covers waiting for the receiver; [tick] watches the writes.
        val say = { m: JSONObject ->
            job.writing = System.nanoTime()
            channel.writeJson(m)
            job.writing = 0
        }
        try {
            val t = update(id) { it.copy(state = TState.ACTIVE) } ?: throw IOException("gone")
            say(
                msg("send").put("transfer", id).put("items", t.tops).put("files", t.files).put("bytes", t.bytes)
                    .put("name", t.name),
            )
            var done = 0L
            var lastUi = 0L
            val buf = channel.chunk
            for (item in items) {
                if (item.isDir) {
                    say(msg("dir").put("path", item.path))
                    continue
                }
                say(msg("file").put("path", item.path).put("size", item.size).put("mtime", item.mtime))
                item.open().use { input ->
                    while (true) {
                        var filled = 0
                        while (filled < Wire.CHUNK) {
                            val n = input.read(buf, 1 + filled, Wire.CHUNK - filled)
                            if (n < 0) break
                            filled += n
                        }
                        if (filled == 0) break
                        job.writing = System.nanoTime()
                        channel.writeChunk(filled)
                        job.writing = 0
                        done += filled
                        val n = System.nanoTime()
                        if (n - lastUi > PROGRESS_NANOS) {
                            lastUi = n
                            val d = done
                            update(id) { it.copy(done = d) }
                        }
                        if (filled < Wire.CHUNK) break
                    }
                }
            }
            say(msg("done"))
            if (channel.readJson().optString("type") != "done_ok") throw ProtocolException("not confirmed")
            val total = done
            update(id) { it.copy(done = total, bytes = total) }
            finish(job, TState.DONE)
        } catch (e: Exception) {
            trace?.invoke("send", e)
            job.writing = 0
            finish(job, if (wasCancelled(job)) TState.CANCELLED else TState.FAILED)
        }
    }

    // ------------------------------------------------------------------ state helpers

    private fun update(id: String, change: (Transfer) -> Transfer): Transfer? {
        var result: Transfer? = null
        _state.update { s ->
            val i = s.transfers.indexOfFirst { it.id == id }
            if (i < 0) {
                result = null
                s
            } else {
                val list = s.transfers.toMutableList()
                list[i] = change(list[i]).also { result = it }
                s.copy(transfers = list)
            }
        }
        return result
    }

    private fun finish(job: Job, state: TState) {
        val release = synchronized(lock) {
            if (job.released) return
            job.released = true
            jobs.remove(job.id)
            true
        }
        val t = update(job.id) { it.copy(state = state) }
        if (release) runCatching { job.source?.release() }
        persist()
        if (t != null) runCatching { listener?.onFinished(t) }
    }

    private fun refreshDevices() {
        val list = synchronized(lock) { peers.values.map { DeviceUi(it.id, it.name, links.containsKey(it.id), it.kind) } }
        _state.update { s ->
            val keep = list.any { it.id == s.targetId } || (s.targetId == ALL_DEVICES && list.size > 1)
            val target = if (keep) s.targetId else list.firstOrNull()?.id
            s.copy(devices = list, targetId = target)
        }
    }

    // ------------------------------------------------------------------ saving

    private fun load(defaultName: String) {
        var history = emptyList<Transfer>()
        var target: String? = null
        try {
            val text = persistence.read()
            if (text != null) {
                val o = JSONObject(text)
                meId = o.optString("id")
                meName = o.optString("name")
                target = o.optString("target").ifEmpty { null }
                readPeers(o.optJSONArray("devices"), peers)
                readPeers(o.optJSONArray("removed"), removed)
                val h = o.optJSONArray("history")
                if (h != null) history = (0 until h.length()).mapNotNull { i -> runCatching { transferFrom(h.getJSONObject(i)) }.getOrNull() }
            }
        } catch (e: Exception) {
            // Unreadable settings: start fresh rather than crash.
        }
        var fresh = false
        if (!Crypto.isId(meId)) {
            meId = Crypto.randomId()
            fresh = true
        }
        if (meName.isEmpty()) {
            meName = cleanName(defaultName).ifEmpty { "Phone" }
            fresh = true
        }
        _state.value = UiState(
            meName = meName,
            devices = peers.values.map { DeviceUi(it.id, it.name, false, it.kind) },
            targetId = target?.takeIf { peers.containsKey(it) || (it == ALL_DEVICES && peers.size > 1) } ?: peers.keys.firstOrNull(),
            transfers = history,
            loaded = true,
        )
        if (fresh) persist()
    }

    private fun readPeers(a: JSONArray?, into: MutableMap<String, Peer>) {
        if (a == null) return
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val id = o.optString("id")
            val psk = runCatching { Crypto.unb64(o.optString("psk")) }.getOrNull() ?: continue
            if (Crypto.isId(id) && psk.size == 32) {
                into[id] = Peer(
                    id, o.optString("name").ifEmpty { "PC" }, psk, kindOf(o.optString("kind"), "pc"),
                    o.optString("addr").ifEmpty { null },
                )
            }
        }
    }

    private fun persist() {
        val snapshot = _state.value
        val o = JSONObject()
        synchronized(lock) {
            o.put("id", meId).put("name", meName)
            o.put("devices", peersJson(peers.values))
            o.put("removed", peersJson(removed.values))
        }
        o.put("target", snapshot.targetId ?: "")
        val h = JSONArray()
        for (t in snapshot.transfers) if (t.finished) h.put(transferJson(t))
        o.put("history", h)
        val text = o.toString()
        runCatching { saver.execute { runCatching { persistence.write(text) } } }
    }

    private fun peersJson(list: Collection<Peer>) = JSONArray().also { a ->
        for (p in list) {
            a.put(
                JSONObject().put("id", p.id).put("name", p.name).put("psk", Crypto.b64(p.psk)).put("kind", p.kind)
                    .put("addr", p.addr ?: ""),
            )
        }
    }

    private fun transferJson(t: Transfer) = JSONObject()
        .put("id", t.id).put("deviceId", t.deviceId).put("deviceName", t.deviceName).put("outgoing", t.outgoing)
        .put("name", t.name).put("tops", t.tops).put("files", t.files).put("bytes", t.bytes).put("done", t.done)
        .put("state", t.state.name).put("time", t.time).put("open", t.open ?: "").put("mime", t.mime ?: "")

    private fun transferFrom(o: JSONObject) = Transfer(
        id = o.getString("id"), deviceId = o.optString("deviceId"), deviceName = o.optString("deviceName"),
        outgoing = o.optBoolean("outgoing"), name = o.optString("name"), tops = o.optInt("tops", 1),
        files = o.optInt("files"), bytes = o.optLong("bytes", -1), done = o.optLong("done"),
        state = TState.valueOf(o.optString("state", "DONE")), time = o.optLong("time"),
        open = o.optString("open").ifEmpty { null }, mime = o.optString("mime").ifEmpty { null },
    )

    // ------------------------------------------------------------------ small things

    private fun worker(block: () -> Unit) {
        thread(name = "harbor-work", isDaemon = true) { runCatching(block) }
    }

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun now() = System.currentTimeMillis()

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val HISTORY = 50
        private const val MAX_CONNECTIONS = 48
        private const val HANDSHAKE_TIMEOUT = 10_000
        private const val DATA_TIMEOUT = 30_000
        private const val PROGRESS_NANOS = 100_000_000L
        private const val CONNECT_TIMEOUT = 3000
        private const val MAX_POSTPONED = 3
        private const val NEARBY_TTL = 8000L
        private const val BURST_MS = 30_000L
        private const val SLOW_MS = 30_000L
        private val REDIAL_STEPS = longArrayOf(2000, 5000, 10_000, 20_000, 30_000)

        /**
         * The other addresses of the network that [own] with [prefix] bits is on; of a
         * large network only the 254 around [own].
         */
        fun neighbours(own: ByteArray, prefix: Int): List<InetAddress> {
            if (own.size != 4 || prefix !in 1..30) return emptyList()
            val me = java.nio.ByteBuffer.wrap(own).int
            val bits = 32 - maxOf(prefix, 24)
            val net = me and (-1 shl bits)
            val out = ArrayList<InetAddress>()
            for (host in 1 until (1 shl bits) - 1) {
                val ip = net or host
                if (ip != me) out.add(InetAddress.getByAddress(java.nio.ByteBuffer.allocate(4).putInt(ip).array()))
            }
            return out
        }

        fun kindOf(raw: String, fallback: String) = if (raw == "pc" || raw == "phone" || raw == "tablet") raw else fallback

        private fun addrText(a: InetSocketAddress) = (a.address?.hostAddress ?: a.hostString) + ":" + a.port

        private fun parseAddr(text: String?): InetSocketAddress? {
            val i = text?.lastIndexOf(':') ?: return null
            if (i <= 0) return null
            val port = text.substring(i + 1).toIntOrNull() ?: return null
            return runCatching { InetSocketAddress(InetAddress.getByName(text.substring(0, i)), port) }.getOrNull()
        }

        fun cleanName(raw: String): String {
            val sb = StringBuilder()
            for (c in raw) if (c >= ' ' && c != '\u007f') sb.append(c)
            return sb.toString().trim().take(64)
        }

        private fun closeQuietly(c: java.io.Closeable?) {
            try {
                c?.close()
            } catch (e: Exception) {
                // Nothing to do.
            }
        }
    }
}
