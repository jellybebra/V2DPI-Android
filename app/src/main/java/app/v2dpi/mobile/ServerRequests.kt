package app.v2dpi.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.system.Os
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.DataInputStream
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import kotlin.concurrent.thread

internal fun Context.startEngine(mode: String): Process {
    val native = File(applicationInfo.nativeLibraryDir, "libv2dpi.so")
    val p = ProcessBuilder(native.path, mode).directory(cacheDir).start()
    thread(name = "engine-stderr", isDaemon = true) {
        runCatching {
            p.errorStream.use { stream ->
                val buffer = ByteArray(2048)
                while (stream.read(buffer) != -1) Unit
            }
        }
    }
    return p
}

// A cancelled screen or an unresponsive provider must not leave an engine behind.
internal suspend fun <T> Context.oneShot(mode: String, timeout: Long, operation: suspend (Process) -> T): T =
    withContext(Dispatchers.IO) {
        val p = startEngine(mode)
        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
            try { delay(timeout) } finally { if (p.isAlive) p.destroyForcibly() }
        }
        try {
            operation(p)
        } finally {
            watchdog.cancel()
            if (p.isAlive) p.destroyForcibly()
            runCatching { p.outputStream.close() }
            runCatching { p.inputStream.close() }
        }
    }

private fun InputStream.header(): String = buildString {
    while (length < 1024) {
        val b = this@header.read()
        if (b == 10) return@buildString
        check(b in 32..126)
        append(b.toChar())
    }
    error("Invalid engine header")
}

suspend fun Context.fetchSubscription(source: Subscription): ServerGroup = withContext(Dispatchers.IO) {
    readSubscription(source, fetchBody(source))
}

suspend fun Context.fetchBody(source: Subscription, publicOnly: Boolean = false, attempt: Int = 0): ByteArray =
    oneShot(if (publicOnly) "public-source" else "subscription", 28000L) { p ->
    val cm = getSystemService(ConnectivityManager::class.java)
    val net = cm.activeNetwork ?: throw LinkError("Нет подключения к сети")
    fun send(text: String) {
        p.outputStream.apply { write((text + "\n").toByteArray()); flush() }
    }
    send(source.url)
    val input = DataInputStream(p.inputStream.buffered())
    var header = input.header()
    while (header.startsWith("RESOLVE ")) {
        val addresses = resolveAddresses(net, header.removePrefix("RESOLVE ")).take(8)
        if (publicOnly && addresses.isEmpty()) throw LinkError("Нет ответа DNS")
        val ordered = if (attempt > 0) addresses.drop(1) + addresses.take(1) else addresses
        send(ordered.joinToString(" ") { it.hostAddress.orEmpty() })
        header = input.header()
    }
    when {
        header.matches(Regex("HTTP [0-9]{3}")) -> throw LinkError(when {
            publicOnly -> header
            header == "HTTP 401" || header == "HTTP 403" -> "Сервер отклонил доступ к подписке ($header)"
            header == "HTTP 404" || header == "HTTP 410" -> "Подписка не найдена ($header)"
            else -> "Не удалось загрузить подписку ($header)"
        })
        publicOnly && header == "FAILED" -> throw LinkError("Ошибка сети")
        header == "SIZE" -> throw LinkError("Подписка больше 4 МБ")
        header == "REDIRECT" -> throw LinkError("Небезопасное перенаправление или слишком много переходов")
        !header.startsWith("DATA ") -> throw LinkError("Не удалось загрузить подписку. Проверьте ссылку и подключение.")
    }
    val size = header.substringAfter(' ').toInt()
    require(size in 0..Subscription.MAX_BYTES)
    ByteArray(size).also { input.readFully(it) }
}

internal fun LocalSocket.handleSockets(bind: (FileDescriptor) -> Boolean) {
    val input = inputStream
    val output = outputStream
    while (input.read() == 'P'.code) {
        val originals = ancillaryFileDescriptors ?: break
        val ok = try {
            runCatching { bind(originals.single()) }.getOrDefault(false)
        } finally { originals.forEach { Os.close(it) } }
        output.write(if (ok) 1 else 0)
    }
}

