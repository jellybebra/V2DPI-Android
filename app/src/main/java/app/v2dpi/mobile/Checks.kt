package app.v2dpi.mobile

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import java.net.InetAddress
import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class Target(val service: String, val title: String, val host: String, val path: String = "/")

// Use the mobile page directly. A fast redirect to a blocked page tells us
// nothing about the destination and must not be reported as a successful test.
val targets = listOf(
    Target("youtube", "YouTube", "m.youtube.com"),
    Target("discord", "Discord", "discord.com"),
    Target("twitter", "X / Twitter", "x.com"),
    Target("instagram", "Instagram", "www.instagram.com", "/accounts/login/"),
    Target("facebook", "Facebook", "m.facebook.com"),
    Target("soundcloud", "SoundCloud", "m.soundcloud.com"),
    Target("github", "GitHub", "github.com"),
)

data class Result(
    val stage: String, val millis: Long, val code: Int? = null,
    val bytes: Int = 0, val stalled: Boolean = false,
) {
    val ok get() = stage == "HTTP" && code in 200..299 && !stalled && bytes > 0
    val brief: String get() = when {
        stalled -> "Обрыв"
        ok -> "$millis мс"
        code != null -> "HTTP $code"
        else -> stage
    }
    val message: String get() = when {
        stalled -> "Получено ${dataSize(bytes.toLong())}, затем передача прервалась"
        ok -> "HTTP $code · $millis мс"
        code in 300..399 -> "Сайт вернул HTTP $code. Конечная страница не проверена."
        code != null -> "Сайт ответил HTTP $code"
        stage == "DNS" -> "Не удалось получить адрес"
        stage == "TCP" -> "Нет соединения с сайтом"
        stage == "TLS" -> "Не удалось установить TLS"
        else -> "Нет ответа от сайта"
    }
}

data class Checks(
    val off: Map<String, Result> = emptyMap(),
    val on: Map<String, Result> = emptyMap(),
    val running: Boolean? = null,
    val problem: String? = null,
)

// The synchronous resolver can outlive the entire check on a broken upstream.
// Bind each query to exactly the same network as the subsequent TLS socket.
internal suspend fun resolveAddresses(network: Network, host: String): List<InetAddress> =
    withTimeoutOrNull(3000L) {
        suspendCancellableCoroutine { continuation ->
            val cancel = CancellationSignal()
            continuation.invokeOnCancellation { cancel.cancel() }
            DnsResolver.getInstance().query(network, host, DnsResolver.TYPE_A,
                DnsResolver.FLAG_NO_CACHE_LOOKUP,
                Dispatchers.IO.asExecutor(), cancel, object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        continuation.resume(answer.filter { it.address.size == 4 && rcode == 0 })
                    }
                    override fun onError(error: DnsResolver.DnsException) = continuation.resume(emptyList())
                })
        }
    }.orEmpty()

// A new connection on the selected Android network, without browser cookies,
// credentials or redirections. Test the response body too, up to 32 KiB.
suspend fun checkHost(target: Target, network: Network): Result {
    val began = SystemClock.elapsedRealtime()
    fun elapsed() = SystemClock.elapsedRealtime() - began
    fun budget() = (6500 - elapsed()).toInt().also { if (it <= 0) throw SocketTimeoutException() }
    var stage = "DNS"
    var bytes = 0
    var code: Int? = null
    try {
        val address = resolveAddresses(network, target.host).firstOrNull() ?: return Result(stage, elapsed())
        stage = "TCP"
        network.socketFactory.createSocket().use { raw ->
            raw.connect(InetSocketAddress(address, 443), minOf(budget(), 3600))
            stage = "TLS"
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(raw, target.host, 443, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.soTimeout = minOf(budget(), 4200)
                tls.startHandshake()
                stage = "HTTP"
                val request = "GET ${target.path} HTTP/1.1\r\nHost: ${target.host}\r\n" +
                    "User-Agent: Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; Mobile) " +
                    "V2DPI/${BuildConfig.VERSION_NAME}\r\n" +
                    "Accept: */*\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n"
                tls.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                val sample = ByteArray(32 * 1024)
                val input = tls.inputStream
                while (bytes < sample.size) {
                    tls.soTimeout = minOf(budget(), 3000)
                    val read = input.read(sample, bytes, sample.size - bytes)
                    if (read < 0) break
                    bytes += read
                    if (bytes >= 12 && code == null) {
                        val status = String(sample, 0, 12, Charsets.US_ASCII)
                        if (!status.startsWith("HTTP/1.")) break
                        code = status.substring(9).toIntOrNull()
                    }
                }
                val header = String(sample, 0, bytes, Charsets.ISO_8859_1)
                val split = header.indexOf("\r\n\r\n")
                val expected = Regex("(?im)^content-length: *([0-9]+)").find(header.substringBefore("\r\n\r\n"))
                    ?.groupValues?.get(1)?.toLongOrNull()
                val truncated = split < 0 || bytes < sample.size && (
                    expected != null && bytes - split - 4 < expected ||
                    header.substringBefore("\r\n\r\n").contains("transfer-encoding: chunked", true) &&
                        !header.endsWith("0\r\n\r\n"))
                return Result(stage, elapsed(), code, bytes, truncated && bytes > 0)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return Result(stage, elapsed(), code, bytes, bytes > 0)
    }
}
