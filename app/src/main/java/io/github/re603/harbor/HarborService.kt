package io.github.re603.harbor

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import io.github.re603.harbor.engine.DeviceUi
import io.github.re603.harbor.engine.TState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps Harbor reachable in the background. */
class HarborService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** While the screen is on, other devices can find this one, and links are looked after. */
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = intent.action == Intent.ACTION_SCREEN_ON
            Discovery.setScreen(context, on)
            if (on) Harbor.engine(context).checkLinks()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        Notifier.channels(this)
        goForeground()
        val engine = Harbor.engine(this)
        engine.start()

        scope.launch {
            engine.state.map { s -> s.transfers.filter { it.state == TState.ACTIVE } }
                .distinctUntilChanged()
                .collect { Notifier.progress(this@HarborService, it) }
        }
        scope.launch {
            engine.state.map { it.devices.map { d -> d.id to d.name } }
                .distinctUntilChanged()
                .collect { Shortcuts.publish(this@HarborService, engine.state.value.devices) }
        }

        // When the network changes, old connections are usually dead without saying so:
        // check them (so "Connected" is never a lie) and listen for the PC looking for us.
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = changed()

            private fun changed() {
                Discovery.boost(this@HarborService)
                engine.checkLinks()
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screen, filter)
            Discovery.setScreen(this, getSystemService(PowerManager::class.java).isInteractive)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() call must be answered, also when already running.
        goForeground()
        return START_STICKY
    }

    private fun goForeground() {
        try {
            startForeground(Notifier.ID_READY, Notifier.ready(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            // Not allowed right now (started from the background): keep going while the app is open.
        }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        runCatching { unregisterReceiver(screen) }
        Discovery.setScreen(this, false)
        super.onDestroy()
    }

    companion object {
        @Volatile private var running = false

        fun start(context: Context) {
            if (running) {
                // Shows the notification again if it could not be shown before
                // (notifications were only just allowed).
                runCatching {
                    context.getSystemService(android.app.NotificationManager::class.java)
                        .notify(Notifier.ID_READY, Notifier.ready(context))
                }
                return
            }
            try {
                context.startForegroundService(Intent(context, HarborService::class.java))
            } catch (e: Exception) {
                // The system refused a background start; the service starts when the app opens.
            }
        }
    }
}

/** Starts Harbor after a reboot or an update, so the device can be found and can receive. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        HarborService.start(context)
    }
}

/** The Accept and Decline buttons of the pairing notification. */
class PairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACCEPT -> Harbor.engine(context).answerPairing(true)
            DECLINE -> Harbor.engine(context).answerPairing(false)
        }
        Notifier.pairRequestGone(context)
    }

    companion object {
        const val ACCEPT = "io.github.re603.harbor.PAIR_ACCEPT"
        const val DECLINE = "io.github.re603.harbor.PAIR_DECLINE"
    }
}

/**
 * Lets the device hear the "is anyone there?" broadcasts of other devices. Held while the
 * screen is on and for a short while after the network changes; not while the device
 * sleeps, to spare the battery.
 */
object Discovery {
    private var lock: WifiManager.MulticastLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var visible = false
    private var screenOn = false
    private var until = 0L

    fun setScreen(context: Context, on: Boolean) {
        val app = context.applicationContext
        handler.post {
            screenOn = on
            apply(app)
        }
    }

    fun setVisible(context: Context, value: Boolean) {
        val app = context.applicationContext
        handler.post {
            visible = value
            apply(app)
        }
    }

    fun boost(context: Context, ms: Long = 15_000) {
        val app = context.applicationContext
        handler.post {
            until = maxOf(until, SystemClock.elapsedRealtime() + ms)
            apply(app)
            handler.postDelayed({ apply(app) }, ms + 200)
        }
    }

    private fun apply(app: Context) {
        val want = visible || screenOn || SystemClock.elapsedRealtime() < until
        try {
            val l = lock ?: app.getSystemService(WifiManager::class.java).createMulticastLock("harbor").also {
                it.setReferenceCounted(false)
                lock = it
            }
            if (want && !l.isHeld) l.acquire() else if (!want && l.isHeld) l.release()
        } catch (e: Exception) {
            // No Wi-Fi service: nothing to hold.
        }
    }
}

/** One share-sheet shortcut per paired device, so sharing to it takes a single tap. */
object Shortcuts {
    const val CATEGORY = "io.github.re603.harbor.category.SHARE"

    fun publish(context: Context, devices: List<DeviceUi>) {
        runCatching {
            val manager = context.getSystemService(ShortcutManager::class.java)
            val max = manager.maxShortcutCountPerActivity.coerceAtMost(4)
            manager.dynamicShortcuts = devices.take(max).map { d ->
                ShortcutInfo.Builder(context, d.id)
                    .setShortLabel(d.name)
                    .setLongLabel(d.name)
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_pc))
                    .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                    .setCategories(setOf(CATEGORY))
                    .setLongLived(true)
                    .build()
            }
        }
    }
}
