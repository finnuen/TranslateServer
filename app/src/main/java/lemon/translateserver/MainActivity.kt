package lemon.translateserver

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lemon.translateserver.model.DownloadPhase
import lemon.translateserver.model.DownloadTask
import lemon.translateserver.model.ModelSize
import lemon.translateserver.model.ModelSpec
import lemon.translateserver.server.LastTranslation
import lemon.translateserver.server.LiveTranslation
import lemon.translateserver.server.SessionTotals
import lemon.translateserver.service.CoreService
import lemon.translateserver.service.ServerState
import lemon.translateserver.storage.StorageAccess
import lemon.translateserver.update.UpdateCheck
import lemon.translateserver.update.UpdateInfo
import lemon.translateserver.util.deviceTotalRamBytes
import lemon.translateserver.util.formatBytes
import lemon.translateserver.util.formatDurationMs
import lemon.translateserver.util.formatRate
import lemon.translateserver.util.formatSeconds
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TranslateServerTheme {
                TranslateServerApp()
            }
        }
    }
}

// ---- theme -----------------------------------------------------------------
//
// Blue Ocean, the same palette as Lemon MTL's Ocean theme (its default):
// primary #1F6FEB on white in light mode, #6EA8FE on black in dark mode, the
// #E8F0FF / #0E2A4D accent container, and a pale-blue / near-black title bar.
// The anchors below are copied from Lemon MTL's ui/theme/Theme.kt; the extra
// surfaceContainer roles map onto Lemon's card, popover, well and titlebar
// colours so Material 3 components do not fall back to its default purple.

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F6FEB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8F0FF),
    onPrimaryContainer = Color(0xFF174EA6),
    inversePrimary = Color(0xFF9CC0FF),
    secondary = Color(0xFF174EA6),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE8F0FF),
    onSecondaryContainer = Color(0xFF174EA6),
    tertiary = Color(0xFF1473E6),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE8F0FF),
    onTertiaryContainer = Color(0xFF174EA6),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF111111),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111111),
    surfaceVariant = Color(0xFFF4F4F4),
    onSurfaceVariant = Color(0xFF626262),
    surfaceTint = Color(0xFF1F6FEB),
    inverseSurface = Color(0xFF2B2B2B),
    inverseOnSurface = Color(0xFFF5F5F5),
    error = Color(0xFFBD3F4D),
    onError = Color.White,
    errorContainer = Color(0xFFFFE8EB),
    onErrorContainer = Color(0xFF7A1826),
    outline = Color(0xFFD3D3D3),
    outlineVariant = Color(0xFFE5E5E5),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFF2F2F2),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F7FF), // Lemon titlebar (light)
    surfaceContainer = Color(0xFFF7FAFF),
    surfaceContainerHigh = Color(0xFFFFFFFF), // popover / dialog
    surfaceContainerHighest = Color(0xFFF4F4F4), // well
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6EA8FE),
    onPrimary = Color(0xFF06152E),
    primaryContainer = Color(0xFF0E2A4D),
    onPrimaryContainer = Color(0xFFBFD6FF),
    inversePrimary = Color(0xFF1F6FEB),
    secondary = Color(0xFFBFD6FF),
    onSecondary = Color(0xFF06152E),
    secondaryContainer = Color(0xFF0E2A4D),
    onSecondaryContainer = Color(0xFFBFD6FF),
    tertiary = Color(0xFF8AB4F8),
    onTertiary = Color(0xFF06152E),
    tertiaryContainer = Color(0xFF0E2A4D),
    onTertiaryContainer = Color(0xFFBFD6FF),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF5F5F5),
    surface = Color(0xFF0B0B0B),
    onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF171717),
    onSurfaceVariant = Color(0xFFA5A5A5),
    surfaceTint = Color(0xFF6EA8FE),
    inverseSurface = Color(0xFFEDEDED),
    inverseOnSurface = Color(0xFF171717),
    error = Color(0xFFFF8B94),
    onError = Color(0xFF3B0007),
    errorContainer = Color(0xFF3B151B),
    onErrorContainer = Color(0xFFFFC4CB),
    outline = Color(0xFF404040),
    outlineVariant = Color(0xFF2A2A2A),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF1F1F1F),
    surfaceDim = Color(0xFF000000),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0A1017), // Lemon titlebar (dark)
    surfaceContainer = Color(0xFF111111),
    surfaceContainerHigh = Color(0xFF111111), // popover / dialog
    surfaceContainerHighest = Color(0xFF171717), // well
)

