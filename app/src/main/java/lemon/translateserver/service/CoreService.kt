package lemon.translateserver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lemon.translateserver.App
import lemon.translateserver.BuildConfig
import lemon.translateserver.MainActivity
import lemon.translateserver.R
import lemon.translateserver.llm.LlamaEngine
import lemon.translateserver.model.DownloadPhase
import lemon.translateserver.model.DownloadTask
import lemon.translateserver.model.ModelSize
import lemon.translateserver.model.ModelSpec
import lemon.translateserver.server.OpenAiServer
import lemon.translateserver.util.deviceTotalRamBytes
import lemon.translateserver.util.formatBytes
import lemon.translateserver.util.formatRate
import java.net.BindException

/**
 * One foreground service for everything that must outlive the window:
 *  - the local OpenAI-compatible server (the loaded model lives here), and
 *  - model downloads.
 *
 * It binds no interface. The UI starts it with an Intent action and observes
 * App.serverState and App.downloads.tasks. The notification carries Stop
 * actions so the user can shut either down without opening the app.
 *
 * Order on start: foreground notification first (within Android's 5 second
 * deadline), then the requested action. Model loading happens on an IO thread
 * with a generation counter: stopping while a load is in flight bumps the
 * counter, so the stale load closes its engine instead of publishing it.
 */
class CoreService : Service() {

    private lateinit var app: App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()

    private var engine: LlamaEngine? = null
    private var server: OpenAiServer? = null
    private var serverJob: Job? = null
    private var serverGeneration = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var foregroundStarted = false
    private var commandHandled = false
    private var destroyed = false
    private var lastNotifyAt = 0L
    private var lastActiveCount = -1

