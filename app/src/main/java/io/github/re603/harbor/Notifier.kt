package io.github.re603.harbor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import io.github.re603.harbor.engine.TState
import io.github.re603.harbor.engine.Transfer

object Notifier {
    private const val CH_READY = "ready"
    private const val CH_PROGRESS = "transfers"
    private const val CH_RECEIVED = "received"
    private const val CH_PAIR = "pairing"
    private const val ID_PAIR = 3
    const val ID_READY = 1
    private const val ID_PROGRESS = 2

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    fun channels(context: Context) {
        val ready = NotificationChannel(CH_READY, "Running in the background", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while Harbor is ready to receive files"
            setShowBadge(false)
        }
        val progress = NotificationChannel(CH_PROGRESS, "Transfers in progress", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        val received = NotificationChannel(CH_RECEIVED, "Received files", NotificationManager.IMPORTANCE_DEFAULT)
        val pair = NotificationChannel(CH_PAIR, "Pairing requests", NotificationManager.IMPORTANCE_HIGH)
        manager(context).createNotificationChannels(listOf(ready, progress, received, pair))
    }

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun ready(context: Context): Notification {
        val b = Notification.Builder(context, CH_READY)
            .setSmallIcon(R.drawable.ic_stat_harbor)
            .setContentTitle("Ready to receive")
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setShowWhen(false)
            .setLocalOnly(true)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    /** Shows one progress notification for the running transfers, or removes it. */
    fun progress(context: Context, active: List<Transfer>) {
        if (active.isEmpty()) {
            manager(context).cancel(ID_PROGRESS)
            return
        }
        val t = active.first()
        val title = if (active.size > 1) "${active.size} transfers" else (if (t.outgoing) "Sending " else "Receiving ") + title(t)
        val known = active.all { it.bytes > 0 }
        val total = active.sumOf { it.bytes.coerceAtLeast(0) }
        val done = active.sumOf { it.done }
        val b = Notification.Builder(context, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_harbor)
            .setContentTitle(title)
            .setContentText((if (t.outgoing) "To " else "From ") + t.deviceName)
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(1000, if (known && total > 0) (done * 1000 / total).toInt().coerceIn(0, 1000) else 0, !known)
        runCatching { manager(context).notify(ID_PROGRESS, b.build()) }
    }

    fun finished(context: Context, t: Transfer) {
        val engine = Harbor.engine(context)
        if (engine.uiVisible) return
        val incomingDone = !t.outgoing && t.state == TState.DONE
        val outgoingFailed = t.outgoing && t.state == TState.FAILED
        if (!incomingDone && !outgoingFailed) return
        val intent = if (incomingDone && t.open != null) {
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse(t.open), t.mime ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(context, t.id.hashCode(), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else {
            openApp(context)
        }
        val b = Notification.Builder(context, CH_RECEIVED)
            .setSmallIcon(R.drawable.ic_stat_harbor)
            .setContentTitle(if (incomingDone) title(t) else "Couldn't send " + title(t))
            .setContentText(if (incomingDone) "Received from ${t.deviceName}" else "To ${t.deviceName}")
            .setContentIntent(intent)
            .setAutoCancel(true)
        runCatching { manager(context).notify(t.id.hashCode(), b.build()) }
    }

    /** "Pair with <name>?" with Accept and Decline, for when the app is not open. */
    fun pairRequest(context: Context, name: String) {
        fun answer(accept: Boolean): Notification.Action {
            val intent = Intent(context, PairReceiver::class.java)
                .setAction(if (accept) PairReceiver.ACCEPT else PairReceiver.DECLINE)
            val pending = PendingIntent.getBroadcast(
                context, if (accept) 1 else 2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = Notification.Action.Builder(null, if (accept) "Accept" else "Decline", pending)
            // Accepting from a locked screen needs the phone to be unlocked first.
            if (accept && Build.VERSION.SDK_INT >= 31) b.setAuthenticationRequired(true)
            return b.build()
        }
        val b = Notification.Builder(context, CH_PAIR)
            .setSmallIcon(R.drawable.ic_stat_harbor)
            .setContentTitle("Pair with $name?")
            .setContentText("Once paired, files from this device arrive without asking.")
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            // Its own group, so the system does not fold it in with "Ready to receive".
            .setGroup("pairing")
            .addAction(answer(false))
            .addAction(answer(true))
        runCatching { manager(context).notify(ID_PAIR, b.build()) }
    }

    fun pairRequestGone(context: Context) {
        runCatching { manager(context).cancel(ID_PAIR) }
    }

    fun title(t: Transfer) = if (t.tops > 1) "${t.name} + ${t.tops - 1} more" else t.name
}
