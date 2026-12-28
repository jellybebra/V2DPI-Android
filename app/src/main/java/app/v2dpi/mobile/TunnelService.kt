package app.v2dpi.mobile

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class Phase { Down, Starting, Up, Stopping }
data class Status(
    val phase: Phase = Phase.Down, val started: Long = 0,
    val problem: String? = null, val serverFailed: Boolean = false,
    val pool: PoolState = PoolState(), val members: List<PoolMember> = emptyList(),
    val telegram: List<TelegramEvent> = emptyList(),
)
data class Totals(
    val download: Long = 0, val upload: Long = 0,
    val direct: Long = 0, val dpi: Long = 0, val vless: Long = 0,
    val warp: Long = 0, val proton: Long = 0
)
object Tunnel {
    @Volatile internal var protect: ((Int) -> Boolean)? = null
    val totals = MutableStateFlow(Totals())
    val samples = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val exitRequests = MutableSharedFlow<Pair<Long, Route>>(extraBufferCapacity = 1)
    val exitResponses = MutableSharedFlow<Pair<Long, ExitCheck>>(extraBufferCapacity = 4)
    suspend fun measure(route: Route): ExitCheck = withTimeoutOrNull(17500L) {
        val id = SystemClock.elapsedRealtimeNanos()
        exitResponses.onSubscription { exitRequests.emit(id to route) }.first { it.first == id }.second
    } ?: throw LinkError("Проверка прервана. Повторите после подключения.")
    const val STOP = "app.v2dpi.mobile.STOP"
    const val RESTART = "app.v2dpi.mobile.RESTART"
    val state = MutableStateFlow(Status())
    fun start(context: Context, restart: Boolean = false) {
        context.startForegroundService(Intent(context, TunnelService::class.java).apply {
            if (restart) action = RESTART
        })
    }
    fun stop(context: Context) {
        if (state.value.phase != Phase.Down) context.startService(Intent(context, TunnelService::class.java).setAction(STOP))
    }
}

