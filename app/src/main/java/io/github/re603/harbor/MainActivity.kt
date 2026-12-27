package io.github.re603.harbor

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.re603.harbor.core.Crypto
import io.github.re603.harbor.engine.Engine
import io.github.re603.harbor.engine.Transfer
import io.github.re603.harbor.engine.UiState
import io.github.re603.harbor.ui.AddDeviceScreen
import io.github.re603.harbor.ui.HarborTheme
import io.github.re603.harbor.ui.HomeActions
import io.github.re603.harbor.ui.HomeScreen
import io.github.re603.harbor.ui.PairOverlay
import io.github.re603.harbor.ui.SettingsScreen
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private lateinit var engine: Engine

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        engine = Harbor.engine(this)
        setContent { HarborTheme { App(engine) } }
    }

    override fun onStart() {
        super.onStart()
        engine.uiVisible = true
        engine.start()
        HarborService.start(this)
        Discovery.setVisible(this, true)
        engine.checkLinks()
    }

    override fun onStop() {
        engine.uiVisible = false
        Discovery.setVisible(this, false)
        super.onStop()
    }
}

private const val HOME = "home"
private const val ADD = "add"
private const val SETTINGS = "settings"

@Composable
private fun App(engine: Engine) {
    val state by engine.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(HOME) }
    var knownDevices by rememberSaveable { mutableIntStateOf(state.devices.size) }

    fun send(uris: List<Uri>) {
        if (uris.isEmpty()) return
        for (d in engine.state.value.targets) SendService.send(context, d.id, Crypto.randomId(), uris)
    }

    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { send(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { send(it) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) for (d in engine.state.value.targets) SendService.sendFolder(context, d.id, Crypto.randomId(), tree)
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) HarborService.start(context)
    }

    // Ask once to show notifications: pairing requests and received files arrive as
    // notifications while the app is not open. (Never on top of a pairing message.)
    var askNotifications by rememberSaveable { mutableStateOf(true) }

    // New devices are looked for on the first-run screen and on "Add device".
    val seeking = screen != SETTINGS && (state.devices.isEmpty() || screen == ADD)
    LaunchedEffect(seeking) { engine.setSeeking(seeking) }
    LaunchedEffect(state.devices.size) {
        if (state.devices.size > knownDevices) {
            screen = HOME
            askNotifications = true
        }
        knownDevices = state.devices.size
    }
    LaunchedEffect(askNotifications, state.pairing == null) {
        if (askNotifications && state.pairing == null) {
            val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
            if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notifications", false) &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                delay(250)
                prefs.edit().putBoolean("asked_notifications", true).apply()
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            askNotifications = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        Screens(engine, state, screen, { screen = it }, photos = {
            photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }, files = { files.launch(arrayOf("*/*")) }, folder = { folder.launch(null) })

        // A pairing in progress appears over whatever is open.
        val pairing = state.pairing
        if (pairing != null) {
            BackHandler { engine.answerPairing(false) }
            PairOverlay(pairing, onAnswer = engine::answerPairing, onCancel = engine::cancelPairing)
        }
    }
}

@Composable
private fun Screens(
    engine: Engine,
    state: UiState,
    screen: String,
    go: (String) -> Unit,
    photos: () -> Unit,
    files: () -> Unit,
    folder: () -> Unit,
) {
    val context = LocalContext.current
    when {
        screen == SETTINGS -> {
            BackHandler { go(HOME) }
            SettingsScreen(
                state = state,
                version = BuildConfig.VERSION_NAME,
                onBack = { go(HOME) },
                onRename = engine::setName,
                onRemove = engine::removeDevice,
                onOpenFolder = { openFolder(context) },
            )
        }

        state.devices.isEmpty() -> AddDeviceScreen(state.meName, state.nearby, state.noNetwork, engine::pairWith, onBack = null, onSettings = { go(SETTINGS) })

        screen == ADD -> {
            BackHandler { go(HOME) }
            AddDeviceScreen(state.meName, state.nearby, state.noNetwork, engine::pairWith, onBack = { go(HOME) }, onSettings = null)
        }

        else -> HomeScreen(
            state,
            HomeActions(
                settings = { go(SETTINGS) },
                addDevice = {
                    engine.clearNearby()
                    go(ADD)
                },
                photos = photos,
                files = files,
                folder = folder,
                select = engine::setTarget,
                cancel = engine::cancel,
                open = { open(context, it) },
            ),
        )
    }
}

private fun open(context: Context, t: Transfer) {
    val uri = t.open
    if (uri != null) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), t.mime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            return
        } catch (e: Exception) {
            // No app for this kind of file: show the folder instead.
        }
    }
    openFolder(context)
}

/** Opens the Download folder in the system file manager. */
private fun openFolder(context: Context) {
    val folder = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$RECEIVE_FOLDER")
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR)
        // A file manager that is already open somewhere else must still jump to this folder.
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    // Go straight to the system's own file manager; other apps that also claim folders
    // would only add an "Open with" question.
    for (app in listOf("com.google.android.documentsui", "com.android.documentsui", null)) {
        try {
            context.startActivity(Intent(view).setPackage(app))
            return
        } catch (e: Exception) {
            // Not on this phone: try the next one.
        }
    }
    runCatching { context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
}
