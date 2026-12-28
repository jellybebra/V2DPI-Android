package app.v2dpi.mobile

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class UpdatesTest {
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val release = AndroidRelease("0.1.12", digest, 3)
    private fun metadata() = JSONObject().put("tag_name", "v0.1.12")
        .put("draft", false).put("prerelease", false)
        .put("assets", JSONArray().put(JSONObject().put("name", "SHA256SUMS"))
            .put(JSONObject().put("state", "uploaded").put("digest", "sha256:$digest")
                .put("name", release.filename).put("browser_download_url", release.url).put("size", 3)))

    @Test fun onlyNewStableVersions() {
        assertTrue(release.newerThan("0.1.9"))
        assertTrue(AndroidRelease("1.0.0", digest, null).newerThan("0.99.99"))
        assertFalse(release.newerThan("0.1.12"))
        assertFalse(release.newerThan("0.1.101"))
        assertFalse(release.newerThan("0.2.0"))
        for (invalid in listOf("0.01.12", "v0.1.12", "0.1.12-beta", "0.1", "3.2.1/..", "3.2.0\n", "9.0.9999999999")) {
            assertThrows(InvalidRelease::class.java) { AndroidRelease(invalid, digest, null) }
        }
        assertEquals(release, AndroidRelease.fromApi(metadata().toString()))
        assertEquals(release, AndroidRelease.decode(release.encode()))
        assertEquals(release.copy(size = null), AndroidRelease.decode(release.copy(size = null).encode()))
    }

    @Test fun rejectUnexpectedReleaseAssets() {
        val changes = listOf<(JSONObject) -> Unit>(
            { it.put("prerelease", true) }, { it.put("draft", true) }, { it.put("tag_name", "v1.1.12") },
            { it.getJSONArray("assets").put(it.getJSONArray("assets").getJSONObject(1)) },
            { it.getJSONArray("assets").getJSONObject(1).put("browser_download_url", release.url + "?token=bad") },
            { it.getJSONArray("assets").getJSONObject(1).put("name", "v2dpi-debug.apk") },
            { it.getJSONArray("assets").getJSONObject(1).put("state", "open") },
            { it.getJSONArray("assets").getJSONObject(1).put("digest", "sha256:0000") },
            { it.getJSONArray("assets").getJSONObject(1).put("size", 0) },
            { it.getJSONArray("assets").getJSONObject(1).put("size", 120_000_000) },
        )
        for (change in changes) assertThrows(InvalidRelease::class.java) {
            AndroidRelease.fromApi(metadata().also(change).toString())
        }
    }

    @Test fun parseOnlyCanonicalChecksumLines() {
        val line = "$digest  ${release.filename}\n"
        assertEquals(release.copy(size = null), AndroidRelease.fromChecksums(line + "$digest  source.zip\n"))
        for (bad in listOf(line + line, line.replace("V2DPI", "../V2DPI"), line.replace("arm64", "debug"),
            line.replace("  ", " https://example.org/"), "bad  ${release.filename}")) {
            assertThrows(InvalidRelease::class.java) { AndroidRelease.fromChecksums(bad) }
        }
    }

    @Test fun restrictRedirectsToHttpsReleaseHosts() {
        for (good in listOf(release.url, "https://api.github.com/repos/a/b", "https://release-assets.githubusercontent.com/a?sig=x"))
            assertTrue(releaseHost(URI(good)))
        for (bad in listOf("http://github.com/x", "https://github.com.evil.example/a", "file:///x", "https://127.0.0.1/a",
            "https://user@github.com/a", "https://github.com:8080/a", "https://github.com@other.example", "/foo"))
            assertFalse(releaseHost(URI(bad)))
    }

    @Test fun verifyLengthAndDigestWithOrWithoutContentLength() {
        for (file in listOf(release, release.copy(size = null))) {
            for (length in listOf(3L, -1L)) {
                val out = ByteArrayOutputStream()
                var progress = 0L
                runBlocking { copyRelease("abc".byteInputStream(), out, file, length) { n, _ -> progress = n } }
                assertEquals(3L, progress)
                assertEquals("abc", out.toString("UTF-8"))
            }
            for ((bytes, length) in listOf("abd" to 3L, "ab" to 3L, "abcd" to -1L, "abc" to 4L, "" to 0L, "abc" to 999_999_999L)) {
                assertThrows(InvalidRelease::class.java) {
                    runBlocking { copyRelease(bytes.byteInputStream(), null, file, length) { _, _ -> } }
                }
            }
        }
    }

    @Test fun requireExactPackageSignatureAndMonotoneBuildCode() {
        val signer = byteArrayOf(1, 2, 3)
        fun candidate(id: String = "app.v2dpi.mobile", code: Long = 13, key: ByteArray? = signer, name: String? = "0.1.12") =
            validatePackage("app.v2dpi.mobile", 12L, signer, release, id, code, name, key)
        candidate()
        assertThrows(InvalidRelease::class.java) { candidate(id = "app.v2dpi.mobile.debug") }
        assertThrows(InvalidRelease::class.java) { candidate(code = 12) }
        assertThrows(InvalidRelease::class.java) { candidate(code = 2) }
        assertThrows(InvalidRelease::class.java) { candidate(key = byteArrayOf(4)) }
        assertThrows(InvalidRelease::class.java) { candidate(key = null) }
        assertThrows(InvalidRelease::class.java) { candidate(name = "0.1.13") }
    }

    @Test fun dailyScheduleAndMeteredNetwork() {
        assertTrue(isDue(0, 1000))
        assertTrue(isDue(20, 10))
        assertFalse(isDue(100, DAY_MS + 99))
        assertTrue(isDue(100, DAY_MS + 100))
        val s = UpdateStatus(true, true, 0, release)
        assertTrue(canPrefetch(s, true))
        assertFalse(canPrefetch(s, false))
        for (off in listOf(s.copy(ready = true), s.copy(release = null), s.copy(prefetch = false), s.copy(automatic = false)))
            assertFalse(canPrefetch(off, true))
    }

    @Test fun rateLimitFallsBackToChecksumsAndRedirects() = runBlocking {
        val seen = mutableListOf<String>()
        val client = GitHubRelease { url ->
            seen.add(url.toString())
            when (seen.size) {
                1 -> Reply(url, 403)
                2 -> Reply(url, 302, location = "https://release-assets.githubusercontent.com/checks")
                else -> Reply(url, 200, "$digest  ${release.filename}")
            }
        }
        assertEquals(release.copy(size = null), client.latest())
        assertEquals("$RELEASES/latest/download/SHA256SUMS", seen[1])
        assertEquals(3, seen.size)
    }

    @Test fun neverFollowExternalRedirectOrOversizedManifest() {
        for (redirect in listOf(false, true)) {
            var count = 0
            val client = GitHubRelease { url ->
                count++
                if (redirect) Reply(url, 302, location = "https://example.org/fake")
                else Reply(url, 200, "x".repeat(600_000))
            }
            assertThrows(InvalidRelease::class.java) { runBlocking { client.latest() } }
            assertEquals(1, count)
        }
    }

    @Test fun catalogUsesOnlyThePinnedDesktopAssetAndTrustedHttpsRedirects() = runBlocking {
        val calls = mutableListOf<String>()
        val client = GitHubRelease { url ->
            calls.add(url.toString())
            if (calls.size == 1) Reply(url, 302, location = "https://release-assets.githubusercontent.com/asset")
            else Reply(url, 200, "signed envelope")
        }
        assertArrayEquals("signed envelope".toByteArray(), client.catalog())
        assertEquals(listOf("https://github.com/jellybebra/V2DPI/releases/download/profiles-v3/catalog.json",
            "https://release-assets.githubusercontent.com/asset"), calls)
        for (unsafe in listOf("https://github.com.example.org/catalog", "http://github.com/catalog",
            "https://user@github.com/catalog")) {
            assertThrows(InvalidRelease::class.java) {
                runBlocking { GitHubRelease { Reply(it, 302, location = unsafe) }.catalog() }
            }
        }
        assertThrows(InvalidRelease::class.java) {
            runBlocking { GitHubRelease { Reply(it, 200, "a".repeat(CATALOG_LIMIT + 1)) }.catalog() }
        }
        Unit
    }

    private class Reply(url: URL, val status: Int, val body: String = "", val location: String? = null) :
        HttpsURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream() = body.byteInputStream()
        override fun getHeaderField(name: String?): String? = if (name == "Location") location else null
        override fun getCipherSuite(): String = throw IOException()
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = throw IOException()
    }
}
