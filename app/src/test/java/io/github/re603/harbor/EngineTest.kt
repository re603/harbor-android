package io.github.re603.harbor

import io.github.re603.harbor.core.Crypto
import io.github.re603.harbor.core.ProtocolException
import io.github.re603.harbor.engine.Engine
import io.github.re603.harbor.engine.FileGateway
import io.github.re603.harbor.engine.PairStep
import io.github.re603.harbor.engine.Paths
import io.github.re603.harbor.engine.Persistence
import io.github.re603.harbor.engine.Sink
import io.github.re603.harbor.engine.Source
import io.github.re603.harbor.engine.SourceItem
import io.github.re603.harbor.engine.TState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Plays the PC against the real engine over local sockets. */
class EngineTest {
    private class MemoryStore : Persistence {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(json: String) {
            text = json
        }
    }

    /** Files kept in memory, with the same naming rules as the real receiver. */
    private class MemoryFiles : FileGateway {
        val saved = LinkedHashMap<String, ByteArray>()
        val dirs = LinkedHashSet<String>()
        var aborted = 0

        private fun exists(top: String) = synchronized(saved) {
            saved.keys.any { it == top || it.startsWith("$top/") } || dirs.any { it == top || it.startsWith("$top/") }
        }

        override fun newSink(): Sink = object : Sink {
            val folders = HashMap<String, String>()
            var path: String? = null
            var buf: ByteArrayOutputStream? = null

            fun resolve(raw: String): String {
                val parts = Paths.clean(raw)
                if (parts.size == 1) return Paths.unique(parts[0], false, ::exists)
                val top = folders.getOrPut(parts[0]) { Paths.unique(parts[0], true, ::exists) }
                return (listOf(top) + parts.drop(1)).joinToString("/")
            }

            override fun startFile(path: String, size: Long, mtime: Long): OutputStream {
                this.path = resolve(path)
                return ByteArrayOutputStream().also { buf = it }
            }

            override fun finishFile() {
                synchronized(saved) { saved[path!!] = buf!!.toByteArray() }
                path = null
            }

            override fun makeDir(path: String) {
                dirs.add(resolve(path))
            }

            override fun abort() {
                if (path != null) aborted++
                path = null
            }
        }
    }

    private class MemorySource(val list: List<Pair<String, ByteArray?>>) : Source {
        var released = false
        override val hint = "${list.size} files"
        override fun items(): List<SourceItem> = list.map { (p, d) ->
            object : SourceItem {
                override val path = p
                override val isDir = d == null
                override val size = d?.size?.toLong() ?: 0
                override val mtime = 1_700_000_000_000L
                override fun open(): InputStream = ByteArrayInputStream(d)
            }
        }

        override fun release() {
            released = true
        }
    }

    private val store = MemoryStore()
    private val files = MemoryFiles()
    private lateinit var engine: Engine
    private lateinit var pc: FakePc

    @Before
    fun setUp() {
        engine = Engine(store, files, "Test Phone", tcpPort = 0, udpPort = 0, pairTimeoutMs = 1500)
        engine.start()
        waitFor { engine.boundPort != 0 && engine.boundUdpPort != 0 }
        pc = FakePc("127.0.0.1", engine.boundPort)
    }

    @After
    fun tearDown() {
        engine.stop()
        others.forEach { it.stop() }
    }

