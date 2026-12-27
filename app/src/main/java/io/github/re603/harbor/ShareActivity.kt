package io.github.re603.harbor

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.re603.harbor.core.Crypto
import io.github.re603.harbor.engine.DeviceUi
import io.github.re603.harbor.engine.Engine
import io.github.re603.harbor.engine.TState
import io.github.re603.harbor.engine.UiState
import io.github.re603.harbor.ui.Format
import io.github.re603.harbor.ui.Hairline
import io.github.re603.harbor.ui.HarborTheme
import io.github.re603.harbor.ui.IconTile
import io.github.re603.harbor.ui.Icons
import io.github.re603.harbor.ui.PrimaryButton
import io.github.re603.harbor.ui.ProgressLine
import io.github.re603.harbor.ui.StatusLine
import io.github.re603.harbor.ui.TextAction
import io.github.re603.harbor.ui.Type
import io.github.re603.harbor.ui.colors
import java.lang.ref.WeakReference
import kotlinx.coroutines.delay

/** "Share → Harbor" from any app: sends at once and shows a small card with the progress. */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val engine = Harbor.engine(this)
        engine.start()
        HarborService.start(this)
        // One card at a time: an older one (left open on a failure, say) would show
        // through behind this one. Its transfer goes on; only the card closes.
        current?.get()?.takeIf { it !== this }?.finish()
        current = WeakReference(this)
        // A device may have left without a word since the app was last on screen: check,
        // so the card does not call it connected.
        engine.checkLinks()

        val uris = ArrayList<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::add)
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it.filterNotNull()) }
        }
        val text = if (uris.isEmpty()) intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() } else null
        val wanted = intent?.getStringExtra(Intent.EXTRA_SHORTCUT_ID)

        setContent {
            HarborTheme {
                ShareCard(
                    engine = engine,
                    hasContent = uris.isNotEmpty() || text != null,
                    wantedDevice = wanted,
                    start = { deviceId ->
                        val id = Crypto.randomId()
                        SendService.send(this, deviceId, id, uris, text)
                        id
                    },
                    openApp = {
                        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        finish()
                    },
                    close = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    companion object {
        /** The share card that is open, if any. Only touched on the main thread. */
        private var current: WeakReference<ShareActivity>? = null
    }
}

@Composable
private fun ShareCard(
    engine: Engine,
    hasContent: Boolean,
    wantedDevice: String?,
    start: (String) -> String,
    openApp: () -> Unit,
    close: () -> Unit,
) {
    val state by engine.state.collectAsStateWithLifecycle()
    // The transfers this share started: one, or one per device for "All devices".
    var started by rememberSaveable { mutableStateOf("") }
    val ids = started.split(',').filter { it.isNotEmpty() }
    val c = colors

    // One paired PC (or a PC picked right in the share sheet): no question, just send.
    LaunchedEffect(Unit) {
        if (started.isEmpty() && hasContent) {
            val devices = engine.state.value.devices
            val device = devices.firstOrNull { it.id == wantedDevice } ?: devices.singleOrNull()
            if (device != null) started = start(device.id)
        }
    }

    val states = ids.map { id -> state.transfers.firstOrNull { it.id == id }?.state }
    LaunchedEffect(states) {
        when {
            states.isEmpty() || states.any { it == null || it == TState.WAITING || it == TState.ACTIVE } -> {}
            states.all { it == TState.DONE } -> {
                delay(1100)
                close()
            }
            states.none { it == TState.FAILED } -> close()
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier.fillMaxSize().background(Color(0x66000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close),
        )
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).background(c.background)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp),
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(width = 36.dp, height = 4.dp).clip(CircleShape).background(c.border))
            Spacer(Modifier.height(18.dp))
            when {
                !hasContent -> Message("Nothing to send", "Harbor can send files, photos and text.", "Close", close)
                state.devices.isEmpty() -> Message("No device paired yet", "Pair a device once, then sharing takes one tap.", "Open Harbor", openApp)
                ids.isEmpty() -> Chooser(state) { picked -> started = picked.joinToString(",") { start(it.id) } }
                else -> Progress(state, ids, onCancel = {
                    ids.forEach(engine::cancel)
                    close()
                }, close)
            }
        }
    }
}

@Composable
private fun Message(title: String, body: String, button: String, action: () -> Unit) {
    Text(title, style = Type.title)
    Spacer(Modifier.height(6.dp))
    Text(body, style = Type.bodyLarge, color = colors.text2)
    Spacer(Modifier.height(20.dp))
    PrimaryButton(button, action, Modifier.fillMaxWidth())
}

