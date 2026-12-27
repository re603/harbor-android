package io.github.re603.harbor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.re603.harbor.engine.ALL_DEVICES
import io.github.re603.harbor.engine.DeviceUi
import io.github.re603.harbor.engine.TState
import io.github.re603.harbor.engine.Transfer
import io.github.re603.harbor.engine.UiState
import kotlinx.coroutines.delay

class HomeActions(
    val settings: () -> Unit,
    val addDevice: () -> Unit,
    val photos: () -> Unit,
    val files: () -> Unit,
    val folder: () -> Unit,
    val select: (String) -> Unit,
    val cancel: (String) -> Unit,
    val open: (Transfer) -> Unit,
)

@Composable
fun HomeScreen(state: UiState, actions: HomeActions) {
    val target = state.target
    Screen {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Logo(34.dp)
            Spacer(Modifier.width(12.dp))
            Text("Harbor", style = Type.title, modifier = Modifier.weight(1f))
            RoundIconButton(Icons.Settings, "Settings", actions.settings)
        }

        SectionLabel("Devices")
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (d in state.devices) {
                DeviceCard(d, selected = state.devices.size > 1 && !state.all && d.id == target?.id, onClick = { actions.select(d.id) })
            }
            if (state.devices.size > 1) AllCard(selected = state.all, onClick = { actions.select(ALL_DEVICES) })
        }
        TextAction("Add device", actions.addDevice, icon = Icons.Plus, modifier = Modifier.padding(top = 4.dp))
        if (state.noNetwork) {
            Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp)) {
                Icon(Icons.Wifi, null, tint = colors.text2, modifier = Modifier.padding(top = 2.dp).size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(HOTSPOT_HINT, style = Type.body, color = colors.text2)
            }
        }

        Spacer(Modifier.height(16.dp))
        SectionLabel(
            when {
                state.all -> "Send to all devices"
                state.devices.size > 1 && target != null -> "Send to ${target.name}"
                else -> "Send"
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SendTile(Icons.Image, "Photos", actions.photos, Modifier.weight(1f))
            SendTile(Icons.File, "Files", actions.files, Modifier.weight(1f))
            SendTile(Icons.Folder, "Folder", actions.folder, Modifier.weight(1f))
        }

        Spacer(Modifier.height(24.dp))
        SectionLabel("Recent")
        if (state.transfers.isEmpty()) {
            Text(
                "Files you send and receive show up here.",
                style = Type.body, color = colors.text2,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
        } else {
            val now = currentTime()
            HarborCard(Modifier.fillMaxWidth()) {
                state.transfers.forEachIndexed { i, t ->
                    if (i > 0) Hairline(Modifier.padding(start = 64.dp))
                    val online = state.devices.firstOrNull { it.id == t.deviceId }?.online == true
                    TransferRow(t, online, now, onCancel = { actions.cancel(t.id) }, onOpen = { actions.open(t) })
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * The time, read again whenever the screen comes back and every 20 s while it is shown,
 * so that "5 min ago" stays true.
 */
@Composable
private fun currentTime(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(20_000)
            }
        }
    }
    return now
}

@Composable
private fun DeviceCard(d: DeviceUi, selected: Boolean, onClick: () -> Unit) {
    HarborCard(Modifier.fillMaxWidth(), selected = selected, onClick = onClick) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.of(d.kind))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                StatusLine(d.online)
            }
            if (selected) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Check, "Selected", tint = colors.onAccent, modifier = Modifier.size(13.dp))
                }
            }
        }
    }
}

@Composable
private fun AllCard(selected: Boolean, onClick: () -> Unit) {
    HarborCard(Modifier.fillMaxWidth(), selected = selected, onClick = onClick) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Devices)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("All devices", style = Type.cardTitle, maxLines = 1)
                Spacer(Modifier.height(2.dp))
                Text("Send to every device at once", style = Type.secondary, color = colors.text2, maxLines = 1)
            }
            if (selected) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Check, "Selected", tint = colors.onAccent, modifier = Modifier.size(13.dp))
                }
            }
        }
    }
}

@Composable
private fun SendTile(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = colors
    Column(
        modifier.clip(CardShape).background(c.surface).border(1.dp, c.border, CardShape)
            .clickable(role = Role.Button, onClick = onClick).padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconTile(icon, size = 48.dp)
        Spacer(Modifier.height(10.dp))
        Text(label, style = Type.body.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
    }
}

@Composable
fun TransferRow(t: Transfer, deviceOnline: Boolean, now: Long, onCancel: () -> Unit, onOpen: () -> Unit) {
    val c = colors
    val moving = !t.finished
    val canOpen = !t.outgoing && t.state == TState.DONE
    var m = Modifier.fillMaxWidth()
    if (canOpen) m = m.clickable(onClick = onOpen)
    Row(m.padding(start = 14.dp, end = if (moving) 6.dp else 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val failed = t.state == TState.FAILED
        val tint = when {
            failed -> c.error
            t.state == TState.CANCELLED -> c.text2
            t.outgoing -> c.accent
            else -> c.success
        }
        Box(Modifier.size(36.dp).clip(CircleShape).background(c.surface2), contentAlignment = Alignment.Center) {
            Icon(
                if (failed) Icons.Alert else if (t.outgoing) Icons.ArrowUp else Icons.ArrowDown,
                if (t.outgoing) "Sent" else "Received",
                tint = tint, modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(Format.title(t), style = Type.body.copy(fontWeight = FontWeight.Medium, fontSize = 15.sp), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Spacer(Modifier.height(1.dp))
            Text(
                Format.subtitle(t, deviceOnline, now), style = Type.secondary,
                color = if (failed) c.error else c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (moving) {
                Spacer(Modifier.height(8.dp))
                val known = t.state == TState.ACTIVE && t.bytes > 0
                val idle = t.state == TState.WAITING && !deviceOnline
                ProgressLine(if (known) t.done.toFloat() / t.bytes else if (idle) 0f else -1f)
            }
        }
        if (moving) RoundIconButton(Icons.Close, "Cancel", onCancel, size = 40.dp)
    }
}