class TunnelService : VpnService() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    @Volatile private var running: Session? = null
    @Volatile private var request = 0
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)

    override fun onCreate() {
        super.onCreate()
        Tunnel.protect = { fd -> protect(fd) }
        worker.launch { Tunnel.samples.collect { running?.sample() } }
        worker.launch { Tunnel.exitRequests.collect { (id, route) -> running?.measure(id, route) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Tunnel.STOP || intent == null) {
            finishTunnel()
            return START_NOT_STICKY
        }
        if (intent.action != Tunnel.RESTART && Tunnel.state.value.phase in listOf(Phase.Up, Phase.Starting))
            return START_NOT_STICKY
        val id = ++request
        Tunnel.totals.value = Totals()
        Tunnel.state.value = Status(Phase.Starting)
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Подключение", NotificationManager.IMPORTANCE_LOW))
        try {
            val notice = notification("Подключение…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            } else {
                startForeground(ID, notice)
            }
            watchNetwork()
        } catch (_: RuntimeException) {
            // Consent can be revoked while the OS is starting the service.
            finishTunnel("Android не разрешил запустить VPN")
            return START_NOT_STICKY
        }
        worker.launch {
            if (id != request) return@launch
            val s = Session()
            try {
                s.start(id)
                if (id != request) { s.close(); return@launch }
                val previous = running
                running = s
                previous?.close()
                if (id != request) return@launch
                Tunnel.state.value = Status(Phase.Up, SystemClock.elapsedRealtime(), members = s.members)
                if (notifications.areNotificationsEnabled()) {
                    notifications.notify(ID, notification("Подключено"))
                }
                thread(name = "engine-exit", isDaemon = true) {
                    s.waitUntilExit()
                    Handler(Looper.getMainLooper()).post {
                        if (id == request) finishTunnel("Сетевой модуль остановлен")
                    }
                }
            } catch (_: Exception) {
                s.close()
                Handler(Looper.getMainLooper()).post {
                    if (id == request) finishTunnel(if (prepare(this@TunnelService) != null)
                        "Нужно разрешение на VPN" else "Не удалось запустить подключение")
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun watchNetwork() {
        if (callback != null) return
        val observer = object : ConnectivityManager.NetworkCallback() {
            private var last: Network? = null
            override fun onAvailable(network: Network) {
                if (last != null && last != network) worker.launch { running?.changed() }
                last = network
            }
            override fun onLost(network: Network) {
                if (last == network) worker.launch { running?.changed() }
            }
        }
        connectivity.registerBestMatchingNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            observer, Handler(Looper.getMainLooper()))
        callback = observer
    }

    private fun notification(title: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val off = PendingIntent.getService(this, 2, Intent(this, javaClass).setAction(Tunnel.STOP), flags)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("V2DPI").setContentText(title).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Отключить", off).build()).build()
    }

    private fun finishTunnel(problem: String? = null) {
        val id = ++request
        Tunnel.state.value = Status(Phase.Stopping)
        worker.launch {
            running?.close()
            running = null
            Handler(Looper.getMainLooper()).post {
                if (request == id) {
                    Tunnel.totals.value = Totals()
                    Tunnel.state.value = Status(problem = problem)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onRevoke() { Handler(Looper.getMainLooper()).post { finishTunnel() } }
    override fun onDestroy() {
        ++request
        callback?.let { connectivity.unregisterNetworkCallback(it) }
        callback = null
        worker.launch { running?.close(); running = null; worker.cancel() }
        if (Tunnel.state.value.phase != Phase.Down) Tunnel.state.value = Status()
        Tunnel.totals.value = Totals()
        Tunnel.protect = null
        super.onDestroy()
    }

    private inner class Session {
        var members = emptyList<PoolMember>()
            private set
        private var process: java.lang.Process? = null
        private val socket = LocalSocket()
        private val bridge = File(cacheDir, "vpn-${System.nanoTime()}.sock")
        private var device: ParcelFileDescriptor? = null

        suspend fun start(id: Int) {
            val catalog = (application as MobileApplication).catalogs.active()
            val profile = Vault.read(this@TunnelService).withCatalog(catalog)
            members = profile.library.labels()
            val config = networkOptions(profile, catalog)
            val p = startEngine(bridge.path)
            process = p
            val watchdog = Handler(Looper.getMainLooper())
            val timeout = Runnable { p.destroyForcibly() }
            watchdog.postDelayed(timeout, 12_000)
            try {
                p.outputStream.apply { write((config + "\n").toByteArray()); flush() }
                val signals = p.inputStream.bufferedReader()
                check(signals.readLine() == "LISTEN")
                socket.connect(LocalSocketAddress(bridge.path, LocalSocketAddress.Namespace.FILESYSTEM))
                check(socket.peerCredentials.uid == android.os.Process.myUid())
                val builder = Builder().setSession("V2DPI").setMtu(TUN_MTU)
                    .addAddress(TUN_ADDRESS, 30).addRoute("0.0.0.0", 0).addDnsServer(TUN_DNS)
                    .setConfigureIntent(PendingIntent.getActivity(this@TunnelService, 1,
                        Intent(this@TunnelService, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                // A local tunnel has no data plan of its own. Inherit the
                // underlying network's cost, including metered Wi-Fi or cellular.
                if (!profile.usesServer() && !profile.usesWarp()) builder.setMetered(false)
                for (pkg in profile.excluded) {
                    if (pkg == packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                        // An excluded app may have been uninstalled.
                    }
                }
                val tun = builder.establish() ?: throw IOException("VPN unavailable")
                device = tun
                socket.setFileDescriptorsForSend(arrayOf(tun.fileDescriptor))
                socket.outputStream.write('T'.code)
                socket.setFileDescriptorsForSend(null)
                thread(name = "socket-exemptions", isDaemon = true) {
                    runCatching {
                        socket.handleSockets { fd -> ParcelFileDescriptor.dup(fd).use { protect(it.fd) } }
                    }
                    if (p.isAlive) p.destroy()
                }
                check(signals.readLine() == "READY")
                thread(name = "engine-status", isDaemon = true) {
                    runCatching {
                        signals.useLines { lines ->
                            for (line in lines) {
                                if (id != request) break
                                if (line == "SERVER_FAILED" || line == "SERVER_RECOVERED") {
                                    reportServer(id, line == "SERVER_FAILED")
                                    continue
                                }
                                if (line.startsWith("POOL ")) {
                                    reportPool(id, line)
                                    continue
                                }
                                if (line.startsWith("TELEGRAM ")) {
                                    reportTelegram(id, line)
                                    continue
                                }
                                if (line.startsWith("EXIT ")) {
                                    val fields = line.split(' ')
                                    Tunnel.exitResponses.tryEmit(fields[1].toLong() to ExitCheck.parse(fields.drop(2)))
                                    continue
                                }
                                if (!line.startsWith("STATS ")) continue
                                val data = line.substring(6).split(' ').map(String::toLong)
                                if (data.size == 7) Tunnel.totals.value = Totals(
                                    data[0], data[1], data[2], data[3], data[4], data[5], data[6])
                            }
                        }
                    }
                }
            } finally { watchdog.removeCallbacks(timeout) }
        }

        private fun reportServer(id: Int, failed: Boolean) {
            // Ordered after start(), including events received just after READY.
            worker.launch {
                if (id != request || running !== this@Session) return@launch
                Tunnel.state.update {
                    if (it.phase == Phase.Up && id == request) it.copy(serverFailed = failed) else it
                }
                val notifications = getSystemService(NotificationManager::class.java)
                if (id == request && notifications.areNotificationsEnabled()) {
                    notifications.notify(ID, notification(if (failed) "Нет связи с VLESS" else "Подключено"))
                }
            }
        }

        private fun reportTelegram(id: Int, line: String) {
            worker.launch {
                if (id != request || running !== this@Session) return@launch
                Tunnel.state.update {
                    if (id != request || it.phase != Phase.Up) it
                    else it.copy(telegram = TelegramEvent.receive(it.telegram, line, System.currentTimeMillis()))
                }
            }
        }

        private fun reportPool(id: Int, line: String) {
            worker.launch {
                if (id != request || running !== this@Session) return@launch
                val state = Tunnel.state.value
                val old = state.pool
                val pool = runCatching { old.receive(line, state.members, System.currentTimeMillis()) }.getOrNull()
                    ?: return@launch
                val failed = pool.checked != 0L && pool.active == null
                val changed = old.active != pool.active || (old.checked == 0L) != (pool.checked == 0L)
                Tunnel.state.update {
                    if (it.phase == Phase.Up && id == request) it.copy(serverFailed = failed, pool = pool) else it
                }
                if (!changed || id != request) return@launch
                val notifications = getSystemService(NotificationManager::class.java)
                if (notifications.areNotificationsEnabled()) {
                    val name = state.members.firstOrNull { it.id == pool.active }?.name
                    val label = name?.let { "Авто · $it" } ?: if (failed) "Нет связи с VLESS" else "Выбор сервера…"
                    notifications.notify(ID, notification(label))
                }
            }
        }

        fun changed() = signal("network")
        fun sample() = signal("stats")
        fun measure(id: Long, route: Route) = signal("exit $id ${route.tag}")
        private fun signal(command: String) {
            runCatching { process?.outputStream?.apply { write((command + "\n").toByteArray()); flush() } }
        }
        fun waitUntilExit() { process?.waitFor() }
        fun close() {
            val p = process
            process = null
            runCatching { p?.outputStream?.close() }
            runCatching { device?.close() }
            if (p != null && !p.waitFor(750, TimeUnit.MILLISECONDS)) p.destroyForcibly()
            runCatching { socket.close() }
            bridge.delete()
        }
    }
    companion object {
        const val CHANNEL = "tunnel"
        const val ID = 35
    }
}
