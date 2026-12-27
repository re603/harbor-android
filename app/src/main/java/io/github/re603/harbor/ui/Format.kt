package io.github.re603.harbor.ui

import io.github.re603.harbor.engine.TState
import io.github.re603.harbor.engine.Transfer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object Format {
    fun size(bytes: Long): String {
        if (bytes < 0) return ""
        if (bytes < 1000) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 999.5 && i < units.size - 1) {
            v /= 1024.0
            i++
        }
        return if (v < 9.95) String.format(Locale.US, "%.1f %s", v, units[i]) else String.format(Locale.US, "%.0f %s", v, units[i])
    }

    fun ago(time: Long, now: Long = System.currentTimeMillis()): String {
        val s = (now - time) / 1000
        if (s < 60) return "just now"
        if (s < 3600) return "${s / 60} min ago"
        val then = Calendar.getInstance().apply { timeInMillis = time }
        val today = Calendar.getInstance().apply { timeInMillis = now }
        val sameDay = then.get(Calendar.YEAR) == today.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
        if (sameDay) return "${s / 3600} h ago"
        today.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = then.get(Calendar.YEAR) == today.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
        if (yesterday) return "yesterday"
        return SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(time))
    }

    fun title(t: Transfer) = if (t.tops > 1) "${t.name} + ${t.tops - 1} more" else t.name

    fun percent(t: Transfer): Int? = if (t.bytes > 0) ((t.done * 100) / t.bytes).toInt().coerceIn(0, 100) else null

    /** The line under a transfer's name, as it reads at [now]. */
    fun subtitle(t: Transfer, deviceOnline: Boolean, now: Long = System.currentTimeMillis()): String {
        val who = (if (t.outgoing) "To " else "From ") + t.deviceName
        return when (t.state) {
            TState.WAITING -> if (deviceOnline) "Sending to ${t.deviceName}…" else "Waiting for ${t.deviceName}…"
            TState.ACTIVE -> {
                val p = percent(t)
                (if (t.outgoing) "Sending to ${t.deviceName}" else "Receiving from ${t.deviceName}") + if (p != null) " · $p%" else "…"
            }
            TState.DONE -> {
                // When folders were sent, say how many files were inside.
                val inside = if (t.files > 1 && t.files != t.tops) "${t.files} files" else ""
                listOf(who, inside, size(t.bytes), ago(t.time, now)).filter { it.isNotEmpty() }.joinToString(" · ")
            }
            TState.FAILED -> if (t.outgoing) "Couldn't send to ${t.deviceName}" else "Couldn't receive from ${t.deviceName}"
            TState.CANCELLED -> "Cancelled · ${ago(t.time, now)}"
        }
    }
}
