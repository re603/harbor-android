package io.github.re603.harbor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import io.github.re603.harbor.engine.PairStep
import java.util.Random
import kotlin.concurrent.thread

/**
 * Debug builds only. Plays a PC on the phone itself so every screen and the whole
 * protocol can be tried without a computer:
 *
 *   adb shell am broadcast -n io.github.re603.harbor/.DebugReceiver --es cmd pair --es name "Office PC"
 *
 * cmd: probe (a PC looking for phones), pair (app must be open; Accept is pressed for you), pairui (you press Accept),
 *      link, unlink, receive (--ei count N --ei kb K --ez slow true --es file NAME --es folder NAME),
 *      forget (the fake PC unpairs).
 * --es kind phone|tablet makes pair, pairui and probe show up as that kind of device instead of a PC.
 * Offers from the phone are pulled automatically while a link is up (--ez slow true to see progress,
 * --ez drop true to break them half way).
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val name = intent.getStringExtra("name") ?: "Office PC"
        val cmd = intent.getStringExtra("cmd") ?: return
        val kind = intent.getStringExtra("kind") ?: "pc"
        val slow = intent.getBooleanExtra("slow", false)
        val drop = intent.getBooleanExtra("drop", false)
        val engine = Harbor.engine(app)
        engine.start()
        thread(name = "harbor-debug") {
            try {
                when (cmd) {
                    "pair", "pairui" -> {
                        val pc = FakePc("127.0.0.1", engine.boundPort, name = name, kind = kind)
                        if (cmd == "pair") thread {
                            repeat(100) {
                                if (engine.state.value.pairing?.step == PairStep.ASK) {
                                    engine.answerPairing(true)
                                    return@thread
                                }
                                Thread.sleep(50)
                            }
                        }
                        val result = pc.pair()
                        Log.i(TAG, "pair: $result")
                        if (result == "ok") {
                            pcs[name] = pc
                            app.getSharedPreferences("debug", Context.MODE_PRIVATE).edit()
                                .putString(name, pc.id + ":" + Base64.encodeToString(pc.psk, Base64.NO_WRAP)).apply()
                        }
                    }
                    "link" -> {
                        val pc = pc(app, name) ?: return@thread
                        links.remove(name)?.close()
                        val link = pc.link()
                        links[name] = link
                        Log.i(TAG, "linked as ${link.phoneName}")
                        thread {
                            while (!link.closed) {
                                val m = link.messages.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                                Log.i(TAG, "link message: $m")
                                if (m.optString("type") == "offer") thread {
                                    pc.throttleMs = if (slow) 150 else 0
                                    pc.dropAfter = if (drop) 12 else 0
                                    val got = runCatching { pc.pull(m.getString("transfer")) }
                                    Log.i(TAG, "pulled: " + got.map { p -> p?.files?.map { it.key + "=" + it.value.size } })
                                }
                            }
                            Log.i(TAG, "link closed")
                        }
                    }
                    "probe" -> repeat(8) {
                        // An unpaired PC that has its "Add device" screen open.
                        FakePc("127.0.0.1", engine.boundPort, id = "0".repeat(31) + "1", name = name, kind = kind).info(pairing = true)
                        Thread.sleep(2000)
                    }
                    // Other devices to look for when there is no shared Wi-Fi (an emulator):
                    // --es to "192.168.0.20:45892,..." ; logs this device's id.
                    "peers" -> {
                        engine.extraTargets = (intent.getStringExtra("to") ?: "").split(',').filter { it.contains(':') }.map {
                            java.net.InetSocketAddress(it.substringBeforeLast(':'), it.substringAfterLast(':').toInt())
                        }
                        Log.i(TAG, "id ${engine.myId} peers ${engine.extraTargets}")
                    }
                    "unlink" -> links.remove(name)?.close()
                    "forget" -> links[name]?.send("unpair")
                    "receive" -> {
                        val pc = pc(app, name) ?: return@thread
                        val count = intent.getIntExtra("count", 1)
                        val kb = intent.getIntExtra("kb", 300)
                        val file = intent.getStringExtra("file") ?: "Holiday photo.jpg"
                        val folder = intent.getStringExtra("folder")
                        val random = Random(1)
                        val items = (1..count).map { i ->
                            val base = if (count == 1) file else file.substringBeforeLast('.') + " $i." + file.substringAfterLast('.')
                            FakePc.Item(if (folder != null) "$folder/$base" else base, ByteArray(kb * 1024).also(random::nextBytes))
                        }
                        pc.throttleMs = if (slow) 150 else 0
                        val ok = pc.send(io.github.re603.harbor.core.Crypto.randomId(), items)
                        Log.i(TAG, "receive: $ok")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "debug command failed", e)
            }
        }
    }

    private fun pc(app: Context, name: String): FakePc? {
        pcs[name]?.let { return it }
        val saved = app.getSharedPreferences("debug", Context.MODE_PRIVATE).getString(name, null) ?: return null
        val pc = FakePc("127.0.0.1", Harbor.engine(app).boundPort, id = saved.substringBefore(':'), name = name)
        pc.psk = Base64.decode(saved.substringAfter(':'), Base64.NO_WRAP)
        pcs[name] = pc
        return pc
    }

    companion object {
        private const val TAG = "HarborDebug"
        private val pcs = HashMap<String, FakePc>()
        private val links = HashMap<String, FakePc.Link>()
    }
}
