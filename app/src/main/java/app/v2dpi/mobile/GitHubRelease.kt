package app.v2dpi.mobile

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val RELEASES = "https://github.com/jellybebra/V2DPI-Android/releases"
internal const val CATALOG_URL = "https://github.com/jellybebra/V2DPI/releases/download/profiles-v3/catalog.json"
internal const val CATALOG_LIMIT = 6_000_000
private const val LATEST = "https://api.github.com/repos/jellybebra/V2DPI-Android/releases/latest"
private const val MAX_APK = 96L * 1024 * 1024
private const val COMPONENT = "(?:0|[1-9][0-9]{0,8})"
private const val VERSION = "$COMPONENT[.]$COMPONENT[.]$COMPONENT"
private val versionPattern = Regex(VERSION)
private val digestPattern = Regex("[0-9a-f]{64}")

internal class InvalidRelease : IOException()

internal data class AndroidRelease(val version: String, val sha256: String, val size: Long?) {
    init {
        if (!versionPattern.matches(version) || !digestPattern.matches(sha256) ||
            (size != null && size !in 1..MAX_APK)) throw InvalidRelease()
    }
    val filename get() = "V2DPI-Android-$version-arm64.apk"
    val url get() = "$RELEASES/download/v$version/$filename"

    fun newerThan(installed: String): Boolean {
        if (!versionPattern.matches(installed)) return false
        val current = installed.split('.')
        version.split('.').forEachIndexed { index, part ->
            val diff = part.toInt() - current[index].toInt()
            if (diff != 0) return diff > 0
        }
        return false
    }

    fun encode(): String = JSONObject().put("version", version).put("sha256", sha256)
        .put("size", size).toString()

    companion object {
        fun decode(raw: String): AndroidRelease {
            val obj = JSONObject(raw)
            return AndroidRelease(obj.getString("version"), obj.getString("sha256"),
                if (obj.has("size")) obj.getLong("size") else null)
        }

        fun fromApi(raw: String): AndroidRelease {
            val json = JSONObject(raw)
            if (json.getBoolean("draft") || json.getBoolean("prerelease")) throw InvalidRelease()
            val tag = json.getString("tag_name")
            if (!tag.startsWith('v')) throw InvalidRelease()
            val version = tag.drop(1)
            val assets = json.getJSONArray("assets")
            val file = (0 until assets.length()).map { assets.getJSONObject(it) }
                .singleOrNull { it.optString("name") == "V2DPI-Android-$version-arm64.apk" }
                ?: throw InvalidRelease()
            val digest = file.getString("digest")
            if (file.getString("state") != "uploaded" || !digest.startsWith("sha256:")) throw InvalidRelease()
            val release = AndroidRelease(version, digest.removePrefix("sha256:"), file.getLong("size"))
            if (file.getString("browser_download_url") != release.url) throw InvalidRelease()
            return release
        }

        // The unversioned checksum asset also works when the anonymous API is rate-limited.
        fun fromChecksums(raw: String): AndroidRelease {
            val line = Regex("([a-f0-9]{64}) [ *]V2DPI-Android-($VERSION)-arm64[.]apk")
            val values = raw.lineSequence().mapNotNull { line.matchEntire(it)?.groupValues }
                .singleOrNull() ?: throw InvalidRelease()
            return AndroidRelease(values[2], values[1], null)
        }
    }
}

internal fun releaseHost(uri: URI): Boolean = uri.scheme == "https" && uri.rawUserInfo == null &&
    uri.port in listOf(-1, 443) && uri.rawFragment == null &&
    uri.host in setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal suspend fun copyRelease(input: InputStream, output: OutputStream?, file: AndroidRelease,
                                 length: Long, progress: (Long, Long?) -> Unit) {
    val total = file.size ?: length.takeIf { it > 0 }
    if (length == 0L || length > MAX_APK || (length > 0 && length != total)) throw InvalidRelease()
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var received = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n < 0) break
        received += n
        if (received > (total ?: MAX_APK)) throw InvalidRelease()
        digest.update(buffer, 0, n)
        output?.write(buffer, 0, n)
        progress(received, total)
    }
    if (received == 0L || (total != null && received != total) ||
        digest.digest().joinToString("") { "%02x".format(it) } != file.sha256) throw InvalidRelease()
}

internal class GitHubRelease(private val connection: (URL) -> HttpsURLConnection = {
    it.openConnection() as HttpsURLConnection
}) {
    private suspend fun <T> read(url: String, consume: suspend (InputStream, Long) -> T): T {
        var uri = URI(url)
        repeat(5) {
            currentCoroutineContext().ensureActive()
            if (!releaseHost(uri)) throw InvalidRelease()
            val http = connection(uri.toURL()).apply {
                connectTimeout = 12_000
                readTimeout = 24_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "V2DPI-Android")
                setRequestProperty("Accept-Encoding", "identity")
            }
            try {
                when (http.responseCode) {
                    301, 302, 303, 307, 308 ->
                        uri = uri.resolve(http.getHeaderField("Location") ?: throw InvalidRelease())
                    200 -> return http.inputStream.use { consume(it, http.contentLengthLong) }
                    else -> throw IOException()
                }
            } finally { http.disconnect() }
        }
        throw InvalidRelease()
    }

    private suspend fun bytes(url: String, limit: Int): ByteArray = read(url) { input, length ->
        if (length > limit) throw InvalidRelease()
        val data = ByteArrayOutputStream()
        val bytes = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(bytes)
            if (n < 0) break
            if (data.size() + n > limit) throw InvalidRelease()
            data.write(bytes, 0, n)
        }
        if (data.size() == 0 || (length >= 0 && length != data.size().toLong())) throw InvalidRelease()
        data.toByteArray()
    }

    private suspend fun metadata(url: String, limit: Int) = bytes(url, limit).toString(Charsets.UTF_8)

    suspend fun catalog(): ByteArray = bytes(CATALOG_URL, CATALOG_LIMIT)

    suspend fun latest(): AndroidRelease {
        val raw = try { metadata(LATEST, 512 * 1024) }
        catch (e: InvalidRelease) { throw e }
        catch (_: IOException) {
            return AndroidRelease.fromChecksums(metadata("$RELEASES/latest/download/SHA256SUMS", 16 * 1024))
        }
        return AndroidRelease.fromApi(raw)
    }

    suspend fun download(file: AndroidRelease, output: OutputStream, progress: (Long, Long?) -> Unit) {
        read(file.url) { source, length -> copyRelease(source, output, file, length, progress) }
    }
}
