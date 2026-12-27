package io.github.re603.harbor.core

import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ProtocolException(message: String) : IOException(message)

object Wire {
    const val PORT = 45892
    const val MAX_PLAIN = 65536
    const val CHUNK = 256 * 1024
    const val MAX_RECORD = 1024 * 1024 + 1
    const val TYPE_JSON = 1
    const val TYPE_DATA = 2

    /** Plaintext message: [u32 length][UTF-8 JSON]. */
    fun readPlain(input: InputStream): JSONObject {
        val din = DataInputStream(input)
        val len = din.readInt()
        if (len <= 0 || len > MAX_PLAIN) throw ProtocolException("bad length")
        val buf = ByteArray(len)
        din.readFully(buf)
        return parse(buf, 0, len)
    }

    fun writePlain(output: OutputStream, msg: JSONObject) {
        val body = Crypto.utf8(msg.toString())
        if (body.size > MAX_PLAIN) throw ProtocolException("too long")
        val out = ByteArray(4 + body.size)
        putInt(out, 0, body.size)
        body.copyInto(out, 4)
        output.write(out)
        output.flush()
    }

    fun parse(buf: ByteArray, off: Int, len: Int): JSONObject =
        try {
            JSONObject(String(buf, off, len, Charsets.UTF_8))
        } catch (e: Exception) {
            throw ProtocolException("bad message")
        }

    fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }
}

/**
 * The encrypted record layer of a session. Reads happen on one thread; writes may come
 * from several and are serialised.
 */
class SecureChannel(
    private val input: InputStream,
    private val output: OutputStream,
    sendKey: ByteArray,
    recvKey: ByteArray,
) {
    private val sendKey = SecretKeySpec(sendKey, "AES")
    private val recvKey = SecretKeySpec(recvKey, "AES")
    private val enc = Cipher.getInstance("AES/GCM/NoPadding")
    private val dec = Cipher.getInstance("AES/GCM/NoPadding")
    private var sendCounter = 0L
    private var recvCounter = 0L
    private val writeLock = Any()

    private var outBuf = ByteArray(4 + 1 + 4096 + 16)
    private var inCipher = ByteArray(4096)
    private var inPlain = ByteArray(4096)
    private val header = ByteArray(4)

    /**
     * Buffer for outgoing file data. Fill it from index 1 (index 0 is the record type),
     * then call [writeChunk]. Only one thread may use it at a time.
     */
    val chunk = ByteArray(1 + Wire.CHUNK)

    /** Payload of the record returned by the last [read]; valid until the next read. */
    var payload: ByteArray = inPlain
        private set
    var payloadOffset = 1
        private set
    var payloadLength = 0
        private set

    private fun nonce(counter: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
        return n
    }

    fun writeJson(msg: JSONObject) {
        val body = Crypto.utf8(msg.toString())
        val plain = ByteArray(1 + body.size)
        plain[0] = Wire.TYPE_JSON.toByte()
        body.copyInto(plain, 1)
        write(plain, plain.size)
    }

    /** Sends chunk[1 .. 1+len) as file data. */
    fun writeChunk(len: Int) {
        chunk[0] = Wire.TYPE_DATA.toByte()
        write(chunk, 1 + len)
    }

    private fun write(plain: ByteArray, len: Int) {
        if (len > Wire.MAX_RECORD) throw ProtocolException("record too large")
        synchronized(writeLock) {
            val total = 4 + len + 16
            if (outBuf.size < total) outBuf = ByteArray(total)
            enc.init(Cipher.ENCRYPT_MODE, sendKey, GCMParameterSpec(128, nonce(sendCounter++)))
            val n = enc.doFinal(plain, 0, len, outBuf, 4)
            Wire.putInt(outBuf, 0, n)
            output.write(outBuf, 0, 4 + n)
            output.flush()
        }
    }

    /** Reads the next record and returns its type. Throws EOFException on a clean close. */
    fun read(): Int {
        readFully(header, 0, 4)
        val len = ((header[0].toInt() and 0xff) shl 24) or ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        if (len < 17 || len > Wire.MAX_RECORD + 16) throw ProtocolException("bad record")
        if (inCipher.size < len) {
            inCipher = ByteArray(len)
            inPlain = ByteArray(len)
        }
        readFully(inCipher, 0, len)
        dec.init(Cipher.DECRYPT_MODE, recvKey, GCMParameterSpec(128, nonce(recvCounter++)))
        val n = try {
            dec.doFinal(inCipher, 0, len, inPlain, 0)
        } catch (e: java.security.GeneralSecurityException) {
            throw ProtocolException("bad record")
        }
        payload = inPlain
        payloadOffset = 1
        payloadLength = n - 1
        return inPlain[0].toInt() and 0xff
    }

    /** Reads a record that must be a JSON message. */
    fun readJson(): JSONObject {
        if (read() != Wire.TYPE_JSON) throw ProtocolException("expected a message")
        return json()
    }

    fun json(): JSONObject = Wire.parse(payload, payloadOffset, payloadLength)

    private fun readFully(buf: ByteArray, off: Int, len: Int) {
        var got = 0
        while (got < len) {
            val n = input.read(buf, off + got, len - got)
            if (n < 0) throw EOFException()
            got += n
        }
    }
}