@Composable
private fun Chooser(state: UiState, pick: (List<DeviceUi>) -> Unit) {
    val c = colors
    Text("Send to", style = Type.title)
    Spacer(Modifier.height(14.dp))
    Column(Modifier.clip(RoundedCornerShape(18.dp)).background(c.surface)) {
        state.devices.forEachIndexed { i, d ->
            if (i > 0) Hairline(Modifier.padding(start = 72.dp))
            Row(Modifier.fillMaxWidth().clickable { pick(listOf(d)) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.of(d.kind))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    StatusLine(d.online)
                }
            }
        }
        if (state.devices.size > 1) {
            Hairline(Modifier.padding(start = 72.dp))
            Row(Modifier.fillMaxWidth().clickable { pick(state.devices) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Devices)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("All devices", style = Type.cardTitle, maxLines = 1)
                    Spacer(Modifier.height(2.dp))
                    Text("Send to every device at once", style = Type.secondary, color = c.text2, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun Progress(state: UiState, ids: List<String>, onCancel: () -> Unit, close: () -> Unit) {
    if (ids.size > 1) return ProgressAll(state, ids, onCancel, close)
    val c = colors
    val t = state.transfers.firstOrNull { it.id == ids[0] }
    val online = state.devices.firstOrNull { it.id == t?.deviceId }?.online == true
    val done = t?.state == TState.DONE
    val failed = t?.state == TState.FAILED
    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            done -> Box(Modifier.size(48.dp).clip(CircleShape).background(c.success.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Check, null, tint = c.success, modifier = Modifier.size(24.dp))
            }
            failed -> Box(Modifier.size(48.dp).clip(CircleShape).background(c.error.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Alert, null, tint = c.error, modifier = Modifier.size(24.dp))
            }
            else -> IconTile(Icons.ArrowUp, size = 48.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            val title = when {
                t == null -> "Sending…"
                done -> "Sent to ${t.deviceName}"
                failed -> "Couldn't send"
                t.state == TState.WAITING && !online -> "Waiting for ${t.deviceName}…"
                else -> "Sending to ${t.deviceName}…"
            }
            Text(title, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            val detail = when {
                t == null -> ""
                failed -> "${t.deviceName} could not be reached. Try again."
                t.state == TState.WAITING && !online -> "It will go as soon as that device is connected."
                else -> listOf(Format.title(t), Format.size(t.bytes)).filter { it.isNotEmpty() }.joinToString(" · ")
            }
            Text(detail, style = Type.secondary, color = c.text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (t != null && !t.finished) TextAction("Cancel", onCancel, color = c.text2)
    }
    Spacer(Modifier.height(16.dp))
    when {
        failed -> PrimaryButton("Close", close, Modifier.fillMaxWidth())
        done -> ProgressLine(1f)
        t != null && t.state == TState.ACTIVE && t.bytes > 0 -> ProgressLine(t.done.toFloat() / t.bytes)
        t != null && t.state == TState.WAITING && !online -> ProgressLine(0f)
        else -> ProgressLine(-1f)
    }
}

/** The same card for a share that went to every device: one line for all of them. */
@Composable
private fun ProgressAll(state: UiState, ids: List<String>, onCancel: () -> Unit, close: () -> Unit) {
    val c = colors
    val ts = ids.mapNotNull { id -> state.transfers.firstOrNull { it.id == id } }
    val finished = ts.size == ids.size && ts.all { it.finished }
    val done = finished && ts.all { it.state == TState.DONE }
    val missed = if (finished) ts.filter { it.state == TState.FAILED } else emptyList()
    val failed = missed.isNotEmpty()
    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            done -> Box(Modifier.size(48.dp).clip(CircleShape).background(c.success.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Check, null, tint = c.success, modifier = Modifier.size(24.dp))
            }
            failed -> Box(Modifier.size(48.dp).clip(CircleShape).background(c.error.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Alert, null, tint = c.error, modifier = Modifier.size(24.dp))
            }
            else -> IconTile(Icons.ArrowUp, size = 48.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            val title = when {
                done -> "Sent to all devices"
                failed -> "Couldn't send to " + missed.joinToString(", ") { it.deviceName }
                else -> "Sending to ${ids.size} devices…"
            }
            Text(title, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            val first = ts.firstOrNull()
            val detail = when {
                failed -> (if (missed.size == 1) "It" else "They") + " could not be reached. Try again."
                first == null -> ""
                else -> listOf(Format.title(first), Format.size(first.bytes)).filter { it.isNotEmpty() }.joinToString(" · ")
            }
            Text(detail, style = Type.secondary, color = c.text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!finished) TextAction("Cancel", onCancel, color = c.text2)
    }
    Spacer(Modifier.height(16.dp))
    val sized = ts.filter { it.bytes > 0 && (it.state == TState.ACTIVE || it.state == TState.DONE) }
    when {
        failed -> PrimaryButton("Close", close, Modifier.fillMaxWidth())
        done -> ProgressLine(1f)
        // Every device gets the same files, so each transfer is as large as the first.
        sized.isNotEmpty() -> ProgressLine(sized.sumOf { it.done }.toFloat() / (sized[0].bytes * ids.size))
        else -> ProgressLine(-1f)
    }
}
