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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.re603.harbor.engine.DeviceUi
import io.github.re603.harbor.engine.UiState

@Composable
fun SettingsScreen(
    state: UiState,
    version: String,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onRemove: (String) -> Unit,
    onOpenFolder: () -> Unit,
) {
    val c = colors
    var renaming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<DeviceUi?>(null) }

    Screen {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(Icons.ArrowLeft, "Back", onBack, tint = c.text, modifier = Modifier.offset(x = (-10).dp))
            Text("Settings", style = Type.title)
        }
        Spacer(Modifier.height(12.dp))

        SectionLabel("This ${deviceWord()}")
        HarborCard(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().clickable { renaming = true }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTile(Icons.Phone)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Name", style = Type.secondary, color = c.text2)
                    Spacer(Modifier.height(2.dp))
                    Text(state.meName, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Edit, "Change name", tint = c.text2, modifier = Modifier.size(20.dp))
            }
            Hairline(Modifier.padding(start = 72.dp))
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpenFolder).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTile(Icons.Folder)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Received files go to", style = Type.secondary, color = c.text2)
                    Spacer(Modifier.height(2.dp))
                    Text("Downloads", style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        SectionLabel("Paired devices")
        if (state.devices.isEmpty()) {
            Text("No paired devices yet.", style = Type.body, color = c.text2, modifier = Modifier.padding(start = 4.dp))
        } else {
            HarborCard(Modifier.fillMaxWidth()) {
                state.devices.forEachIndexed { i, d ->
                    if (i > 0) Hairline(Modifier.padding(start = 72.dp))
                    Row(Modifier.padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconTile(Icons.of(d.kind))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = Type.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(2.dp))
                            StatusLine(d.online)
                        }
                        TextAction("Remove", { removing = d }, color = c.error)
                    }
                }
            }
        }

        Spacer(Modifier.height(28.dp))
        Text("Harbor $version", style = Type.secondary, color = c.text2, modifier = Modifier.padding(start = 4.dp))
        Spacer(Modifier.height(24.dp))
    }

    if (renaming) {
        RenameDialog(state.meName, onDismiss = { renaming = false }, onSave = {
            onRename(it)
            renaming = false
        })
    }
    removing?.let { d ->
        HarborDialog(onDismiss = { removing = null }) {
            Text("Remove ${d.name}?", style = Type.title)
            Spacer(Modifier.height(8.dp))
            Text("You will need to pair again to share files with it.", style = Type.bodyLarge, color = c.text2)
            Spacer(Modifier.height(22.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton("Cancel", { removing = null }, Modifier.weight(1f))
                Box(Modifier.weight(1f)) {
                    SecondaryButton("Remove", {
                        onRemove(d.id)
                        removing = null
                    }, Modifier.fillMaxWidth(), textColor = c.error)
                }
            }
        }
    }
}

@Composable
fun HarborDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val c = colors
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(CardShape).background(c.surface)
                .border(1.dp, c.border, CardShape).padding(22.dp),
        ) { content() }
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val c = colors
    var value by remember { mutableStateOf(TextFieldValue(current, TextRange(0, current.length))) }
    val focus = remember { FocusRequester() }
    val valid = value.text.isNotBlank()
    LaunchedEffect(Unit) { focus.requestFocus() }
    HarborDialog(onDismiss) {
        Text("Name of this ${deviceWord()}", style = Type.title)
        Spacer(Modifier.height(6.dp))
        Text("This is what your other devices show.", style = Type.body, color = c.text2)
        Spacer(Modifier.height(16.dp))
        BasicTextField(
            value = value,
            onValueChange = { if (it.text.length <= 64) value = it.copy(text = it.text.replace("\n", "")) },
            singleLine = true,
            textStyle = Type.bodyLarge.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (valid) onSave(value.text.trim()) }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus).clip(ButtonShape).background(c.surface2)
                .border(1.5.dp, c.accent, ButtonShape).padding(horizontal = 14.dp, vertical = 15.dp),
        )
        Spacer(Modifier.height(22.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondaryButton("Cancel", onDismiss, Modifier.weight(1f))
            PrimaryButton("Save", { onSave(value.text.trim()) }, Modifier.weight(1f), enabled = valid)
        }
    }
}
