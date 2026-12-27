package io.github.re603.harbor

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import io.github.re603.harbor.engine.Engine
import io.github.re603.harbor.engine.Persistence
import io.github.re603.harbor.engine.Transfer
import java.io.File
import java.io.IOException

/** The one engine of the app process. */
object Harbor {
    @Volatile private var instance: Engine? = null

    fun engine(context: Context): Engine =
        instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

    private fun create(app: Context): Engine {
        val tablet = app.resources.configuration.smallestScreenWidthDp >= 600
        val engine = Engine(
            FilePersistence(File(app.filesDir, "harbor.json")), MediaFiles(app), defaultName(app),
            kind = if (tablet) "tablet" else "phone",
        )
        engine.listener = object : Engine.Listener {
            // The question is on screen when the app is open; otherwise it is a notification.
            override fun onPairRequest(name: String) {
                if (!engine.uiVisible) Notifier.pairRequest(app, name)
            }

            override fun onPairRequestGone() = Notifier.pairRequestGone(app)

            override fun onFinished(transfer: Transfer) {
                Notifier.finished(app, transfer)
                SendService.finished(app, transfer.id)
            }
        }
        if (BuildConfig.DEBUG) engine.trace = { where, e -> android.util.Log.w("Harbor", where, e) }
        return engine
    }

    private fun defaultName(app: Context): String {
        val set = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
        return set?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Phone"
    }
}

/**
 * Settings kept in one private file. A new version is forced onto storage before it
 * replaces the old one, so a phone that dies mid-save keeps a complete file.
 */
private class FilePersistence(file: File) : Persistence {
    private val store = AtomicFile(file)

    override fun read(): String? = try {
        String(store.readFully(), Charsets.UTF_8)
    } catch (e: IOException) {
        null
    }

    override fun write(json: String) {
        val out = store.startWrite()
        try {
            out.write(json.toByteArray(Charsets.UTF_8))
            store.finishWrite(out)
        } catch (e: IOException) {
            store.failWrite(out)
        }
    }
}