    private fun waitFor(ms: Long = 5000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out")
            Thread.sleep(10)
        }
    }

    private fun pair() {
        engine.uiVisible = true
        var result = ""
        val t = thread { result = pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        engine.answerPairing(true)
        t.join(5000)
        assertEquals("ok", result)
        waitFor { engine.state.value.devices.size == 1 }
    }

    private fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test
    fun aRequestAlsoArrivesWhileTheAppIsClosed() {
        engine.uiVisible = false
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        engine.listener = object : Engine.Listener {
            override fun onPairRequest(name: String) {
                asked.add(name)
            }

            override fun onPairRequestGone() {
                asked.add("gone")
            }
        }
        assertNotNull(pc.info(pairing = true))
        var result = ""
        val t = thread { result = pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        assertEquals(listOf("Test PC"), asked.toList())
        engine.answerPairing(true)
        t.join(5000)
        assertEquals("ok", result)
        assertEquals(listOf("Test PC", "gone"), asked.toList())
    }

    @Test
    fun askingAPcPairsWithoutAQuestionHere() {
        engine.uiVisible = true
        engine.setSeeking(true)
        // An unknown PC that is not adding devices gets no answer, but it is listed.
        assertNull(pc.info(pairing = false))
        waitFor { engine.state.value.nearby.any { it.id == pc.id && it.kind == "pc" && it.name == "Test PC" } }
        engine.pairWith(pc.id)
        assertEquals(PairStep.WAITING, engine.state.value.pairing?.step)
        assertTrue(pc.info(pairing = false)!!.getBoolean("ask"))
        // The PC's user accepted: its call is the answer, no question on this side.
        assertEquals("ok", pc.pair())
        waitFor { engine.state.value.devices.size == 1 }
        assertFalse(pc.info(pairing = false)!!.has("ask"))
        pc.link().close()
    }

    @Test
    fun askingAPcIsGivenUpWhenNobodyAnswers() {
        engine.uiVisible = true
        engine.setSeeking(true)
        pc.info(pairing = false)
        waitFor { engine.state.value.nearby.isNotEmpty() }
        engine.pairWith(pc.id)
        waitFor(8000) { engine.state.value.pairing?.step == PairStep.FAILED }
        assertNull(pc.info(pairing = false))
        engine.cancelPairing()
        assertNull(engine.state.value.pairing)
    }

    // ------------------------------------------------------------ two Android devices

    private class Device(val engine: Engine, val files: MemoryFiles, val store: MemoryStore)

    private val small = "11111111111111111111111111111111"
    private val large = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
    private val others = ArrayList<Engine>()

    private fun device(id: String, name: String, kind: String, store: MemoryStore = MemoryStore(), files: MemoryFiles = MemoryFiles()): Device {
        if (store.text == null) store.text = JSONObject().put("id", id).put("name", name).toString()
        val e = Engine(store, files, name, tcpPort = 0, udpPort = 0, pairTimeoutMs = 1500, kind = kind)
        others.add(e)
        e.start()
        waitFor { e.boundPort != 0 && e.boundUdpPort != 0 }
        e.uiVisible = true
        return Device(e, files, store)
    }

    /** Lets two engines hear each other, as two devices on one Wi-Fi would. */
    private fun sameNetwork(a: Engine, b: Engine) {
        a.extraTargets = listOf(java.net.InetSocketAddress("127.0.0.1", b.boundUdpPort))
        b.extraTargets = listOf(java.net.InetSocketAddress("127.0.0.1", a.boundUdpPort))
    }

    /** [a] picks [b] on its "Add device" screen, [b] accepts. */
    private fun pairDevices(a: Device, b: Device) {
        sameNetwork(a.engine, b.engine)
        a.engine.setSeeking(true)
        waitFor { a.engine.state.value.nearby.any { it.id == b.engine.myId } }
        a.engine.pairWith(b.engine.myId)
        waitFor { b.engine.state.value.pairing?.step == PairStep.ASK }
        assertEquals(PairStep.WAITING, a.engine.state.value.pairing?.step)
        b.engine.answerPairing(true)
        waitFor { a.engine.state.value.devices.any { it.id == b.engine.myId && it.online } }
        waitFor { b.engine.state.value.devices.any { it.id == a.engine.myId && it.online } }
        a.engine.setSeeking(false)
        waitFor { a.store.text?.contains(b.engine.myId) == true && b.store.text?.contains(a.engine.myId) == true }
    }

    private fun received(d: Device, name: String) =
        d.engine.state.value.transfers.any { !it.outgoing && it.name == name && it.state == TState.DONE }

    private fun pairAndSendBothWays(firstId: String, secondId: String) {
        val a = device(firstId, "Phone A", "phone")
        val b = device(secondId, "Tab B", "tablet")
        pairDevices(a, b)
        assertEquals("tablet", a.engine.state.value.devices[0].kind)
        assertEquals("phone", b.engine.state.value.devices[0].kind)
        assertEquals("Tab B", a.engine.state.value.devices[0].name)

        val one = bytes(700_000, 3)
        a.engine.send(b.engine.myId, MemorySource(listOf("Trip/a.jpg" to one, "Trip/empty" to null)))
        waitFor { received(b, "Trip") }
        waitFor { a.engine.state.value.transfers.first().state == TState.DONE }
        assertArrayEquals(one, b.files.saved["Trip/a.jpg"])
        assertTrue("Trip/empty" in b.files.dirs)

        val two = bytes(5, 4)
        b.engine.send(a.engine.myId, MemorySource(listOf("note.txt" to two)))
        waitFor { received(a, "note.txt") }
        waitFor { b.engine.state.value.transfers.first().state == TState.DONE }
        assertArrayEquals(two, a.files.saved["note.txt"])

        // Removing the pairing on one device removes it on the other.
        b.engine.removeDevice(a.engine.myId)
        waitFor { a.engine.state.value.devices.isEmpty() }
    }

    @Test
    fun twoDevicesPairAndSendBothWays() = pairAndSendBothWays(small, large)

    @Test
    fun twoDevicesPairAndSendBothWaysStartedByTheOther() = pairAndSendBothWays(large, small)

    private fun foundAgainAfterARestart(firstId: String, secondId: String) {
        val a = device(firstId, "Phone A", "phone")
        val b = device(secondId, "Tab B", "tablet")
        pairDevices(a, b)
        b.engine.stop()
        waitFor { !a.engine.state.value.devices[0].online }
        a.engine.send(b.engine.myId, MemorySource(listOf("late.txt" to bytes(9, 5))))
        // The tablet comes back on another port: the two must find each other again.
        val b2 = device(secondId, "Tab B", "tablet", b.store, b.files)
        sameNetwork(a.engine, b2.engine)
        a.engine.checkLinks()
        b2.engine.checkLinks()
        waitFor(10_000) { received(b2, "late.txt") }
        assertTrue(a.engine.state.value.devices[0].online)
    }

    @Test
    fun aWaitingSendGoesWhenTheOtherDeviceIsFoundAgain() = foundAgainAfterARestart(small, large)

    @Test
    fun aWaitingSendGoesWhenTheOtherDeviceFindsUsAgain() = foundAgainAfterARestart(large, small)

    private fun removedWhileAway(firstId: String, secondId: String) {
        val a = device(firstId, "Phone A", "phone")
        val b = device(secondId, "Tab B", "tablet")
        pairDevices(a, b)
        b.engine.stop()
        waitFor { !a.engine.state.value.devices[0].online }
        a.engine.removeDevice(b.engine.myId)
        assertTrue(a.engine.state.value.devices.isEmpty())
        assertTrue(b.store.text!!.contains(a.engine.myId))
        val b2 = device(secondId, "Tab B", "tablet", b.store, b.files)
        sameNetwork(a.engine, b2.engine)
        a.engine.checkLinks()
        b2.engine.checkLinks()
        waitFor(10_000) { b2.engine.state.value.devices.isEmpty() }
    }

    @Test
    fun aRemovalWhileAwayIsDeliveredByTheCaller() = removedWhileAway(small, large)

    @Test
    fun aRemovalWhileAwayIsDeliveredToTheCaller() = removedWhileAway(large, small)

    @Test
    fun pickingEachOtherAtTheSameMomentStillPairsOnce() {
        val a = device(small, "Phone A", "phone")
        val b = device(large, "Tab B", "tablet")
        sameNetwork(a.engine, b.engine)
        a.engine.setSeeking(true)
        b.engine.setSeeking(true)
        waitFor { a.engine.state.value.nearby.isNotEmpty() && b.engine.state.value.nearby.isNotEmpty() }
        a.engine.pairWith(b.engine.myId)
        b.engine.pairWith(a.engine.myId)
        // The smaller id's request is the one that counts: the other device gets the question.
        waitFor { b.engine.state.value.pairing?.step == PairStep.ASK }
        assertEquals(PairStep.WAITING, a.engine.state.value.pairing?.step)
        b.engine.answerPairing(true)
        waitFor { a.engine.state.value.devices.any { it.online } && b.engine.state.value.devices.any { it.online } }
    }

    @Test
    fun aDeclinedRequestSaysSo() {
        val a = device(small, "Phone A", "phone")
        val b = device(large, "Tab B", "tablet")
        sameNetwork(a.engine, b.engine)
        a.engine.setSeeking(true)
        waitFor { a.engine.state.value.nearby.isNotEmpty() }
        a.engine.pairWith(b.engine.myId)
        waitFor { b.engine.state.value.pairing?.step == PairStep.ASK }
        b.engine.answerPairing(false)
        waitFor { a.engine.state.value.pairing?.step == PairStep.DECLINED }
        assertTrue(a.engine.state.value.devices.isEmpty() && b.engine.state.value.devices.isEmpty())
    }

    @Test
    fun acceptPairs() {
        engine.uiVisible = true
        var result = ""
        val t = thread { result = pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        assertEquals("Test PC", engine.state.value.pairing?.pcName)
        assertTrue(engine.state.value.devices.isEmpty())
        engine.answerPairing(true)
        t.join(5000)
        assertEquals("ok", result)
        waitFor { engine.state.value.devices.size == 1 }
        waitFor { engine.state.value.pairing?.step == PairStep.DONE }
        assertEquals(engine.myId, pc.phoneId)
        assertEquals("Test Phone", pc.phoneName)
        waitFor { engine.state.value.pairing == null }
        waitFor { store.text?.contains(pc.id) == true }
        pc.link().close()
    }

    @Test
    fun pairingAgainReplacesTheOldEntryOfThatPc() {
        pair()
        val old = pc.id
        // The same PC after it lost its settings: a new identity, the old name.
        pc = FakePc("127.0.0.1", engine.boundPort)
        pair()
        waitFor { engine.state.value.devices.map { it.id } == listOf(pc.id) }
        assertTrue(old != pc.id)

        // A PC with another name is simply a second device.
        val first = pc
        pc = FakePc("127.0.0.1", engine.boundPort, name = "Other PC")
        engine.uiVisible = true
        val t = thread { pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        engine.answerPairing(true)
        t.join(5000)
        waitFor { engine.state.value.devices.size == 2 }
        assertTrue(engine.state.value.devices.any { it.id == first.id })
    }

    @Test
    fun declineDoesNotPair() {
        engine.uiVisible = true
        var result = ""
        val t = thread { result = pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        engine.answerPairing(false)
        t.join(5000)
        assertEquals("declined", result)
        waitFor { engine.state.value.pairing == null }
        assertTrue(engine.state.value.devices.isEmpty())
    }

    @Test
    fun questionGoesAwayWhenNobodyAnswers() {
        engine.uiVisible = true
        var result = ""
        val t = thread { result = pc.pair() }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        t.join(5000)
        assertEquals("closed", result)
        waitFor { engine.state.value.pairing == null }
        assertTrue(engine.state.value.devices.isEmpty())
    }

    @Test
    fun wrongConfirmationIsNotSaved() {
        engine.uiVisible = true
        val t = thread { pc.pair(badMac = true) }
        waitFor { engine.state.value.pairing?.step == PairStep.ASK }
        engine.answerPairing(true)
        t.join(5000)
        waitFor { engine.state.value.pairing?.step == PairStep.FAILED }
        assertTrue(engine.state.value.devices.isEmpty())
        engine.answerPairing(false)
        assertNull(engine.state.value.pairing)
        val e = runCatching { pc.session() }.exceptionOrNull()
        assertTrue(e is ProtocolException && e.message == "unpaired")
    }

    @Test
    fun badPairingKeyIsRefused() {
        engine.uiVisible = true
        val s = java.net.Socket("127.0.0.1", engine.boundPort)
        s.soTimeout = 3000
        io.github.re603.harbor.core.Wire.writePlain(
            s.getOutputStream(),
            JSONObject().put("harbor", 1).put("type", "hello").put("want", "pair").put("id", pc.id).put("name", "X")
                .put("eph", Crypto.b64(ByteArray(65).also { it[0] = 4 })),
        )
        assertEquals("bad", io.github.re603.harbor.core.Wire.readPlain(s.getInputStream()).getString("code"))
        s.close()
        assertNull(engine.state.value.pairing)
    }

    @Test
    fun pcCancelClosesTheQuestion() {
        engine.uiVisible = true
        val s = java.net.Socket("127.0.0.1", engine.boundPort)
        io.github.re603.harbor.core.Wire.writePlain(
            s.getOutputStream(),
            JSONObject().put("harbor", 1).put("type", "hello").put("want", "pair").put("id", pc.id).put("name", "X")
                .put("eph", Crypto.b64(Crypto.ecPublicBytes(Crypto.ecGenerate().public))),
        )
        waitFor { engine.state.value.pairing != null }
        s.close()
        waitFor { engine.state.value.pairing == null }
    }

    @Test
    fun unknownPcIsRefused() {
        pc.psk = ByteArray(32)
        val e = runCatching { pc.session() }.exceptionOrNull()
        assertTrue(e is ProtocolException && e.message == "unpaired")
    }

    @Test
    fun wrongSecretIsRefused() {
        pair()
        pc.psk = ByteArray(32)
        val e = runCatching { pc.session() }.exceptionOrNull()
        assertTrue(e is ProtocolException && e.message == "bad mac")
    }

    @Test
    fun discoveryOverUdpAndTcp() {
        val probe = JSONObject().put("harbor", 1).put("type", "probe").put("id", pc.id).put("name", "Test PC")
        fun ask(pairing: Boolean): JSONObject? = DatagramSocket().use { s ->
            s.soTimeout = 500
            val body = probe.put("pairing", pairing).toString().toByteArray()
            s.send(DatagramPacket(body, body.size, InetAddress.getByName("127.0.0.1"), engine.boundUdpPort))
            val buf = ByteArray(2048)
            val p = DatagramPacket(buf, buf.size)
            try {
                s.receive(p)
                JSONObject(String(p.data, 0, p.length))
            } catch (e: java.net.SocketTimeoutException) {
                null
            }
        }
        // An unknown PC only gets an answer while it is adding devices; the app need not be open.
        engine.uiVisible = false
        assertNull(ask(false))
        val here = ask(true)!!
        assertEquals("here", here.getString("type"))
        assertEquals(engine.myId, here.getString("id"))
        assertEquals(engine.boundPort, here.getInt("port"))
        assertFalse(here.getBoolean("paired"))
        assertEquals("phone", here.getString("kind"))
        assertTrue(engine.state.value.nearby.isEmpty())
        pair()
        engine.uiVisible = false
        assertTrue(ask(false)!!.getBoolean("paired"))
        assertTrue(pc.info(false)!!.getBoolean("paired"))
    }

    @Test
    fun linkShowsConnectedAndAnswersPings() {
        pair()
        assertFalse(engine.state.value.devices[0].online)
        pc.name = "Renamed PC"
        val link = pc.link()
        assertEquals("Test Phone", link.phoneName)
        waitFor { engine.state.value.devices[0].online }
        assertEquals("Renamed PC", engine.state.value.devices[0].name)
        link.send("ping")
        assertEquals("pong", link.messages.poll(3, TimeUnit.SECONDS)?.optString("type"))
        engine.setName("New Phone Name")
        val m = link.messages.poll(3, TimeUnit.SECONDS)!!
        assertEquals("name", m.getString("type"))
        assertEquals("New Phone Name", m.getString("name"))
        link.close()
        waitFor { !engine.state.value.devices[0].online }
    }

    @Test
    fun deadLinkIsNoticed() {
        pair()
        val link = pc.link()
        waitFor { engine.state.value.devices[0].online }
        link.answerPings = false
        engine.checkLinks()
        waitFor(6000) { !engine.state.value.devices[0].online }
    }

    @Test
    fun receiveFilesAndFolders() {
        pair()
        val big = bytes(700_000, 1)
        val small = bytes(10, 2)
        assertTrue(pc.send("t1", listOf(FakePc.Item("photo.jpg", big))))
        assertTrue(
            pc.send(
                "t2",
                listOf(
                    FakePc.Item("Trip/a.txt", small),
                    FakePc.Item("Trip/day 1/b.bin", big),
                    FakePc.Item("Trip/empty", null),
                    FakePc.Item("Trip/zero", ByteArray(0)),
                ),
            ),
        )
        // Same names again: the receiver must not overwrite.
        assertTrue(pc.send("t3", listOf(FakePc.Item("photo.jpg", small), FakePc.Item("Trip/a.txt", small))))
        assertArrayEquals(big, files.saved["photo.jpg"])
        assertArrayEquals(small, files.saved["photo (1).jpg"])
        assertArrayEquals(small, files.saved["Trip/a.txt"])
        assertArrayEquals(big, files.saved["Trip/day 1/b.bin"])
        assertEquals(0, files.saved["Trip/zero"]!!.size)
        assertTrue("Trip/empty" in files.dirs)
        assertArrayEquals(small, files.saved["Trip (1)/a.txt"])
        waitFor { engine.state.value.transfers.count { it.state == TState.DONE } == 3 }
        val t2 = engine.state.value.transfers.first { it.id == "t2" }
        assertEquals("Trip", t2.name)
        assertEquals(1, t2.tops)
        assertEquals(3, t2.files)
        assertFalse(t2.outgoing)
        assertEquals(700_010L, t2.bytes)
        val t3 = engine.state.value.transfers.first { it.id == "t3" }
        assertEquals(2, t3.tops)
    }

    @Test
    fun badPathsAreRefused() {
        pair()
        assertFalse(pc.send("t1", listOf(FakePc.Item("../evil.txt", bytes(5, 1)))))
        assertFalse(pc.send("t2", listOf(FakePc.Item("/abs.txt", bytes(5, 1)))))
        assertFalse(pc.send("t3", listOf(FakePc.Item("C:/x.txt", bytes(5, 1)))))
        assertTrue(files.saved.isEmpty())
        waitFor { engine.state.value.transfers.count { it.state == TState.FAILED } == 3 }
    }

    @Test
    fun brokenTransferDeletesTheUnfinishedFile() {
        pair()
        val s = pc.session()
        s.channel.writeJson(JSONObject().put("type", "send").put("transfer", "x").put("files", 2).put("bytes", 100).put("name", "a"))
        s.channel.writeJson(JSONObject().put("type", "file").put("path", "a").put("size", 5))
        System.arraycopy(bytes(5, 1), 0, s.channel.chunk, 1, 5)
        s.channel.writeChunk(5)
        s.channel.writeJson(JSONObject().put("type", "file").put("path", "b").put("size", 95))
        s.channel.writeChunk(5)
        waitFor { engine.state.value.transfers.firstOrNull()?.state == TState.ACTIVE }
        s.close()
        waitFor { engine.state.value.transfers.first().state == TState.FAILED }
        assertEquals(setOf("a"), files.saved.keys)
        assertEquals(1, files.aborted)
    }

    @Test
    fun sendWaitsForTheLinkThenIsPulled() {
        pair()
        val big = bytes(600_000, 7)
        val source = MemorySource(listOf("Docs/a.pdf" to big, "Docs/sub/empty" to null, "note.txt" to bytes(3, 8)))
        val id = engine.send(pc.id, source)!!
        waitFor { engine.state.value.transfers.first().files == 2 }
        assertEquals(TState.WAITING, engine.state.value.transfers.first().state)
        val link = pc.link()
        val offer = link.messages.poll(3, TimeUnit.SECONDS)!!
        assertEquals("offer", offer.getString("type"))
        assertEquals(id, offer.getString("transfer"))
        val pulled = pc.pull(id)!!
        assertEquals(2, pulled.header.getInt("files"))
        assertEquals(600_003L, pulled.header.getLong("bytes"))
        assertEquals("Docs", pulled.header.getString("name"))
        assertEquals(2, pulled.header.getInt("items"))
        assertArrayEquals(big, pulled.files["Docs/a.pdf"])
        assertEquals(3, pulled.files["note.txt"]!!.size)
        assertEquals(listOf("Docs/sub/empty"), pulled.dirs)
        waitFor { engine.state.value.transfers.first().state == TState.DONE }
        assertTrue(source.released)
        assertEquals(2, engine.state.value.transfers.first().tops)
        // A second pull of the same transfer is refused.
        assertNull(pc.pull(id))
        link.close()
    }

    @Test
    fun sendWhileLinkedOffersAtOnceAndCanBeCancelled() {
        pair()
        val link = pc.link()
        waitFor { engine.state.value.devices[0].online }
        val id = engine.send(pc.id, MemorySource(listOf("a.txt" to bytes(4, 1))))!!
        assertEquals(id, link.messages.poll(3, TimeUnit.SECONDS)!!.getString("transfer"))
        engine.cancel(id)
        waitFor { engine.state.value.transfers.first().state == TState.CANCELLED }
        assertNull(pc.pull(id))
        link.close()
    }

    @Test
    fun removingAPcTellsItNowOrLater() {
        pair()
        val link = pc.link()
        waitFor { engine.state.value.devices[0].online }
        engine.removeDevice(pc.id)
        assertEquals("unpair", link.messages.poll(3, TimeUnit.SECONDS)?.optString("type"))
        assertTrue(engine.state.value.devices.isEmpty())
        val e = runCatching { pc.session() }.exceptionOrNull()
        assertTrue(e is ProtocolException && e.message == "unpaired")

        // Removed while the PC is away: the PC hears about it on its next visit, once.
        pair()
        assertNotNull(pc.psk)
        engine.removeDevice(pc.id)
        val s = pc.session()
        s.channel.writeJson(JSONObject().put("type", "link").put("name", "Test PC"))
        assertEquals("unpair", s.channel.readJson().getString("type"))
        s.close()
        waitFor { runCatching { pc.session() }.exceptionOrNull()?.message == "unpaired" }
    }

    @Test
    fun pcUnpairRemovesThePairing() {
        pair()
        val link = pc.link()
        waitFor { engine.state.value.devices[0].online }
        link.send("unpair")
        waitFor { engine.state.value.devices.isEmpty() }
        waitFor { store.text?.contains(pc.id) == false }
    }

    @Test
    fun settingsSurviveARestart() {
        pair()
        assertTrue(pc.send("t1", listOf(FakePc.Item("a.txt", bytes(4, 1)))))
        waitFor { store.text?.contains("\"t1\"") == true }
        val again = Engine(store, files, "Other name", tcpPort = 0, udpPort = 0)
        assertEquals(engine.myId, again.myId)
        assertEquals("Test Phone", again.state.value.meName)
        assertEquals(1, again.state.value.devices.size)
        assertEquals(1, again.state.value.transfers.size)
        assertEquals(TState.DONE, again.state.value.transfers[0].state)
    }

    @Test
    fun tamperedRecordsAreRejected() {
        pair()
        val s = pc.session()
        // Raw garbage instead of a proper record.
        val out = s.socket.getOutputStream()
        out.write(byteArrayOf(0, 0, 0, 20) + ByteArray(20))
        out.flush()
        s.socket.soTimeout = 3000
        val closed = runCatching { s.channel.readJson() }.isFailure
        assertTrue(closed)
        assertTrue(engine.state.value.transfers.isEmpty())
    }

    @Test
    fun everyAddressOfTheNetworkIsTriedExceptOurOwn() {
        fun ip(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        val home = Engine.neighbours(ip(192, 168, 1, 4), 24).map { it.hostAddress }
        assertEquals(253, home.size)
        assertEquals("192.168.1.1", home.first())
        assertEquals("192.168.1.254", home.last())
        assertFalse("192.168.1.4" in home)
        // Of a large network only the part around us.
        val large = Engine.neighbours(ip(10, 20, 30, 40), 16).map { it.hostAddress }
        assertEquals(253, large.size)
        assertTrue(large.all { it!!.startsWith("10.20.30.") })
        // A small one is covered whole.
        assertEquals(listOf("192.168.43.1"), Engine.neighbours(ip(192, 168, 43, 2), 30).map { it.hostAddress })
        assertTrue(Engine.neighbours(ip(10, 0, 0, 1), 32).isEmpty())
    }

    @Test
    fun allDevicesMeansEveryPairedDevice() {
        val a = io.github.re603.harbor.engine.DeviceUi("a", "A", true, "pc")
        val b = io.github.re603.harbor.engine.DeviceUi("b", "B", false, "tablet")
        val all = io.github.re603.harbor.engine.ALL_DEVICES
        assertEquals(listOf(a, b), io.github.re603.harbor.engine.UiState(devices = listOf(a, b), targetId = all).targets)
        assertEquals(listOf(b), io.github.re603.harbor.engine.UiState(devices = listOf(a, b), targetId = "b").targets)
        // With one device left there is nothing to choose.
        assertEquals(listOf(a), io.github.re603.harbor.engine.UiState(devices = listOf(a), targetId = all).targets)
    }
}
