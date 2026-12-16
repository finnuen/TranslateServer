package lemon.translateserver

import android.app.Application
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import lemon.translateserver.model.DownloadCoordinator
import lemon.translateserver.model.ModelRepository
import lemon.translateserver.server.ServerMetrics
import lemon.translateserver.service.ServerState
import lemon.translateserver.storage.StorageAccess
import java.io.File

/**
 * Process-wide state. The UI and CoreService share these objects, so the
 * service has no binder and the UI always reads the same repository the
 * service writes.
 */
class App : Application() {
    lateinit var log: AppLog
        private set
    lateinit var repository: ModelRepository
        private set
    lateinit var downloads: DownloadCoordinator
        private set

    /** The server's state; written only by CoreService (plus failure resets). */
    val serverState = MutableStateFlow<ServerState>(ServerState.Stopped)

    /**
     * Token speeds of the requests handled by the server. OpenAiServer resets
     * it when it starts listening; the UI and the notification observe it.
     */
    val metrics = ServerMetrics()

    /** The silent update check runs once per process launch, not on rotation. */
    var launchUpdateChecked: Boolean = false

    /** The "save models on phone storage" ask opens once per process launch. */
    var storagePromptShown: Boolean = false

    data class StorageSyncResult(
        val activated: Boolean,
        val movedFiles: Int,
        val failedFiles: List<String>,
        val resumedDownloadIds: List<String>,
        val error: String?,
    )

    /**
     * After file access is granted: pause active downloads, move every model
     * file from app storage to Phone storage/Translate Server/Models, and
     * hand back the ids to restart in the new folder. Safe to call on every
     * resume — no access or already on phone storage is a no-op.
     */
    suspend fun syncStorageAccess(): StorageSyncResult = withContext(Dispatchers.IO) {
        if (repository.sharedStorage.value || !StorageAccess.hasAccess(this@App)) {
            StorageSyncResult(false, 0, emptyList(), emptyList(), null)
        } else {
            val active = downloads.suspendActiveForMigration()
            val activation = repository.activateSharedStorage()
            StorageSyncResult(
                activated = activation.activated,
                movedFiles = activation.movedFiles,
                failedFiles = activation.failedFiles,
                resumedDownloadIds = active,
                error = activation.error,
            )
        }
    }

    private val prefs by lazy { getSharedPreferences("translate_server", Context.MODE_PRIVATE) }

    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    /** True between a user-requested start and a stop or a load failure. */
    var wantServer: Boolean
        get() = prefs.getBoolean(KEY_WANT_SERVER, false)
        set(value) = prefs.edit().putBoolean(KEY_WANT_SERVER, value).apply()

    override fun onCreate() {
        super.onCreate()
        instance = this
        log = AppLog(File(filesDir, "logs"))
        repository = ModelRepository(this)
        downloads = DownloadCoordinator(repository, log)
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val KEY_PORT = "port"
        private const val KEY_WANT_SERVER = "want_server"
        lateinit var instance: App
            private set

        fun from(context: Context): App = context.applicationContext as App
    }
}
