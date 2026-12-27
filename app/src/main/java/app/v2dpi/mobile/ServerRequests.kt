package app.v2dpi.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.system.Os
import kotlinx.coroutines.*
import java.io.DataInputStream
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
private suspend fun <T> Context.oneShot(mode: String, timeout: Long, operation: suspend (Process) -> T): T =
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

suspend fun Context.fetchSubscription(source: Subscription): ServerGroup = oneShot("subscription", 28000L) { p ->
    val cm = getSystemService(ConnectivityManager::class.java)
    val net = cm.activeNetwork ?: throw LinkError("Нет подключения к сети")
    fun send(text: String) {
        p.outputStream.apply { write((text + "\n").toByteArray()); flush() }
    }
    send(source.url)
    val input = DataInputStream(p.inputStream.buffered())
    var header = input.header()
    while (header.startsWith("RESOLVE ")) {
        val addresses = resolveAddresses(net, header.removePrefix("RESOLVE "))
        send(addresses.take(8).joinToString(" ") { it.hostAddress.orEmpty() })
        header = input.header()
    }
    when {
        header == "SIZE" -> throw LinkError("Подписка больше 4 МБ")
        header == "REDIRECT" -> throw LinkError("Небезопасное перенаправление или слишком много переходов")
        !header.startsWith("DATA ") -> throw LinkError("Не удалось загрузить подписку. Проверьте ссылку и подключение.")
    }
    val size = header.substringAfter(' ').toInt()
    require(size in 0..Subscription.MAX_BYTES)
    readSubscription(source, ByteArray(size).also { input.readFully(it) })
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

suspend fun Context.probeBatch(nodes: List<Server>, resolver: Resolver, result: (String, Probe) -> Unit) {
    val cm = getSystemService(ConnectivityManager::class.java)
    val network = cm.activeNetwork ?: throw LinkError("Нет подключения к сети")
    val vpn = cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    if (vpn && Tunnel.protect == null) throw LinkError("Для проверки отключите другой VPN")
    val bridge = File(cacheDir, "test-${System.nanoTime()}.sock")
    try {
        oneShot("probe:${bridge.path}", 16000) { p ->
            p.outputStream.apply { write((probeOptions(nodes, resolver) + "\n").toByteArray()); flush() }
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
    } finally { bridge.delete() }
}