    override fun onCreate() {
        super.onCreate()
        app = App.from(this)
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Server and downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the local translation server and model downloads running."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        scope.launch {
            app.downloads.tasks.collectLatest { tasks ->
                if (destroyed) return@collectLatest
                val activeCount = tasks.values.count { it.active }
                val now = SystemClock.elapsedRealtime()
                if (activeCount != lastActiveCount || now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
                    lastActiveCount = activeCount
                    // The condition above already throttled; force the call
                    // because a non-forced one would see lastNotifyAt == now
                    // and skip this download progress update.
                    updateNotification(force = true)
                }
                maybeStopIfIdle()
            }
        }
        // Live and finished token speeds: keep the notification's tok/s text
        // current while a request generates and show the last speed once idle.
        // Live updates are rate-limited in updateNotification; transitions to
        // no live request (finish, cancel, reset) force an immediate update so
        // the final "Last N tok/s" never gets swallowed by the throttle.
        scope.launch {
            combine(app.metrics.live, app.metrics.last, app.metrics.session) { live, _, _ -> live }
                .collect { live ->
                    if (destroyed) return@collect
                    updateNotification(force = live == null)
                }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        app = App.from(this)
        // Every path calls startForeground first: a foreground service that
        // misses the 5 second deadline is killed by the system with a crash.
        ensureForeground()
        commandHandled = true
        when (intent?.action) {
            ACTION_START_SERVER -> requestStartServer()
            ACTION_STOP_SERVER -> stopServer()
            ACTION_DOWNLOAD -> {
                val id = intent.getStringExtra(EXTRA_MODEL_ID)
                val spec = id?.let { app.repository.spec(it) }
                if (spec != null && spec.url.isNotBlank() && !app.repository.isReady(spec)) {
                    app.downloads.start(spec)
                }
                updateNotification(force = true)
                maybeStopIfIdle()
            }
            ACTION_CANCEL_DOWNLOAD -> {
                intent.getStringExtra(EXTRA_MODEL_ID)?.let { app.downloads.cancel(it) }
                updateNotification(force = true)
                maybeStopIfIdle()
            }
            ACTION_STOP_DOWNLOADS -> {
                app.downloads.cancelAll()
                updateNotification(force = true)
                maybeStopIfIdle()
            }
            null -> {
                // Restarted by the system after being killed: resume the
                // server if it was meant to be running.
                if (app.wantServer) requestStartServer() else maybeStopIfIdle()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        cleanupServer(clearWant = false)
        app.downloads.cancelAll()
        app.serverState.value = if (app.serverState.value is ServerState.Failed) {
            app.serverState.value
        } else {
            ServerState.Stopped
        }
        foregroundStarted = false
        super.onDestroy()
    }

    // ---- server lifecycle --------------------------------------------------

    private fun requestStartServer() {
        if (destroyed) return
        val activeId = app.repository.activeId.value
        val spec = activeId?.let { app.repository.spec(it) }
        val modelFile = spec?.let { app.repository.loadFileFor(it) }
        if (spec == null || modelFile == null || !modelFile.isFile) {
            synchronized(lock) {
                app.wantServer = false
                app.serverState.value = ServerState.Failed("Download or add a model, select it, then start the server.")
            }
            updateNotification(force = true)
            maybeStopIfIdle()
            return
        }
        // Hard guard before touching the model file: a file that cannot fit
        // in physical RAM would thrash storage/OOM. The UI warned when it was
        // selected; here it fails fast and safely instead of loading.
        val modelBytes = app.repository.onDiskBytes(spec) ?: modelFile.length()
        val totalRam = deviceTotalRamBytes(this)
        if (ModelSize.cannotPossiblyFit(modelBytes, totalRam)) {
            val message = "This model is too big to load on this phone: " +
                "${formatBytes(modelBytes)} file, ${formatBytes(totalRam)} RAM. " +
                "It would need streaming from storage, which Translate Server does not do. " +
                "Use a smaller model or quant."
            synchronized(lock) {
                app.wantServer = false
                app.serverState.value = ServerState.Failed(message)
            }
            app.log.w("service", "refused oversized model ${spec.id}: ${formatBytes(modelBytes)} vs ${formatBytes(totalRam)} RAM")
            updateNotification(force = true)
            maybeStopIfIdle()
            return
        }
        val port = app.port
        var generation = 0
        synchronized(lock) {
            if (app.serverState.value is ServerState.Running || app.serverState.value is ServerState.Loading) return
            generation = ++serverGeneration
            app.wantServer = true
            app.serverState.value = ServerState.Loading(spec.id)
        }
        updateNotification(force = true)
        app.log.i("service", "loading ${spec.id} for port $port")

        serverJob = scope.launch {
            var loaded: LlamaEngine? = null
            var started = false
            var failure: String? = null
            try {
                // NonCancellable: a cancelled withContext would discard the
                // loaded engine without closing it. Loading finishes, then the
                // generation check below either uses or closes it.
                val loadedEngine = withContext(NonCancellable + Dispatchers.IO) {
                    LlamaEngine.load(spec.id, spec.kind, modelFile.absolutePath)
                }
                loaded = loadedEngine
                synchronized(lock) {
                    if (!destroyed && generation == serverGeneration) {
                        try {
                            val srv = OpenAiServer(
                                port = port,
                                engineProvider = { synchronized(lock) { engine } },
                                log = { message -> app.log.i("http", message) },
                                metrics = app.metrics,
                            )
                            srv.start()
                            engine = loadedEngine
                            server = srv
                            loaded = null // ownership moved to the service's engine field
                            acquireLocksLocked()
                            app.serverState.value = ServerState.Running(spec.id, port, System.currentTimeMillis())
                            started = true
                            app.log.i("service", "server running: ${spec.id} on port $port")
                        } catch (error: Exception) {
                            failure = when (error) {
                                is BindException -> "Port $port is already in use. Pick another port in Settings."
                                else -> error.message ?: "The server could not start on port $port."
                            }
                        }
                    }
                }
                if (!started) {
                    runCatching { loaded?.close() }
                    loaded = null
                    synchronized(lock) {
                        if (generation == serverGeneration && !destroyed) {
                            app.wantServer = false
                            app.serverState.value = ServerState.Failed(failure ?: "Server start was cancelled.")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                runCatching { loaded?.close() }
                throw cancelled
            } catch (error: Exception) {
                runCatching { loaded?.close() }
                synchronized(lock) {
                    if (generation == serverGeneration && !destroyed) {
                        app.wantServer = false
                        app.serverState.value = ServerState.Failed(error.message ?: "The model could not be loaded.")
                        app.log.e("service", "model load failed: ${error.message}")
                    }
                }
            } finally {
                if (!destroyed) {
                    updateNotification(force = true)
                    maybeStopIfIdle()
                }
            }
        }
    }

    private fun stopServer() {
        cleanupServer(clearWant = true)
        updateNotification(force = true)
        maybeStopIfIdle()
    }

    /**
     * Stops accepting requests, closes the engine and releases the wake locks.
     * Bumping the generation before taking the references makes any in-flight
     * load notice that its result is stale and close it.
     */
    private fun cleanupServer(clearWant: Boolean) {
        var srv: OpenAiServer? = null
        var eng: LlamaEngine? = null
        synchronized(lock) {
            serverGeneration++
            if (clearWant) app.wantServer = false
            srv = server
            server = null
            eng = engine
            engine = null
            releaseLocksLocked()
            if (clearWant || app.serverState.value is ServerState.Running) {
                app.serverState.value = ServerState.Stopped
            } else if (app.serverState.value is ServerState.Loading) {
                app.serverState.value = ServerState.Stopped
            }
        }
        serverJob?.cancel()
        serverJob = null
        if (srv != null || eng != null) {
            // Closing the listening socket is quick and frees the port for an
            // immediate restart, so it happens here.
            runCatching { srv?.stop() }
            app.log.i("service", "server stopped")
            // Closing the engine waits for an in-flight generation to release
            // its lock, so it must never run on the main thread (Stop would
            // freeze the UI for the rest of a slow page).
            if (eng != null) {
                val toClose = eng
                Thread({ runCatching { toClose?.close() } }, "engine-close").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun acquireLocksLocked() {
        if (wakeLock == null) {
            val power = getSystemService(PowerManager::class.java)
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TranslateServer:server").apply {
                setReferenceCounted(false)
            }
        }
        if (!wakeLock!!.isHeld) wakeLock!!.acquire()

        // Keep Wi-Fi awake while serving so a request from Lemon MTL on
        // another device does not stall when the screen turns off.
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TranslateServer:wifi")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) {
            runCatching { wifiLock?.acquire() }
        }
    }

    private fun releaseLocksLocked() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun maybeStopIfIdle() {
        if (destroyed || !commandHandled) return
        val state = app.serverState.value
        val serverBusy = state is ServerState.Running || state is ServerState.Loading
        val downloadsBusy = app.downloads.tasks.value.values.any { it.active }
        if (!serverBusy && !downloadsBusy) {
            shutdownForeground()
        }
    }

    private fun shutdownForeground() {
        if (!foregroundStarted) {
            stopSelf()
            return
        }
        foregroundStarted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- notification ------------------------------------------------------

    private fun ensureForeground() {
        val notification = buildNotification()
        if (!foregroundStarted) {
            startForeground(NOTIFICATION_ID, notification)
            foregroundStarted = true
            lastNotifyAt = SystemClock.elapsedRealtime()
        }
    }

    private fun updateNotification(force: Boolean = false) {
        if (destroyed || !foregroundStarted) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotifyAt < NOTIFY_INTERVAL_MS) return
        lastNotifyAt = now
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val state = app.serverState.value
        val tasks = app.downloads.tasks.value
        val active = tasks.entries.firstOrNull { it.value.active }

        val title: String
        var text: String
        var progressPercent = 0
        var indeterminate = false
        var showProgress = false

        when {
            state is ServerState.Loading -> {
                title = "Loading model"
                text = modelName(state.modelId)
            }
            state is ServerState.Running -> {
                title = "Server running on port ${state.port}"
                val name = modelName(state.modelId)
                val live = app.metrics.live.value
                val last = app.metrics.last.value
                // Simple on purpose: one speed (live while generating, last
                // finished request while idle) and the model's name. The
                // in-app card carries tokens, prefill, segment and session
                // breakdowns.
                text = when {
                    live != null && live.tokensPerSecond > 0.0 ->
                        "${formatRate(live.tokensPerSecond)} tok/s · $name"
                    live != null -> "Translating… · $name"
                    last != null && last.tokensPerSecond > 0.0 ->
                        "Last ${formatRate(last.tokensPerSecond)} tok/s · $name"
                    else -> name
                }
            }
            active != null -> {
                title = "Downloading model"
                text = ""
            }
            else -> {
                title = "Translate Server"
                text = "Starting…"
            }
        }

        if (active != null) {
            val (id, task) = active
            val name = modelName(id)
            val detail = describeDownload(task)
            text = if (state is ServerState.Running || state is ServerState.Loading) {
                "$text · $name: $detail"
            } else {
                "$name · $detail"
            }
            showProgress = true
            when (task.phase) {
                DownloadPhase.VERIFYING -> {
                    val p = task.percent
                    if (p == null) indeterminate = true else progressPercent = p
                }
                DownloadPhase.RUNNING -> {
                    val p = task.percent
                    if (p == null) indeterminate = true else progressPercent = p
                }
                DownloadPhase.FAILED -> showProgress = false
            }
        } else if (state is ServerState.Loading) {
            indeterminate = true
        }

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (showProgress) builder.setProgress(100, progressPercent, indeterminate)

        val serverActive = state is ServerState.Running || state is ServerState.Loading
        if (serverActive) {
            builder.addAction(
                0,
                "Stop server",
                servicePendingIntent(ACTION_STOP_SERVER, 1),
            )
        }
        if (active != null) {
            builder.addAction(
                0,
                "Stop downloads",
                servicePendingIntent(ACTION_STOP_DOWNLOADS, 2),
            )
        }
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this,
        requestCode,
        Intent(this, CoreService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun modelName(id: String): String = app.repository.spec(id)?.name ?: id

    private fun describeDownload(task: DownloadTask): String {
        val percent = task.percent
        return when (task.phase) {
            DownloadPhase.VERIFYING -> {
                if (percent != null) "Verifying… $percent%" else "Verifying…"
            }
            DownloadPhase.RUNNING -> {
                task.message ?: when {
                    task.totalBytes != null && percent != null ->
                        "$percent% · ${formatBytes(task.bytes)} of ${formatBytes(task.totalBytes)}"
                    task.bytes > 0 -> formatBytes(task.bytes)
                    else -> "Starting…"
                }
            }
            DownloadPhase.FAILED -> task.message ?: "Download failed"
        }
    }

    companion object {
        const val ACTION_START_SERVER = "lemon.translateserver.action.START_SERVER"
        const val ACTION_STOP_SERVER = "lemon.translateserver.action.STOP_SERVER"
        const val ACTION_DOWNLOAD = "lemon.translateserver.action.DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "lemon.translateserver.action.CANCEL_DOWNLOAD"
        const val ACTION_STOP_DOWNLOADS = "lemon.translateserver.action.STOP_DOWNLOADS"
        const val EXTRA_MODEL_ID = "model_id"

        private const val CHANNEL_ID = "server_status"
        private const val NOTIFICATION_ID = 4101
        private const val NOTIFY_INTERVAL_MS = 500L

        fun startServer(context: Context) = send(context, Intent(context, CoreService::class.java).setAction(ACTION_START_SERVER))
        fun stopServer(context: Context) = send(context, Intent(context, CoreService::class.java).setAction(ACTION_STOP_SERVER))
        fun download(context: Context, modelId: String) = send(
            context,
            Intent(context, CoreService::class.java).setAction(ACTION_DOWNLOAD).putExtra(EXTRA_MODEL_ID, modelId),
        )
        fun cancelDownload(context: Context, modelId: String) = send(
            context,
            Intent(context, CoreService::class.java).setAction(ACTION_CANCEL_DOWNLOAD).putExtra(EXTRA_MODEL_ID, modelId),
        )

        private fun send(context: Context, intent: Intent) {
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }
    }
}
