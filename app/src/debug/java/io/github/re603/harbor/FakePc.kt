package io.github.re603.harbor

import io.github.re603.harbor.core.Crypto
import io.github.re603.harbor.core.ProtocolException
import io.github.re603.harbor.core.SecureChannel
import io.github.re603.harbor.core.Wire
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

/**
 * A minimal PC side of the protocol, for tests and debug builds only. It lets the phone
 * side be exercised without a real PC.
 */
class FakePc(
    private val host: String,
    private val port: Int,
    val id: String = Crypto.randomId(),
    var name: String = "Test PC",
    /** "pc", "phone" or "tablet": how the phone shows this device. */
    val kind: String = "pc",
) {
    var psk: ByteArray? = null
    var phoneId: String? = null
    var phoneName: String? = null

    /** Pause per data record, to make transfers slow enough to watch. */
    @Volatile var throttleMs = 0

    /** Drop the connection after this many data records of a pull (0 = never), to see a failure. */
    @Volatile var dropAfter = 0

    private fun connect(timeout: Int = 10_000): Socket {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 3000)
        s.tcpNoDelay = true
        s.soTimeout = timeout
        return s
    }

    private fun hello(want: String) =
        JSONObject().put("harbor", 1).put("type", "hello").put("want", want).put("id", id).put("name", name).put("kind", kind)

    fun info(pairing: Boolean): JSONObject? = connect().use { s ->
        Wire.writePlain(s.getOutputStream(), hello("info").put("pairing", pairing))
        try {
            Wire.readPlain(s.getInputStream())
        } catch (e: java.io.IOException) {
            null
        }
    }

    /**
     * Asks the phone to pair. Returns "ok", "declined", "closed" or an error code.
     * [badMac] makes the PC answer with a wrong confirmation, which the phone must refuse.
     */
    fun pair(badMac: Boolean = false): String = connect(120_000).use { s ->
        val out = s.getOutputStream()
        val input = BufferedInputStream(s.getInputStream())
        val kp = Crypto.ecGenerate()
        val ephPc = Crypto.ecPublicBytes(kp.public)
        Wire.writePlain(out, hello("pair").put("eph", Crypto.b64(ephPc)))
        val m = try {
            Wire.readPlain(input)
        } catch (e: java.io.IOException) {
            return "closed"
        }
        when (m.optString("type")) {
            "error" -> m.optString("code")
            "pair_no" -> "declined"
            "pair_ok" -> {
                val phone = m.getString("id")
                val ephPhone = Crypto.unb64(m.getString("eph"))
                val secret = Crypto.pairSecret(id, phone, ephPc, ephPhone, Crypto.ecdh(kp.private, Crypto.ecPublicFromBytes(ephPhone)))
                val mac = if (badMac) ByteArray(32) else Crypto.pairMac(secret)
                Wire.writePlain(out, JSONObject().put("type", "pair_done").put("mac", Crypto.b64(mac)))
                psk = secret
                phoneId = phone
                phoneName = m.optString("name")
                "ok"
            }
            else -> "bad"
        }
    }

    class Session(val socket: Socket, val channel: SecureChannel) : AutoCloseable {
        override fun close() = socket.close()
    }

    /** Opens an encrypted session. Throws ProtocolException("unpaired") etc. on refusal. */
    fun session(): Session {
        val s = connect()
        try {
            val kp = Crypto.ecGenerate()
            val ephA = Crypto.ecPublicBytes(kp.public)
            val nonceA = Crypto.randomBytes(32)
            Wire.writePlain(
                s.getOutputStream(),
                hello("session").put("nonce", Crypto.b64(nonceA)).put("eph", Crypto.b64(ephA)),
            )
            val input = BufferedInputStream(s.getInputStream(), 32 * 1024)
            val ack = Wire.readPlain(input)
            if (ack.optString("type") == "error") throw ProtocolException(ack.optString("code"))
            val phone = ack.getString("id")
            val nonceB = Crypto.unb64(ack.getString("nonce"))
            val ephB = Crypto.unb64(ack.getString("eph"))
            val shared = Crypto.ecdh(kp.private, Crypto.ecPublicFromBytes(ephB))
            val keys = Crypto.sessionKeys(psk!!, id, phone, nonceA, nonceB, ephA, ephB, shared)
            if (!Crypto.same(keys.ackMac, Crypto.unb64(ack.getString("mac")))) throw ProtocolException("bad mac")
            return Session(s, SecureChannel(input, s.getOutputStream(), sendKey = keys.pcKey, recvKey = keys.phoneKey))
        } catch (e: Exception) {
            s.close()
            throw e
        }
    }

    /** A link whose incoming messages (other than pings) are queued for the test to read. */
    class Link(val session: Session, val phoneName: String) : AutoCloseable {
        val messages = LinkedBlockingQueue<JSONObject>()
        @Volatile var answerPings = true
        @Volatile var closed = false

        init {
            session.socket.soTimeout = 0
            Thread {
                try {
                    while (true) {
                        val m = session.channel.readJson()
                        if (m.optString("type") == "ping") {
                            if (answerPings) session.channel.writeJson(JSONObject().put("type", "pong"))
                        } else {
                            messages.put(m)
                        }
                    }
                } catch (e: Exception) {
                    closed = true
                }
            }.apply { isDaemon = true }.start()
        }

        fun send(type: String) = session.channel.writeJson(JSONObject().put("type", type))

        override fun close() = session.close()
    }

    fun link(): Link {
        val s = session()
        s.channel.writeJson(JSONObject().put("type", "link").put("name", name))
        val ok = s.channel.readJson()
        if (ok.optString("type") != "link_ok") {
            s.close()
            throw ProtocolException(ok.optString("type"))
        }
        return Link(s, ok.optString("name"))
    }

    class Item(val path: String, val data: ByteArray?, val mtime: Long = 0)

    /** Sends items to the phone (data == null means an empty folder). True when confirmed. */
    fun send(transferId: String, items: List<Item>, name: String = items.first().path.substringBefore('/')): Boolean =
        session().use { s ->
            s.socket.soTimeout = 30_000
            val ch = s.channel
            val files = items.filter { it.data != null }
            ch.writeJson(
                JSONObject().put("type", "send").put("transfer", transferId)
                    .put("items", items.map { it.path.substringBefore('/') }.distinct().size).put("files", files.size)
                    .put("bytes", files.sumOf { it.data!!.size.toLong() }).put("name", name),
            )
            for (item in items) {
                if (item.data == null) {
                    ch.writeJson(JSONObject().put("type", "dir").put("path", item.path))
                    continue
                }
                ch.writeJson(
                    JSONObject().put("type", "file").put("path", item.path).put("size", item.data.size)
                        .put("mtime", item.mtime),
                )
                var off = 0
                while (off < item.data.size) {
                    val n = minOf(Wire.CHUNK, item.data.size - off)
                    System.arraycopy(item.data, off, ch.chunk, 1, n)
                    ch.writeChunk(n)
                    if (throttleMs > 0) Thread.sleep(throttleMs.toLong())
                    off += n
                }
            }
            ch.writeJson(JSONObject().put("type", "done"))
            try {
                ch.readJson().optString("type") == "done_ok"
            } catch (e: java.io.IOException) {
                false
            }
        }

    class Pulled(val header: JSONObject, val files: Map<String, ByteArray>, val dirs: List<String>)

    /** Pulls a transfer the phone offered. Null when the phone says it is gone. */
    fun pull(transferId: String): Pulled? = session().use { s ->
        s.socket.soTimeout = 30_000
        val ch = s.channel
        ch.writeJson(JSONObject().put("type", "pull").put("transfer", transferId))
        val header = ch.readJson()
        if (header.optString("type") != "send") return null
        val files = LinkedHashMap<String, ByteArray>()
        val dirs = ArrayList<String>()
        var current: String? = null
        var buf = ByteArrayOutputStream()
        var records = 0
        while (true) {
            if (ch.read() == Wire.TYPE_DATA) {
                buf.write(ch.payload, ch.payloadOffset, ch.payloadLength)
                if (throttleMs > 0) Thread.sleep(throttleMs.toLong())
                if (dropAfter > 0 && ++records >= dropAfter) throw java.io.IOException("dropped on purpose")
                continue
            }
            val m = ch.json()
            if (current != null) {
                files[current] = buf.toByteArray()
                buf = ByteArrayOutputStream()
                current = null
            }
            when (m.optString("type")) {
                "file" -> current = m.getString("path")
                "dir" -> dirs.add(m.getString("path"))
                "done" -> break
                else -> throw ProtocolException("unexpected " + m.optString("type"))
            }
        }
        ch.writeJson(JSONObject().put("type", "done_ok"))
        Pulled(header, files, dirs)
    }
}
