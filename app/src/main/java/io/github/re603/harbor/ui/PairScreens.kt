package io.github.re603.harbor.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.re603.harbor.engine.NearbyUi
import io.github.re603.harbor.engine.PairStep
import io.github.re603.harbor.engine.PairingUi

/** First run and "Add device": the devices nearby; picking one asks it to pair. */
@Composable
fun AddDeviceScreen(
    myName: String,
    nearby: List<NearbyUi>,
    noNetwork: Boolean,
    onPick: (String) -> Unit,
    onBack: (() -> Unit)?,
    onSettings: (() -> Unit)?,
) {
    val c = colors
    Screen {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                RoundIconButton(Icons.ArrowLeft, "Back", onBack, tint = c.text, modifier = Modifier.offset(x = (-10).dp))
            } else {
                Logo(34.dp)
                Spacer(Modifier.width(12.dp))
                Text("Harbor", style = Type.title, modifier = Modifier.weight(1f))
                if (onSettings != null) RoundIconButton(Icons.Settings, "Settings", onSettings)
            }
        }

        Spacer(Modifier.height(28.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Beacon() }
        Spacer(Modifier.height(28.dp))

        Text("Add a device", style = Type.heading, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Text(
            "Your PC, phone or tablet with Harbor shows up here.",
            style = Type.centered, color = c.text2, modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(28.dp))
        HarborCard(Modifier.fillMaxWidth()) {
            if (nearby.isEmpty()) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(c.accent))
                    Spacer(Modifier.width(12.dp))
                    Text("Looking for devices…", style = Type.body, color = c.text2)
                }
            }
            nearby.forEachIndexed { i, d ->
                if (i > 0) Hairline(Modifier.padding(start = 72.dp))
                Row(
                    Modifier.fillMaxWidth().clickable { onPick(d.id) }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconTile(Icons.of(d.kind))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text("Tap to pair", style = Type.secondary, color = c.text2)
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Wifi, null, tint = c.text2, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "This ${deviceWord()} shows up as $myName. " +
                    if (noNetwork) HOTSPOT_HINT else "Both need to be on the same Wi-Fi.",
                style = Type.body, color = c.text2,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** The logo with slow rings going out, to show the device is looking around. */
@Composable
private fun Beacon() {
    val c = colors
    val t = rememberInfiniteTransition(label = "beacon")
    val a by t.animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart), label = "a")
    Box(Modifier.size(168.dp), contentAlignment = Alignment.Center) {
        for (i in 0 until 2) {
            val p = (a + i * 0.5f) % 1f
            Box(
                Modifier.size(84.dp).scale(1f + p).alpha((1f - p) * 0.55f)
                    .border(2.dp, c.accent, RoundedCornerShape(24.dp)),
            )
        }
        Logo(84.dp)
    }
}

/**
 * Everything about a pairing in progress, shown over whatever screen is open: the
 * question when another device asks, and the wait when this device asked.
 */
@Composable
fun PairOverlay(p: PairingUi, onAnswer: (Boolean) -> Unit, onCancel: () -> Unit) {
    val c = colors
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier.fillMaxSize().background(Color(0x80000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        )
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).background(c.background)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (p.step) {
                PairStep.DONE -> {
                    Box(Modifier.size(64.dp).clip(CircleShape).background(c.success.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Check, null, tint = c.success, modifier = Modifier.size(30.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("Paired", style = Type.title, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(6.dp))
                    Text(p.pcName, style = Type.centered, color = c.text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(20.dp))
                }

                PairStep.FAILED, PairStep.DECLINED -> {
                    val declined = p.step == PairStep.DECLINED
                    Box(Modifier.size(64.dp).clip(CircleShape).background(c.error.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Close, null, tint = c.error, modifier = Modifier.size(28.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(if (declined) "Declined" else "Couldn't pair", style = Type.title, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (declined) "${p.pcName} declined the request." else "No answer from ${p.pcName}. Try again.",
                        style = Type.centered, color = c.text2, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(24.dp))
                    PrimaryButton("OK", onCancel, Modifier.fillMaxWidth())
                }

                PairStep.WAITING -> {
                    IconTile(Icons.of(p.kind), size = 64.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Waiting for ${p.pcName}…",
                        style = Type.title, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Choose Accept on that device.", style = Type.centered, color = c.text2)
                    Spacer(Modifier.height(24.dp))
                    SecondaryButton("Cancel", onCancel, Modifier.fillMaxWidth())
                }

                else -> {
                    val working = p.step == PairStep.WORKING
                    IconTile(Icons.of(p.kind), size = 64.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Pair with ${p.pcName}?",
                        style = Type.title, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Once paired, files from this device arrive without asking.",
                        style = Type.centered, color = c.text2,
                    )
                    Spacer(Modifier.height(24.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SecondaryButton("Decline", { if (!working) onAnswer(false) }, Modifier.weight(1f))
                        PrimaryButton(if (working) "Pairing…" else "Accept", { onAnswer(true) }, Modifier.weight(1f), enabled = !working)
                    }
                }
            }
        }
    }
}
