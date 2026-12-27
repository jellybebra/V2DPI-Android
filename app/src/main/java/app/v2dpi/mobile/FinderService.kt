package app.v2dpi.mobile

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class FinderState(
    val running: Boolean = false,
    val status: String = "",
    val loaded: Int = 0,
    val failed: Int = 0,
    val total: Int = 0,
    val checked: Int = 0,
    val hits: List<FinderHit> = emptyList(),
    val events: List<Pair<Long, String>> = emptyList(),
) {
    // A server moves between sections when its third probe completes.
    // Always split one immutable result list, even during a scroll.
    private val sections = hits.partition { it.ready }
    val ready get() = sections.first
    val pending get() = sections.second
    fun event(text: String) = copy(events = (listOf(System.currentTimeMillis() to text) + events).take(30))
}

object Finder {
    private val current = MutableStateFlow(FinderState())
    val state = current.asStateFlow()
    internal const val STOP = "app.v2dpi.mobile.STOP_FINDER"

    fun start(context: Context) {
        if (state.value.running) return
        current.value = FinderState(running = true, status = "Загрузка источников…").event("Поиск запущен")
        runCatching { context.startForegroundService(Intent(context, FinderService::class.java)) }
            .onFailure { finish("Не удалось запустить поиск") }
    }

    fun stop(context: Context) {
        if (state.value.running) context.startService(Intent(context, FinderService::class.java).setAction(STOP))
    }

    fun clear() { current.update { if (it.running) it else FinderState() } }

    internal fun finish(reason: String) {
        current.update { if (!it.running) it else it.copy(running = false, status = reason,
            hits = it.ready.filter { hit -> hit.fresh(SystemClock.elapsedRealtime()) }).event(reason) }
    }

    private suspend fun fetch(context: Context, source: FinderSource): List<Server> {
        val subscription = Subscription.parse(source.link)
        var reason = "Ошибка сети"
        for (attempt in 0..1) {
            if (attempt > 0) delay(350)
            try {
                val bytes = withTimeoutOrNull(10_000) {
                    context.fetchBody(subscription, publicOnly = true, attempt = attempt)
                }
                if (bytes == null) { reason = "Нет ответа"; continue }
                val nodes = try { readFinderFeed(bytes) } finally { bytes.fill(0) }
                if (nodes.isNotEmpty()) {
                    current.update { it.copy(loaded = it.loaded + 1)
                        .event("${source.label} · ${nodes.size} REALITY" + if (attempt == 0) "" else " со второй попытки") }
                    return nodes
                }
                reason = "Нет подходящих REALITY"
                break
            } catch (e: CancellationException) { throw e }
            catch (e: LinkError) {
                currentCoroutineContext().ensureActive()
                reason = e.message.orEmpty()
                if (reason !in listOf("Ошибка сети", "Нет ответа DNS")) break
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                reason = "Ошибка чтения"
            }
        }
        current.update { it.copy(failed = it.failed + 1).event("${source.label} · $reason") }
        return emptyList()
    }

    private suspend fun load(context: Context, options: FinderOptions, existing: Set<String>): List<Pair<Server, String>> =
        coroutineScope {
            val sources = options.active
            if (sources.isEmpty()) throw LinkError("Включите источники в настройках поиска")
            val own = sources.filter { it.rawNode }.map { parseServer(it.link) }
            val slots = Semaphore(3)
            val remote = sources.filterNot { it.rawNode }
            val feeds = remote.map { source -> async { slots.withPermit { fetch(context, source) } } }.awaitAll()
            val labels = mutableMapOf<String, String>()
            own.forEach { labels[it.id] = "Мой источник" }
            for ((index, list) in feeds.withIndex()) for (node in list) labels.putIfAbsent(node.id, remote[index].label)
            finderCandidates(listOf(own) + feeds, existing).map { it to labels.getValue(it.id) }
        }

