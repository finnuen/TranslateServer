package lemon.translateserver.update

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** A newer release found by the launch/manual check. */
data class UpdateInfo(val current: String, val latest: String)

/**
 * Checks GitHub's newest release without an API call, a JSON parser or a rate
 * limit: GET /releases/latest with redirects disabled answers 302 with
 * `Location: https://github.com/finnuen/TranslateServer/releases/tag/<tag>`.
 * A failure is silent by design; callers decide whether to mention it.
 */
object UpdateCheck {
    const val REPO_URL = "https://github.com/finnuen/TranslateServer"
    const val LATEST_URL = "$REPO_URL/releases/latest"
    const val USER_AGENT = "TranslateServer"

    private val redirectClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    /** Reads the tag out of a `/releases/tag/<tag>` Location; null for anything else. */
    fun latestVersionFromLocation(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val clean = location.substringBefore('?').substringBefore('#').trimEnd('/')
        val marker = "/releases/tag/"
        val at = clean.lastIndexOf(marker)
        if (at < 0) return null
        val tag = clean.substring(at + marker.length).trim()
        if (tag.isEmpty() || tag.contains('/')) return null
        return tag.removePrefix("v").ifBlank { null }
    }

    /**
     * One unauthenticated GET to [latestUrl]. Returns the latest tag without a
     * leading `v`, or null on any network error, non-redirect status or
     * unrecognised Location. [latestUrl] and [timeoutMs] are for tests.
     */
    fun latestVersion(
        latestUrl: String = LATEST_URL,
        userAgent: String = USER_AGENT,
        timeoutMs: Long = 0L,
    ): String? {
        return runCatching {
            val client = if (timeoutMs > 0L) {
                redirectClient.newBuilder()
                    .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs + 1_000L, TimeUnit.MILLISECONDS)
                    .build()
            } else {
                redirectClient
            }
            val request = Request.Builder()
                .url(latestUrl)
                .header("User-Agent", userAgent)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code !in 300..399) {
                    null
                } else {
                    latestVersionFromLocation(response.header("Location"))
                }
            }
        }.getOrNull()
    }

    /**
     * Compares the numbers, not the strings: 1.10 is newer than 1.9, and
     * 1.9.1 is newer than 1.9. Missing parts count as zero.
     */
    fun isNewer(latest: String, current: String): Boolean {
        val a = versionParts(latest)
        val b = versionParts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun versionParts(version: String): List<Int> =
        version.trim().removePrefix("v").split('.').map { it.trim().toIntOrNull() ?: 0 }
}
