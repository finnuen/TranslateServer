package lemon.translateserver

import lemon.translateserver.update.UpdateCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class UpdateCheckTest {

    @Test fun readsTheTagFromGitHubReleaseLocations() {
        assertEquals(
            "1.4",
            UpdateCheck.latestVersionFromLocation(
                "https://github.com/finnuen/TranslateServer/releases/tag/1.4",
            ),
        )
        // A relative Location and a query string are handled too.
        assertEquals(
            "1.10",
            UpdateCheck.latestVersionFromLocation("/finnuen/TranslateServer/releases/tag/1.10?expanded=true"),
        )
        assertEquals("1.3", UpdateCheck.latestVersionFromLocation("https://github.com/finnuen/TranslateServer/releases/tag/v1.3/"))
        assertNull(UpdateCheck.latestVersionFromLocation(null))
        assertNull(UpdateCheck.latestVersionFromLocation(""))
        assertNull(UpdateCheck.latestVersionFromLocation("https://github.com/finnuen/TranslateServer/releases/latest"))
        assertNull(UpdateCheck.latestVersionFromLocation("https://github.com/finnuen/TranslateServer/releases/tag/"))
        assertNull(UpdateCheck.latestVersionFromLocation("https://github.com/finnuen/TranslateServer/releases/tag/1.3/assets"))
    }

    @Test fun comparesVersionNumbersNotStrings() {
        assertTrue(UpdateCheck.isNewer("1.10", "1.9"))
        assertFalse(UpdateCheck.isNewer("1.9", "1.10"))
        assertTrue(UpdateCheck.isNewer("1.9.1", "1.9"))
        assertTrue(UpdateCheck.isNewer("2.0", "1.99.99"))
        assertTrue(UpdateCheck.isNewer("v1.3", "1.2"))
        assertFalse(UpdateCheck.isNewer("1.3", "1.3.0"))
        assertFalse(UpdateCheck.isNewer("1.2", "1.2"))
        assertFalse(UpdateCheck.isNewer("1.2", "1.2.1"))
        assertFalse(UpdateCheck.isNewer("", "1.0"))
    }

    private fun serve(status: String, headers: String, seen: MutableList<String>): Int {
        val server = ServerSocket(0)
        val port = server.localPort
        Thread {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = input.readLine() ?: break
                        seen.add(line)
                        if (line.isEmpty()) break
                    }
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 $status\r\n$headers\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
            runCatching { server.close() }
        }.apply { isDaemon = true }.start()
        return port
    }

    @Test fun followsNoRedirectButReadsItsLocation() {
        val seen = CopyOnWriteArrayList<String>()
        val port = serve(
            status = "302 Found",
            headers = "Location: https://github.com/finnuen/TranslateServer/releases/tag/1.4\r\n",
            seen = seen,
        )
        val latest = UpdateCheck.latestVersion(
            latestUrl = "http://127.0.0.1:$port/finnuen/TranslateServer/releases/latest",
            userAgent = "TranslateServer/1.2",
        )
        assertEquals("1.4", latest)
        assertEquals("GET /finnuen/TranslateServer/releases/latest HTTP/1.1", seen.first())
        assertTrue(seen.any { it.equals("User-Agent: TranslateServer/1.2", ignoreCase = true) })
    }

    @Test fun aNonRedirectAnswerOrFailureIsNull() {
        val seen = CopyOnWriteArrayList<String>()
        val port = serve(status = "200 OK", headers = "Content-Type: text/html\r\n", seen = seen)
        assertNull(UpdateCheck.latestVersion("http://127.0.0.1:$port/finnuen/TranslateServer/releases/latest"))
        // A closed port is a silent failure, not an exception.
        assertNull(UpdateCheck.latestVersion("http://127.0.0.1:1/releases/latest", timeoutMs = 500L))
    }
}