@Composable
private fun TranslateServerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}

// ---- screen ----------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslateServerApp() {
    val context = LocalContext.current
    val app = remember { App.from(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    val serverState by app.serverState.collectAsStateWithLifecycle()
    val downloads by app.downloads.tasks.collectAsStateWithLifecycle()
    val liveTranslation by app.metrics.live.collectAsStateWithLifecycle()
    val lastTranslation by app.metrics.last.collectAsStateWithLifecycle()
    val sessionTotals by app.metrics.session.collectAsStateWithLifecycle()
    val downloaded by app.repository.downloads.collectAsStateWithLifecycle()
    val custom by app.repository.custom.collectAsStateWithLifecycle()
    val localModels by app.repository.localModels.collectAsStateWithLifecycle()
    val activeId by app.repository.activeId.collectAsStateWithLifecycle()
    val storageActive by app.repository.sharedStorage.collectAsStateWithLifecycle()
    val catalog = remember(custom, downloaded, localModels) { app.repository.catalog() }
    val readySpecs = remember(catalog, downloaded, localModels) {
        catalog.filter { it.local || downloaded.containsKey(it.id) }
    }
    val availableSpecs = remember(catalog, downloaded, localModels) {
        catalog.filterNot { it.local || downloaded.containsKey(it.id) }
    }

    val deviceRamBytes = remember { deviceTotalRamBytes(context) }
    val serverBusy = serverState is ServerState.Running || serverState is ServerState.Loading
    val activeSpec = readySpecs.firstOrNull { it.id == activeId }

    var showSettings by remember { mutableStateOf(false) }
    var showAddLink by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ModelSpec?>(null) }
    var pendingBigModel by remember { mutableStateOf<ModelSpec?>(null) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var showStorageAsk by remember { mutableStateOf(false) }
    var storageWorking by remember { mutableStateOf(false) }
    var storageSyncTick by remember { mutableStateOf(0) }

    fun checkForUpdates(manual: Boolean) {
        if (checkingUpdates) return
        checkingUpdates = true
        scope.launch {
            val latest = withContext(Dispatchers.IO) {
                UpdateCheck.latestVersion(userAgent = "TranslateServer/${BuildConfig.APP_VERSION}")
            }
            checkingUpdates = false
            when {
                latest == null -> {
                    if (manual) {
                        showSettings = false
                        snackbar.showSnackbar("Could not check for updates")
                    }
                }
                UpdateCheck.isNewer(latest, BuildConfig.APP_VERSION) -> {
                    showSettings = false
                    updateInfo = UpdateInfo(current = BuildConfig.APP_VERSION, latest = latest)
                }
                manual -> {
                    showSettings = false
                    snackbar.showSnackbar("Translate Server ${BuildConfig.APP_VERSION} is the newest version")
                }
            }
        }
    }

    // Silent launch check on a worker thread, after the window is composed.
    // It shows nothing unless GitHub reports a newer release.
    LaunchedEffect(Unit) {
        if (!app.launchUpdateChecked) {
            app.launchUpdateChecked = true
            checkForUpdates(manual = false)
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Run the action whether or not the permission was granted: the
        // foreground service still works, only its notification is hidden.
        pendingAction?.invoke()
        pendingAction = null
    }

    fun withNotificationPermission(action: () -> Unit) {
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            pendingAction = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }

    fun copy(text: String, label: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        scope.launch { snackbar.showSnackbar("Copied $text") }
    }

    fun selectModel(spec: ModelSpec) {
        if (serverBusy) return
        val sizeBytes = app.repository.onDiskBytes(spec) ?: spec.sizeBytes ?: 0L
        if (ModelSize.probablyTooBig(sizeBytes, deviceRamBytes)) {
            pendingBigModel = spec
        } else {
            app.repository.setActive(spec.id)
        }
    }

    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            storageSyncTick++
        } else {
            scope.launch { snackbar.showSnackbar("File access was not granted") }
        }
    }

    fun syncStorage() {
        if (storageWorking || storageActive) return
        if (!StorageAccess.hasAccess(context)) return
        storageWorking = true
        scope.launch {
            val result = app.syncStorageAccess()
            storageWorking = false
            // Restart downloads that were paused for the move; they resume
            // from their .part files now in phone storage.
            result.resumedDownloadIds.forEach { CoreService.download(context, it) }
            when {
                result.error != null && !result.activated -> snackbar.showSnackbar(result.error)
                result.failedFiles.isNotEmpty() -> snackbar.showSnackbar(
                    "Moved ${result.movedFiles} file(s); could not move ${result.failedFiles.joinToString(", ")}",
                )
                result.activated -> snackbar.showSnackbar(
                    if (result.movedFiles > 0) {
                        "Moved ${result.movedFiles} file(s) to Phone storage/Translate Server/Models"
                    } else {
                        "Models now save to Phone storage/Translate Server/Models"
                    },
                )
            }
        }
    }

    fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val packageUri = Uri.parse("package:${context.packageName}")
            val opened = runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri))
            }.isSuccess || runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.isSuccess
            if (!opened) scope.launch { snackbar.showSnackbar("Could not open the file access settings") }
        } else {
            storagePermission.launch(StorageAccess.LEGACY_WRITE_PERMISSION)
        }
    }

    // Android 11+ grants file access on a system Settings screen, so re-check
    // whenever the app comes back to the foreground.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) storageSyncTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(storageSyncTick) {
        if (storageSyncTick > 0) {
            app.repository.refreshLocalModels()
            syncStorage()
        }
    }

    // Ask once per launch for the phone-storage folder; "Later" leaves the
    // banner on the Models section so it can still be granted from there.
    LaunchedEffect(Unit) {
        if (!app.storagePromptShown && !storageActive) {
            app.storagePromptShown = true
            showStorageAsk = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Translate Server", fontWeight = FontWeight.SemiBold) },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "server") {
                ServerCard(
                    state = serverState,
                    activeSpec = activeSpec,
                    onStart = {
                        withNotificationPermission { CoreService.startServer(context) }
                    },
                    onStop = { CoreService.stopServer(context) },
                    onCopy = { text, label -> copy(text, label) },
                )
            }

            // Detailed speed figures live here, in the app; the notification
            // carries only one small tok/s line. Hidden while stopped because
            // the session figures reset when the next server starts.
            if (serverState is ServerState.Running) {
                item(key = "speed") {
                    SpeedCard(live = liveTranslation, last = lastTranslation, session = sessionTotals)
                }
            }

            item(key = "models-header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Models", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (serverBusy) "Stop the server to switch or delete a model."
                            else if (readySpecs.isNotEmpty()) "Select a model, then start the server."
                            else "Download or add a model, then start the server.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item(key = "storage") {
                StorageCard(
                    shared = storageActive,
                    working = storageWorking,
                    onGrant = { requestStorageAccess() },
                )
            }

            if (readySpecs.isNotEmpty()) {
                item(key = "ready-header") { SectionLabel("Ready to use") }
                items(readySpecs, key = { "ready-${it.id}" }) { spec ->
                    ModelCard(
                        spec = spec,
                        isReady = true,
                        downloadedBytes = app.repository.onDiskBytes(spec) ?: spec.sizeBytes,
                        isActive = spec.id == activeId,
                        serverBusy = serverBusy,
                        task = downloads[spec.id]?.takeIf { it.active },
                        failedTask = downloads[spec.id]?.takeIf { it.phase == DownloadPhase.FAILED },
                        onUse = { selectModel(spec) },
                        onDownload = {
                            withNotificationPermission {
                                app.downloads.clearError(spec.id)
                                CoreService.download(context, spec.id)
                            }
                        },
                        onCancel = { CoreService.cancelDownload(context, spec.id) },
                        onRemovePartial = {
                            app.downloads.clearError(spec.id)
                            app.repository.removeDownloaded(spec.id)
                        },
                        onDelete = { pendingDelete = spec },
                    )
                }
            }

            if (availableSpecs.isNotEmpty()) {
                if (readySpecs.isNotEmpty()) {
                    item(key = "available-header") { SectionLabel("Download models") }
                }
                items(availableSpecs, key = { "available-${it.id}" }) { spec ->
                    ModelCard(
                        spec = spec,
                        isReady = false,
                        downloadedBytes = spec.sizeBytes,
                        isActive = false,
                        serverBusy = serverBusy,
                        task = downloads[spec.id]?.takeIf { it.active },
                        failedTask = downloads[spec.id]?.takeIf { it.phase == DownloadPhase.FAILED },
                        onUse = { selectModel(spec) },
                        onDownload = {
                            withNotificationPermission {
                                app.downloads.clearError(spec.id)
                                CoreService.download(context, spec.id)
                            }
                        },
                        onCancel = { CoreService.cancelDownload(context, spec.id) },
                        onRemovePartial = {
                            app.downloads.clearError(spec.id)
                            app.repository.removeDownloaded(spec.id)
                        },
                        onDelete = { pendingDelete = spec },
                    )
                }
            }

            item(key = "add-link") {
                OutlinedButton(
                    onClick = { showAddLink = true },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 13.dp),
                ) {
                    Icon(Icons.Rounded.AddLink, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add model from link")
                }
            }

            item(key = "footer") {
                Text(
                    "Models stay on this phone. Anything in Phone storage/Translate Server/Models appears above " +
                        "as a local model. Built-ins range from 573 MB to 5.28 GB; PLaMo 8B needs about 6 GB of " +
                        "free storage and a phone with 12 GB of RAM. Model licences belong to their authors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, start = 2.dp, end = 2.dp),
                )
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            currentPort = app.port,
            serverRunning = serverBusy,
            version = BuildConfig.APP_VERSION,
            checkingUpdates = checkingUpdates,
            onCheckUpdates = { checkForUpdates(manual = true) },
            onDismiss = { showSettings = false },
            onSave = { port ->
                app.port = port
                showSettings = false
                scope.launch { snackbar.showSnackbar("Port set to $port") }
            },
        )
    }

    updateInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { updateInfo = null },
            title = { Text("Update available") },
            text = { Text("Version ${info.latest} is available — this is ${info.current}.") },
            confirmButton = {
                TextButton(onClick = {
                    updateInfo = null
                    val opened = runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.LATEST_URL))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.isSuccess
                    if (!opened) {
                        scope.launch { snackbar.showSnackbar("No browser is available to open the download page") }
                    }
                }) { Text("Open download page") }
            },
            dismissButton = { TextButton(onClick = { updateInfo = null }) { Text("Later") } },
        )
    }

    if (showStorageAsk) {
        AlertDialog(
            onDismissRequest = { showStorageAsk = false },
            title = { Text("Save models on phone storage") },
            text = {
                Text(
                    "Translate Server can keep its models in “Phone storage/Translate Server/Models”. " +
                        "Android needs your permission for that folder. Models already in app storage are " +
                        "moved there once access is granted.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showStorageAsk = false
                    requestStorageAccess()
                }) { Text("Grant file access") }
            },
            dismissButton = {
                TextButton(onClick = { showStorageAsk = false }) { Text("Later") }
            },
        )
    }

    if (showAddLink) {
        AddLinkDialog(
            onDismiss = { showAddLink = false },
            onAdd = { url ->
                val model = app.repository.addCustom(url)
                val spec = app.repository.spec(model.id)
                if (spec != null && !app.repository.downloads.value.containsKey(spec.id)) {
                    withNotificationPermission {
                        app.downloads.clearError(spec.id)
                        CoreService.download(context, spec.id)
                    }
                }
                showAddLink = false
            },
        )
    }

    pendingBigModel?.let { spec ->
        val sizeBytes = app.repository.onDiskBytes(spec) ?: spec.sizeBytes ?: 0L
        AlertDialog(
            onDismissRequest = { pendingBigModel = null },
            title = { Text("This model is probably too big for this phone") },
            text = {
                Text(
                    "${spec.name} is ${formatBytes(sizeBytes)}, and this phone has " +
                        "${formatBytes(deviceRamBytes)} of RAM. Loading it may fail, be very slow, or " +
                        "make other apps close. The server refuses a model that cannot fit in RAM at all.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingBigModel = null
                    app.repository.setActive(spec.id)
                }) { Text("Use it anyway") }
            },
            dismissButton = {
                TextButton(onClick = { pendingBigModel = null }) { Text("Cancel") }
            },
        )
    }

    pendingDelete?.let { spec ->
        val local = spec.local
        val isLinkOnly = spec.custom && !local && !downloaded.containsKey(spec.id)
        val split = local && Regex("-\\d{5}-of-\\d{5}\\.gguf$", RegexOption.IGNORE_CASE).containsMatchIn(spec.fileName)
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(if (isLinkOnly) "Remove link?" else "Delete model?") },
            text = {
                Text(
                    when {
                        isLinkOnly ->
                            "Remove ${spec.name} from the list? Any partial download is deleted too."
                        local ->
                            "Delete ${spec.name}? Its GGUF file${if (split) "s" else ""} in " +
                                "Phone storage/Translate Server/Models" +
                                (spec.sizeBytes?.let { " (${formatBytes(it)})" } ?: "") +
                                " will be removed."
                        else ->
                            "Delete ${spec.name}? The downloaded file" +
                                (spec.sizeBytes?.let { " (${formatBytes(it)})" } ?: "") +
                                " is removed from this phone. You can download it again later."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    when {
                        local -> app.repository.removeLocal(spec.id)
                        spec.custom -> app.repository.removeCustom(spec.id)
                        else -> app.repository.removeDownloaded(spec.id)
                    }
                }) {
                    Text(if (isLinkOnly) "Remove" else "Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
        )
    }
}

