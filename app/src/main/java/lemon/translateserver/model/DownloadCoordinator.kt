package lemon.translateserver.model

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lemon.translateserver.AppLog
import lemon.translateserver.BuildConfig
import lemon.translateserver.util.formatBytes
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import android.os.StatFs

enum class DownloadPhase { RUNNING, VERIFYING, FAILED }

data class DownloadTask(
    val phase: DownloadPhase,
    val bytes: Long,
    val totalBytes: Long?,
    val message: String? = null,
) {
    val percent: Int? get() = lemon.translateserver.util.percentOf(bytes, totalBytes)
    val active: Boolean get() = phase != DownloadPhase.FAILED
}

/**
 * Downloads GGUF files in the application scope. CoreService keeps the
 * process in the foreground while any task is active.
 *
 * A download writes to `<id>.gguf.part`, resumes with an HTTP Range request
 * after a dropped connection, verifies the built-in SHA-256, and only then
 * renames the file into place. Cancelling keeps the partial file so the next
 * tap on Download picks up where it stopped. Permanent failures keep the
 * partial file too, except a checksum mismatch, which deletes it.
 */
class DownloadCoordinator(
    private val repo: ModelRepository,
    private val log: AppLog,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _tasks = MutableStateFlow<Map<String, DownloadTask>>(emptyMap())
    val tasks: StateFlow<Map<String, DownloadTask>> = _tasks

    private val jobs = ConcurrentHashMap<String, Job>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun isActive(id: String): Boolean = jobs.containsKey(id)

    fun start(spec: ModelSpec) {
        if (jobs.containsKey(spec.id)) return
        if (repo.downloads.value.containsKey(spec.id)) return
        val initial = DownloadTask(
            phase = DownloadPhase.RUNNING,
            bytes = if (repo.partFileFor(spec.id).exists()) repo.partFileFor(spec.id).length() else 0L,
            totalBytes = spec.sizeBytes,
        )
        _tasks.update { it + (spec.id to initial) }
        // LAZY so the job is in the map before it can finish and remove itself.
        val job = scope.launch(start = CoroutineStart.LAZY) { runDownload(spec) }
        jobs[spec.id] = job
        job.invokeOnCompletion { jobs.remove(spec.id, job) }
        job.start()
        log.i("download", "start ${spec.id} (${spec.url})")
    }

    /** Stops an active download but keeps its .part file for a later resume. */
    fun cancel(id: String) {
        jobs.remove(id)?.cancel()
        _tasks.update { it - id }
        log.i("download", "cancel $id")
    }

    fun clearError(id: String) {
        _tasks.update { if (it[id]?.phase == DownloadPhase.FAILED) it - id else it }
    }

    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        _tasks.value = emptyMap()
    }

    /**
     * Stops every active download and waits until its file stream is closed,
     * so the model folder can be moved to phone storage. Partial files stay.
     * Returns the ids that were active; the caller restarts them after the
     * move so they resume from their transferred .part files.
     */
    suspend fun suspendActiveForMigration(): List<String> {
        val activeIds = _tasks.value.filterValues { it.active }.keys.toList()
        val running = jobs.values.toList()
        jobs.clear()
        _tasks.update { current -> current.filterKeys { it !in activeIds } }
        running.forEach { it.cancelAndJoin() }
        log.i("download", "suspended ${activeIds.size} download(s) for storage move")
        return activeIds
    }

    fun shutdown() {
        cancelAll()
    }

    private fun setTask(id: String, task: DownloadTask?) {
        _tasks.update { current ->
            if (task == null) current - id else current + (id to task)
        }
    }

    private suspend fun runDownload(spec: ModelSpec) {
        val id = spec.id
        val part = repo.partFileFor(id)
        val target = repo.fileFor(id)
        val urls = spec.downloadUrls()
        try {
            if (urls.isEmpty()) throw IOException("This model has no download link.")
            checkFreeSpace(spec.sizeBytes, part.length())
            var attempt = 0
            var lastError: Exception? = null
            while (attempt < MAX_ATTEMPTS) {
                val url = urls[attempt % urls.size]
                val source = if (urls.size > 1) " (source ${(attempt % urls.size) + 1}/${urls.size})" else ""
                try {
                    downloadOnce(spec, part, url)
                    if (spec.sha256 != null) verifySha256(id, part, spec.sha256)
                    lastError = null
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (space: InsufficientSpaceException) {
                    throw IOException(space.message)
                } catch (error: Exception) {
                    lastError = error
                    attempt++
                    if (attempt >= MAX_ATTEMPTS) break
                    log.w("download", "$id attempt $attempt failed$source: ${error.message}; retrying")
                    setTask(
                        id,
                        DownloadTask(
                            phase = DownloadPhase.RUNNING,
                            bytes = if (part.exists()) part.length() else 0L,
                            totalBytes = spec.sizeBytes,
                            message = when (error) {
                                is ChecksumFailure -> "Checksum mismatch — retrying (${attempt + 1}/$MAX_ATTEMPTS)…"
                                else -> "Connection problem — retrying (${attempt + 1}/$MAX_ATTEMPTS)…"
                            },
                        ),
                    )
                    if (error !is ChecksumFailure) delay(1500L * attempt)
                }
            }
            if (lastError != null) throw lastError!!

            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            repo.markDownloaded(
                DownloadedModel(
                    id = id,
                    fileName = spec.fileName,
                    sizeBytes = target.length(),
                    sha256 = spec.sha256,
                    completedAt = System.currentTimeMillis(),
                ),
            )
            setTask(id, null)
            log.i("download", "finished $id (${target.length()} bytes)")
        } catch (cancelled: CancellationException) {
            setTask(id, null)
            throw cancelled
        } catch (error: Exception) {
            val message = error.message ?: "Download failed."
            setTask(
                id,
                DownloadTask(
                    phase = DownloadPhase.FAILED,
                    bytes = if (part.exists()) part.length() else 0L,
                    totalBytes = spec.sizeBytes,
                    message = message,
                ),
            )
            log.e("download", "$id failed: $message")
        }
    }

    private suspend fun downloadOnce(spec: ModelSpec, part: File, url: String) {
        var existing = if (part.exists()) part.length() else 0L
        if (spec.sizeBytes != null && existing > 0) {
            if (existing == spec.sizeBytes) {
                setTask(spec.id, DownloadTask(DownloadPhase.RUNNING, existing, spec.sizeBytes))
                return
            }
            if (existing > spec.sizeBytes) {
                part.delete()
                existing = 0
            }
        }
        checkFreeSpace(spec.sizeBytes, existing)

        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "TranslateServer/${BuildConfig.APP_VERSION}")
            .header("Accept", "*/*")
        if (existing > 0) builder.header("Range", "bytes=$existing-")
        val call = client.newCall(builder.build())

        // A blocking read otherwise keeps the coroutine alive until the read
        // timeout after Cancel. The watcher closes the call the moment the job
        // is cancelled, which unblocks that read at once.
        coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    val code = response.code
                    if (code == 416 && existing > 0) {
                        // The server would not resume this file; start over.
                        part.delete()
                        throw IOException("The server rejected resuming the partial file; restarting.")
                    }
                    if (code !in 200..299) {
                        val detail = runCatching { response.body?.string()?.take(200)?.trim() }.getOrNull().orEmpty()
                        throw IOException("HTTP $code" + if (detail.isNullOrBlank()) "" else ": $detail")
                    }
                    val append = code == 206 && existing > 0
                    val start = if (append) existing else 0L
                    val body = response.body ?: throw IOException("The server returned an empty response.")
                    val contentLength = body.contentLength().takeIf { it > 0 }
                    val total = when {
                        append -> parseContentRangeTotal(response.header("Content-Range"))
                            ?: spec.sizeBytes
                            ?: contentLength?.let { start + it }
                        else -> contentLength ?: spec.sizeBytes
                    } ?: spec.sizeBytes

                    checkFreeSpace(total, start)
                    setTask(spec.id, DownloadTask(DownloadPhase.RUNNING, start, total))

                    var written = start
                    var lastUpdate = 0L
                    FileOutputStream(part, append).use { output ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                written += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastUpdate >= 200) {
                                    setTask(spec.id, DownloadTask(DownloadPhase.RUNNING, written, total))
                                    lastUpdate = now
                                }
                            }
                        }
                        output.flush()
                    }
                    setTask(spec.id, DownloadTask(DownloadPhase.RUNNING, written, total))
                    if (total != null && written < total) {
                        throw IOException("Connection closed early (${formatBytes(written)} of ${formatBytes(total)}).")
                    }
                }
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun verifySha256(id: String, part: File, expected: String) {
        val total = part.length()
        setTask(id, DownloadTask(DownloadPhase.VERIFYING, 0L, total))
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var lastUpdate = 0L
        FileInputStream(part).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                done += read
                val now = SystemClock.elapsedRealtime()
                if (now - lastUpdate >= 250) {
                    setTask(id, DownloadTask(DownloadPhase.VERIFYING, done, total))
                    lastUpdate = now
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) {
            part.delete()
            throw ChecksumFailure("Checksum mismatch. The download was corrupt and was removed; download it again.")
        }
        log.i("download", "$id checksum ok")
    }

    private fun checkFreeSpace(total: Long?, existing: Long) {
        if (total == null) return
        val remaining = (total - existing).coerceAtLeast(0L)
        val needed = remaining + SLACK_BYTES
        val stats = StatFs(repo.modelsDir.absolutePath)
        val available = stats.availableBytes
        if (needed > available) {
            throw InsufficientSpaceException(
                "Not enough free space: need about ${formatBytes(needed)}, " +
                    "but only ${formatBytes(available)} is available.",
            )
        }
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header == null) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private class InsufficientSpaceException(message: String) : IOException(message)
    private class ChecksumFailure(message: String) : IOException(message)

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val SLACK_BYTES = 80L * 1024 * 1024
    }
}