    internal suspend fun search(context: Context): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: throw LinkError("Нет подключения к сети")
        val profile = Vault.read(context)
        val options = profile.finder
        val candidates = load(context, options, profile.library.byId.keys)
        val nodes = candidates.map { it.first }
        val labels = candidates.associate { it.first.id to it.second }
        if (nodes.isEmpty() && state.value.failed > 0 && state.value.loaded == 0) return "Нет доступных списков"
        if (nodes.isEmpty()) return "Нет новых серверов REALITY"
        val numbers = nodes.mapIndexed { i, node -> node.id to (i + 1) }.toMap()
        current.update { it.copy(total = nodes.size).event("Новых серверов · ${nodes.size}") }
        val hits = linkedMapOf<String, FinderHit>()
        val pending = ArrayDeque(nodes)
        var checked = 0
        fun verifyNetwork() {
            if (manager.activeNetwork != network) throw LinkError("Сеть изменилась. Запустите поиск снова.")
        }
        fun publish() {
            val ordered = hits.values.sortedWith(compareByDescending<FinderHit> { it.ready }
                .thenByDescending { it.times.size }.thenBy { it.latency })
            current.update { it.copy(hits = ordered, checked = checked) }
        }
        // Each batch gets a separate short-lived engine. No TUN, browsing
        // history, private subscriptions, saved proxy or provider keys.
        suspend fun batch(group: List<Server>, repeat: Boolean, speed: Boolean) {
            val received = mutableSetOf<Int>()
            var noHttps = 0
            var noUdp = 0
            var excluded = 0
            try {
                context.discover(group, profile.resolver, options.udp, speed) { i, result ->
                    verifyNetwork()
                    received.add(i)
                    val node = group[i]
                    if (!repeat) checked++
                    val previous = hits[node.id]
                    val hit = FinderHit.observe(node, previous, result, options, numbers.getValue(node.id),
                        SystemClock.elapsedRealtime(), labels.getValue(node.id))
                    if (hit == null) {
                        hits.remove(node.id)
                        val reason = when {
                            !result.ok -> { noHttps++; "нет ответа HTTPS" }
                            options.udp && !result.udp -> { noUdp++; "нет ответа UDP" }
                            else -> { excluded++; "не подходит страна" }
                        }
                        if (previous != null) current.update { it.event("${previous.title} · $reason") }
                    } else {
                        hits[node.id] = hit
                        if (hit.ready) current.update { it.event("${hit.title} · три успешные проверки") }
                    }
                    publish()
                }
                if (!repeat) {
                    val summary = buildList {
                        if (noHttps > 0) add("без HTTPS · $noHttps")
                        if (noUdp > 0) add("без UDP · $noUdp")
                        if (excluded > 0) add("другая страна · $excluded")
                    }
                    if (summary.isNotEmpty()) current.update { it.event(summary.joinToString(", ").replaceFirstChar(Char::uppercase)) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: LinkError) { throw e }
            catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // An unsupported entry rejected at engine startup must not
                // invalidate every other entry in the batch.
                val missing = group.filterIndexed { index, _ -> index !in received }
                if (group.size > 1) {
                    for (part in missing.chunked((group.size + 1) / 2)) batch(part, repeat, speed)
                } else if (missing.isNotEmpty()) {
                    hits.remove(group.first().id)
                    if (!repeat) checked++
                    publish()
                }
            }
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            verifyNetwork()
            val now = SystemClock.elapsedRealtime()
            if (hits.values.removeAll { !it.fresh(now) }) publish()
            val ready = hits.values.count { it.ready }
            if (ready >= POOL_SIZE) return "Подборка готова"
            val waiting = hits.values.filterNot { it.ready }.sortedBy { it.next }
            val due = waiting.filter { now >= it.next }
            if (due.isNotEmpty()) {
                val speed = options.speed && due.first().times.size >= 2
                val repeat = due.filter { !options.speed || (it.times.size >= 2) == speed }
                    .take(ServerLibrary.MAX_AUTO).map { it.server }
                current.update { it.copy(status = if (speed) "Измерение скорости…" else "Повторная проверка…") }
                batch(repeat, true, speed)
            } else if (pending.isNotEmpty() && hits.size < POOL_SIZE + 2) {
                current.update { it.copy(status = if (options.udp) "Проверка HTTPS и UDP…" else "Проверка HTTPS…") }
                val group = List(minOf(pending.size, ServerLibrary.MAX_AUTO)) { pending.removeFirst() }
                batch(group, false, false)
            } else if (waiting.isNotEmpty()) {
                val until = maxOf(1, waiting.first().next - now)
                current.update { it.copy(status = "Повторная проверка через ${(until + 999) / 1000} с") }
                delay(minOf(until, 1000))
            } else return if (ready == 0) "Подходящих серверов нет" else "Поиск завершён"
        }
    }
}

// One explicit search, bounded even when the app is in the background.
// No boot receiver, recurring workers, secrets in intents or automatic import.
class FinderService : android.app.Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Finder.STOP) {
            task?.cancel()
            if (task == null) stopSelf()
            return START_NOT_STICKY
        }
        if (task != null) return START_NOT_STICKY
        try {
            val channel = "server_search"
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(channel, "Поиск серверов", NotificationManager.IMPORTANCE_LOW))
            val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(this, 21, Intent(this, MainActivity::class.java), immutable)
            val stop = PendingIntent.getService(this, 22, Intent(this, javaClass).setAction(Finder.STOP), immutable)
            val notice = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Поиск бесплатных серверов").setOngoing(true).setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
            startForeground(23, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: Exception) {
            Finder.finish("Не удалось запустить поиск")
            stopSelf()
            return START_NOT_STICKY
        }
        task = scope.launch {
            var reason = "Поиск остановлен"
            try {
                reason = withTimeoutOrNull(180_000) {
                    withContext(Dispatchers.IO) { Finder.search(applicationContext) }
                } ?: "Лимит поиска · 3 минуты"
            } catch (e: CancellationException) { throw e }
            catch (e: LinkError) { reason = e.message ?: "Проверьте подключение" }
            catch (_: Exception) { reason = "Не удалось выполнить поиск" }
            finally {
                Finder.finish(reason)
                task = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { scope.cancel(); stopSelf() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
