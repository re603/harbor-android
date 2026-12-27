package io.github.re603.harbor

import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.re603.harbor.engine.Source

/**
 * Starts outgoing transfers. Its only reason to exist is that the permission to read
 * picked or shared files is handed to it, so the files stay readable after the screen
 * that chose them has closed. It stops itself when nothing is left to send.
 */
class SendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || flags and START_FLAG_REDELIVERY != 0) {
            // The app was restarted in the middle of a transfer: that transfer is gone.
            stopIfIdle()
            return START_NOT_STICKY
        }
        val device = intent.getStringExtra(EXTRA_DEVICE)
        val id = intent.getStringExtra(EXTRA_ID)
        val source = sourceOf(this, intent)
        if (device == null || id == null || source == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        active.add(id)
        HarborService.start(this)
        if (Harbor.engine(this).send(device, source, id) == null) {
            active.remove(id)
            stopIfIdle()
        }
        return START_REDELIVER_INTENT
    }

    private fun stopIfIdle() {
        if (active.isEmpty()) stopSelf()
    }

    companion object {
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_ID = "id"
        private const val EXTRA_TREE = "tree"
        private const val EXTRA_TEXT = "text"

        private val main = Handler(Looper.getMainLooper())
        private val active = HashSet<String>()
        private var instance: SendService? = null

        private fun sourceOf(context: Context, intent: Intent): Source? {
            if (intent.getBooleanExtra(EXTRA_TREE, false)) {
                val tree = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return null
                return TreeSource(context, tree)
            }
            val uris = ArrayList<Uri>()
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add) }
            val text = intent.getStringExtra(EXTRA_TEXT)
            if (uris.isEmpty() && text.isNullOrEmpty()) return null
            return UriSource(context, uris, text)
        }

        /** Sends files (or shared text) to a paired PC. */
        fun send(context: Context, deviceId: String, id: String, uris: List<Uri>, text: String? = null) {
            val intent = Intent(context, SendService::class.java).putExtra(EXTRA_DEVICE, deviceId).putExtra(EXTRA_ID, id)
            if (text != null) intent.putExtra(EXTRA_TEXT, text.take(200_000))
            if (uris.isNotEmpty()) {
                val clip = ClipData.newRawUri(null, uris[0])
                for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                intent.clipData = clip
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            start(context, intent) { UriSource(context.applicationContext, uris, text) }
        }

        /** Sends a whole folder picked with the system folder picker. */
        fun sendFolder(context: Context, deviceId: String, id: String, tree: Uri) {
            val intent = Intent(context, SendService::class.java).putExtra(EXTRA_DEVICE, deviceId).putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_TREE, true)
            intent.clipData = ClipData.newRawUri(null, tree)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            start(context, intent) { TreeSource(context.applicationContext, tree) }
        }

        private fun start(context: Context, intent: Intent, fallback: () -> Source) {
            try {
                context.startService(intent)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.w("Harbor", "startService", e)
                // Could not pass the permission on (or too many files for one message):
                // send straight from here; the files stay readable while the chooser is open.
                HarborService.start(context)
                val device = intent.getStringExtra(EXTRA_DEVICE) ?: return
                val id = intent.getStringExtra(EXTRA_ID) ?: return
                Harbor.engine(context).send(device, fallback(), id)
            }
        }

        /** Called when any transfer ends; lets go of the read permissions when all are done. */
        fun finished(context: Context, id: String) {
            main.post {
                if (active.remove(id) && active.isEmpty()) instance?.stopSelf()
            }
        }
    }
}