// ---- server card -----------------------------------------------------------

@Composable
private fun ServerCard(
    state: ServerState,
    activeSpec: ModelSpec?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String, String) -> Unit,
) {
    val running = state is ServerState.Running
    val loading = state is ServerState.Loading
    val container = if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    val border = BorderStroke(
        1.dp,
        if (running) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant,
    )
    var wifiIp by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(running) {
        if (running) {
            wifiIp = withContext(Dispatchers.IO) { findWifiIpv4() }
        }
    }

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = container),
        border = border,
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            when (state) {
                                is ServerState.Running -> MaterialTheme.colorScheme.primary
                                is ServerState.Loading -> MaterialTheme.colorScheme.primary
                                is ServerState.Failed -> MaterialTheme.colorScheme.error
                                ServerState.Stopped -> MaterialTheme.colorScheme.outline
                            },
                        ),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    when (state) {
                        is ServerState.Running -> "Server running on port ${state.port}"
                        is ServerState.Loading -> "Loading model…"
                        is ServerState.Failed -> "Server not started"
                        ServerState.Stopped -> "Server stopped"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (loading) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }

            Spacer(Modifier.height(4.dp))

            when (state) {
                is ServerState.Running -> {
                    val loopback = "http://127.0.0.1:${state.port}/v1"
                    Text(
                        text = "Local endpoint for Lemon MTL",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.height(6.dp))
                    EndpointRow(label = "This phone", url = loopback, onCopy = onCopy)
                    wifiIp?.let { ip ->
                        Spacer(Modifier.height(6.dp))
                        EndpointRow(label = "Wi-Fi", url = "http://$ip:${state.port}/v1", onCopy = onCopy)
                    }
                    Spacer(Modifier.height(6.dp))
                    EndpointRow(label = "Model · loaded on this server", url = state.modelId, onCopy = onCopy)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "In Lemon MTL open Settings → Provider → + Local endpoint, paste a URL above and leave " +
                            "the key empty. Requests naming a different model still use the model loaded here, " +
                            "so switching models in Translate Server works without refreshing the Model box.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                is ServerState.Loading -> {
                    Text(
                        "Loading ${activeSpec?.name ?: state.modelId} into memory. Large models can take a little while.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is ServerState.Failed -> {
                    Text(
                        state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ServerState.Stopped -> {
                    Text(
                        if (activeSpec != null) "Selected model: ${activeSpec.name}"
                        else "Download or add a model below, then select it and start the server.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            if (running || loading) {
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Stop server")
                }
            } else {
                Button(
                    onClick = onStart,
                    enabled = activeSpec != null,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 13.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(21.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Start server")
                }
            }
        }
    }
}

@Composable
private fun EndpointRow(label: String, url: String, onCopy: (String, String) -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onCopy(url, label) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    url,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                Icons.Rounded.ContentCopy,
                contentDescription = "Copy $label",
                modifier = Modifier.size(19.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---- translation speed card -------------------------------------------------

/**
 * The detailed speed view for the app. While a request runs it shows the live
 * token speed, the segment in progress and the tokens so far; when idle it
 * shows the last successful request's full breakdown (decode speed, generated
 * tokens, prompt prefill, total time); below that, session totals since the
 * server started. The notification carries only one line of this.
 */
@Composable
private fun SpeedCard(live: LiveTranslation?, last: LastTranslation?, session: SessionTotals) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.Speed,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Translation speed",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (live != null) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        if (live != null) "LIVE" else "IDLE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (live != null) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (live != null) {
                Text(
                    "Now · segment ${live.currentSegment} of ${live.segmentsTotal}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        formatRate(live.tokensPerSecond),
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "tok/s",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Text(
                    when {
                        live.generatedTokens == 0L -> "Waiting for the first token…"
                        live.tokensPerSecond <= 0.0 -> "${live.generatedTokens} tokens so far"
                        else -> "${live.generatedTokens} tokens so far · " +
                            "${formatDurationMs(live.generationMs)} in this segment"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
                if (last != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Previous request: ${segmentCount(last.segments)} · ${last.generatedTokens} tokens · " +
                            "${formatRate(last.tokensPerSecond)} tok/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (last != null) {
                Text(
                    "Last request · ${segmentCount(last.segments)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        formatRate(last.tokensPerSecond),
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "tok/s",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Text(
                    "${last.generatedTokens} tokens generated in ${formatSeconds(last.decodeSeconds)} · " +
                        "finished in ${formatDurationMs(last.totalMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(8.dp))
                StatRow("Segments", last.segments.toString())
                StatRow("Generated tokens", last.generatedTokens.toString())
                StatRow("Generation time", formatSeconds(last.decodeSeconds))
                StatRow("Token speed", rateText(last.tokensPerSecond))
                StatRow("Total request time", formatDurationMs(last.totalMs))
                StatRow("Prompt tokens", if (last.promptTokens > 0) last.promptTokens.toString() else "—")
                StatRow(
                    "Prompt prefill",
                    if (last.promptTokens > 0 && last.prefillSeconds > 0.0) {
                        "${formatSeconds(last.prefillSeconds)} · ${formatRate(last.prefillTokensPerSecond)} tok/s"
                    } else {
                        "—"
                    },
                )
            } else {
                Text(
                    "Waiting for a translation",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "Token speed appears here while the model generates, with a detailed breakdown of the " +
                        "last request once it finishes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(8.dp))
            Text(
                "Session · since the server started",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            if (session.requests == 0 && session.errors == 0 && session.cancelled == 0) {
                Text(
                    "No requests yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val outcome = buildString {
                    append("${session.requests} completed")
                    if (session.errors > 0) append(" · ${session.errors} failed")
                    if (session.cancelled > 0) append(" · ${session.cancelled} cancelled")
                }
                StatRow("Requests", outcome)
                StatRow("Segments", session.segments.toString())
                StatRow("Generated tokens", session.generatedTokens.toString())
                StatRow("Generation time", formatSeconds(session.decodeSeconds))
                StatRow("Average speed", rateText(session.tokensPerSecond))
                if (session.promptTokens > 0) {
                    StatRow("Prompt tokens", session.promptTokens.toString())
                    StatRow(
                        "Prompt prefill",
                        "${formatSeconds(session.prefillSeconds)} · ${formatRate(session.prefillTokensPerSecond)} tok/s",
                    )
                }
            }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
        )
    }
}

private fun segmentCount(count: Int): String = if (count == 1) "1 segment" else "$count segments"

private fun rateText(tokensPerSecond: Double): String =
    if (tokensPerSecond > 0.0) "${formatRate(tokensPerSecond)} tok/s" else "—"

// ---- storage card ----------------------------------------------------------

/**
 * Phone-storage prompt under the Models header. Once file access is granted
 * and the old files have moved, it collapses to a one-line location label.
 */
@Composable
private fun StorageCard(shared: Boolean, working: Boolean, onGrant: () -> Unit) {
    if (shared) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.FolderOpen,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(17.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "Models: Phone storage/Translate Server/Models",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Save models on phone storage",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Models are in app storage for now and are removed if you uninstall. Grant file access to use " +
                    "Phone storage/Translate Server/Models; models already downloaded are moved there.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Button(onClick = onGrant, enabled = !working) {
                if (working) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Moving models…")
                } else {
                    Text("Grant file access")
                }
            }
        }
    }
}

// ---- model card ------------------------------------------------------------

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, start = 2.dp),
    )
}

@Composable
private fun ModelCard(
    spec: ModelSpec,
    isReady: Boolean,
    downloadedBytes: Long?,
    isActive: Boolean,
    serverBusy: Boolean,
    task: DownloadTask?,
    failedTask: DownloadTask?,
    onUse: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRemovePartial: () -> Unit,
    onDelete: () -> Unit,
) {
    val selected = isActive && isReady
    val restricted = spec.kind == lemon.translateserver.llm.ModelKind.HY_MT2_MANGA
    val compactPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.surfaceContainerLow
            else MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        spec.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(3.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (restricted) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            spec.badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (restricted) MaterialTheme.colorScheme.onErrorContainer
                            else MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        spec.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        buildString {
                            append(downloadedBytes?.let { formatBytes(it) } ?: "Size checked on download")
                            if (spec.sha256 != null && isReady) append(" · SHA-256 verified")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(6.dp))
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.width(96.dp),
                ) {
                    when {
                        task != null -> {
                            OutlinedButton(
                                onClick = onCancel,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp),
                            ) { Text("Cancel", maxLines = 1) }
                        }
                        failedTask != null -> {
                            Button(
                                onClick = onDownload,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp),
                            ) { Text("Retry", maxLines = 1) }
                            TextButton(
                                onClick = onRemovePartial,
                                enabled = !serverBusy,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp),
                            ) { Text("Remove", maxLines = 1) }
                        }
                        isReady -> {
                            FilledTonalButton(
                                onClick = { if (!isActive) onUse() },
                                enabled = !serverBusy,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp),
                            ) { Text(if (isActive) "Selected" else "Select", maxLines = 1) }
                            TextButton(
                                onClick = onDelete,
                                enabled = !serverBusy,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(2.dp))
                                Text("Delete", maxLines = 1)
                            }
                        }
                        else -> {
                            Button(
                                onClick = onDownload,
                                contentPadding = compactPadding,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp),
                            ) { Text("Download", maxLines = 1) }
                            if (spec.custom) {
                                TextButton(
                                    onClick = onDelete,
                                    enabled = !serverBusy,
                                    contentPadding = compactPadding,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(36.dp),
                                ) { Text("Remove", maxLines = 1) }
                            }
                        }
                    }
                }
            }

            if (task != null) {
                Spacer(Modifier.height(6.dp))
                Column(modifier = Modifier.padding(start = 2.dp, end = 4.dp)) {
                    val percent = task.percent
                    if (task.message == null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                when (task.phase) {
                                    DownloadPhase.VERIFYING -> "Verifying checksum…"
                                    else -> "Downloading…"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            if (percent != null) {
                                Text("$percent%", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else {
                        Text(
                            task.message,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    if (percent != null && task.message == null) {
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            task.totalBytes != null -> "${formatBytes(task.bytes)} of ${formatBytes(task.totalBytes)}"
                            task.bytes > 0 -> formatBytes(task.bytes)
                            else -> "Starting…"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (failedTask != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    failedTask.message ?: "Download failed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 2.dp, end = 4.dp),
                )
            }
        }
    }
}

// ---- dialogs ---------------------------------------------------------------

@Composable
private fun SettingsDialog(
    currentPort: Int,
    serverRunning: Boolean,
    version: String,
    checkingUpdates: Boolean,
    onCheckUpdates: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(currentPort.toString()) }
    val parsed = text.trim().toIntOrNull()
    val valid = parsed != null && parsed in 1024..65535
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Version $version",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onCheckUpdates,
                        enabled = !checkingUpdates,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(if (checkingUpdates) "Checking…" else "Check for updates")
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { value -> text = value.filter { it.isDigit() }.take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = text.isNotEmpty() && !valid,
                    supportingText = {
                        Text(
                            when {
                                text.isNotEmpty() && !valid -> "Use a port from 1024 to 65535."
                                serverRunning -> "Stop the server before changing the port."
                                else -> "Lemon MTL connects to this port. Default: 8080."
                            },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let(onSave) }, enabled = valid && !serverRunning) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AddLinkDialog(
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
) {
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add model from link") },
        text = {
            Column {
                Text(
                    "Paste a direct link to a .gguf file. A Hugging Face file link works too; its /blob/ " +
                        "address is converted to the download address.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        error = null
                    },
                    label = { Text("GGUF link") },
                    placeholder = { Text("https://huggingface.co/…/model.gguf") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Adding the link starts the download. A custom model is used as a chat model with the " +
                        "prompt template inside the GGUF; quality depends on the model you choose.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    try {
                        onAdd(url)
                    } catch (problem: IllegalArgumentException) {
                        error = problem.message ?: "That link cannot be used."
                    }
                },
                enabled = url.isNotBlank(),
            ) { Text("Add & download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---- network helper --------------------------------------------------------

/** Finds the phone's IPv4 address on Wi-Fi/Ethernet so another device can connect. */
private fun findWifiIpv4(): String? {
    return try {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
        // Prefer Wi-Fi / Ethernet interfaces; hotspot interfaces (ap/swlan) also work.
        val ordered = interfaces.sortedBy { iface ->
            val name = iface.name.lowercase()
            when {
                name.startsWith("wlan") || name.startsWith("eth") -> 0
                name.startsWith("swlan") || name.startsWith("ap") -> 1
                else -> 2
            }
        }
        for (iface in ordered) {
            if (iface.name.startsWith("rmnet") || iface.name.startsWith("ccmni") || iface.name.startsWith("tun")) continue
            for (address in iface.inetAddresses.toList()) {
                if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                    return address.hostAddress
                }
            }
        }
        null
    } catch (_: Exception) {
        null
    }
}