private suspend fun <T> Context.isolated(mode: String, data: String, timeout: Long = 19000L, read: (BufferedReader) -> T): T {
    val cm = getSystemService(ConnectivityManager::class.java)
    val network = cm.activeNetwork ?: throw LinkError("Нет подключения к сети")
    val vpn = cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    if (vpn && Tunnel.protect == null) throw LinkError("Для проверки отключите другой VPN")
    val bridge = File(cacheDir, "test-${System.nanoTime()}.sock")
    try {
        return oneShot("$mode:${bridge.path}", timeout) { p ->
            p.outputStream.apply { write((data + "\n").toByteArray()); flush() }
            val signals = p.inputStream.bufferedReader()
            check(signals.readLine() == "LISTEN")
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(bridge.path, LocalSocketAddress.Namespace.FILESYSTEM))
                check(socket.peerCredentials.uid == android.os.Process.myUid())
                socket.outputStream.write('B'.code)
                thread(name = "probe-sockets", isDaemon = true) {
                    runCatching {
                        socket.handleSockets { fd ->
                            if (vpn) ParcelFileDescriptor.dup(fd).use { Tunnel.protect?.invoke(it.fd) == true }
                            else { network.bindSocket(fd); true }
                        }
                    }
                }
                read(signals)
            }
        }
    } finally { bridge.delete() }
}

suspend fun Context.probeBatch(nodes: List<Server>, resolver: Resolver, result: (String, Probe) -> Unit) {
    isolated("probe", probeOptions(nodes, resolver), 16000) { signals ->
        val reported = mutableSetOf<Int>()
        while (true) {
            val line = signals.readLine() ?: error("No result")
            if (line == "DONE") break
            val (kind, index, state) = line.split(' ')
            val i = index.toInt()
            check(kind == "CHECK" && i in nodes.indices && reported.add(i))
            result(nodes[i].id, Probe.parse(state, System.currentTimeMillis()))
        }
        check(reported.size == nodes.size)
    }
}

private fun readExits(input: BufferedReader, size: Int, result: (Int, ExitCheck) -> Unit) {
    val seen = mutableSetOf<Int>()
    while (true) {
        val fields = (input.readLine() ?: error("Missing report")).split(' ')
        if (fields.first() == "DONE") break
        val i = fields[1].toInt()
        check(fields.first() == "EXIT" && i in 0 until size && seen.add(i))
        result(i, ExitCheck.parse(fields.drop(2)))
    }
    check(seen.size == size)
}

suspend fun Context.testProvider(warp: WarpAccount, proton: ProtonAccount?): ExitCheck {
    val mode = if (proton == null) "warp" else "proton"
    return isolated(mode, providerOptions(warp, proton)) { input ->
        var report: ExitCheck? = null
        readExits(input, 1) { _, value -> report = value }
        requireNotNull(report)
    }
}

suspend fun Context.discover(nodes: List<Server>, resolver: Resolver, udp: Boolean, speed: Boolean,
                             result: (Int, ExitCheck) -> Unit) {
    val mode = "find" + (if (udp) "-udp" else "") + (if (speed) "-speed" else "")
    isolated(mode, probeOptions(nodes, resolver), if (speed) 23000 else 15000) { readExits(it, nodes.size, result) }
}

suspend fun Context.enrollWarp(previous: WarpAccount?): WarpAccount {
    check(previous?.ready != true)
    val cm = getSystemService(ConnectivityManager::class.java)
    val net = cm.activeNetwork ?: throw LinkError("Нет подключения к сети")
    val addresses = resolveAddresses(net, "api.cloudflareclient.com").mapNotNull { it.hostAddress }
        .filter(::publicIPv4).take(8)
    if (addresses.isEmpty()) throw LinkError("Не удалось найти адрес Cloudflare")
    val req = JSONObject().put("addresses", JSONArray(addresses))
    previous?.let { req.put("pending", JSONObject(it.data)) }
    return isolated("enroll", req.toString()) { input ->
        val line = input.readLine().orEmpty()
        val value = line.substringAfter(' ', "")
        when {
            previous == null && line.startsWith("PENDING ") -> WarpAccount.read(value, false)
            previous != null && line.startsWith("DEVICE ") -> WarpAccount.read(value, true)
            line.startsWith("HTTP ") && value.toIntOrNull() != null -> throw LinkError("Cloudflare ответил HTTP $value")
            else -> throw LinkError("Cloudflare не подтвердил регистрацию. Проверьте подключение.")
        }
    }
}
