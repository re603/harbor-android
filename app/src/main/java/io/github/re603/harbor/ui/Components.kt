package io.github.re603.harbor.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val CardShape = RoundedCornerShape(18.dp)
val ButtonShape = RoundedCornerShape(14.dp)
val TileShape = RoundedCornerShape(12.dp)

/** The Harbor mark: a bay seen from above with a boat coming in. */
@Composable
fun Logo(size: Dp, modifier: Modifier = Modifier) {
    val ring = remember { PathParser().parsePathString("M71 35A27 27 0 1 0 71 65").toPath() }
    Canvas(modifier.size(size)) {
        val unit = this.size.width / 100f
        drawRoundRect(
            brush = Brush.linearGradient(
                listOf(Color(0xFF3D8BFF), Color(0xFF0F4FE0)),
                start = Offset.Zero,
                end = Offset(this.size.width, this.size.height),
            ),
            cornerRadius = CornerRadius(24 * unit),
        )
        scale(unit, pivot = Offset.Zero) {
            rotate(-38f, pivot = Offset(50f, 50f)) {
                drawPath(ring, Color.White, style = Stroke(width = 10f, cap = StrokeCap.Round))
                drawCircle(Color(0xFFFFC44D), radius = 8.5f, center = Offset(66f, 50f))
            }
        }
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = Type.label,
        color = colors.text2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp),
    )
}

/** Flat card: surface fill, hairline border, no shadow. */
@Composable
fun HarborCard(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = colors
    val border = if (selected) BorderStroke(1.5.dp, c.accent) else BorderStroke(1.dp, c.border)
    var m = modifier.clip(CardShape).background(c.surface).border(border, CardShape)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Column(m, content = content)
}

@Composable
fun IconTile(icon: ImageVector, modifier: Modifier = Modifier, size: Dp = 44.dp, tint: Color = colors.accent, fill: Color = colors.accentSoft) {
    Box(modifier.size(size).clip(TileShape).background(fill), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

/** Shown while the device is on no network at all. */
const val HOTSPOT_HINT = "No Wi-Fi? Turn on a hotspot on one device and connect the other to it."

@Composable
fun StatusLine(online: Boolean, modifier: Modifier = Modifier) {
    val c = colors
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (online) c.success else c.text2.copy(alpha = 0.45f)))
        Spacer(Modifier.width(6.dp))
        Text(if (online) "Connected" else "Offline", style = Type.secondary, color = c.text2)
    }
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = colors
    Box(
        modifier.height(52.dp).clip(ButtonShape)
            .background(if (enabled) c.accent else c.surface2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.button, color = if (enabled) c.onAccent else c.text2, maxLines = 1)
    }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, textColor: Color = colors.text) {
    Box(
        modifier.height(52.dp).clip(ButtonShape).background(colors.surface2)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.button, color = textColor, maxLines = 1)
    }
}

/** A quiet text button, optionally with a leading icon. */
@Composable
fun TextAction(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, color: Color = colors.accent) {
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
        Text(text, style = Type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = color)
    }
}

/** Round icon button with a comfortable touch area. */
@Composable
fun RoundIconButton(icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = colors.text2, size: Dp = 44.dp) {
    Box(
        modifier.size(size).clip(CircleShape).clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = ripple(bounded = true),
            role = Role.Button,
            onClickLabel = description,
            onClick = onClick,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = tint, modifier = Modifier.size(22.dp))
    }
}

/** 4dp rounded progress bar. A negative fraction shows a moving bar. */
@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier) {
    val c = colors
    if (fraction < 0f) {
        androidx.compose.material3.LinearProgressIndicator(
            modifier = modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
            color = c.accent, trackColor = c.surface2,
        )
    } else {
        Box(modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(c.surface2)) {
            Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(4.dp).clip(CircleShape).background(c.accent))
        }
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(colors.border))
}

@Suppress("unused")
@Composable
fun BoxScope.Scrim(onClick: () -> Unit) {
    Box(
        Modifier.matchParentSize().background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    )
}

@Suppress("unused")
private val unusedSize = Size.Zero

/** "phone" or "tablet", so the texts fit the device they are shown on. */
@Composable
fun deviceWord(): String = if (LocalConfiguration.current.smallestScreenWidthDp >= 600) "tablet" else "phone"
