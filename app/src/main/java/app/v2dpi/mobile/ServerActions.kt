package app.v2dpi.mobile

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ServerWork(val label: String, val ids: Set<String> = emptySet(), val test: Boolean = false)

class ServerActions(
    private val app: Context,
    private val scope: CoroutineScope,
    private val profile: StateFlow<Profile?>,
    private val messages: MutableSharedFlow<String>,
    private val commit: suspend ((Profile) -> Profile) -> Unit,
) {
    val busy = MutableStateFlow<ServerWork?>(null)
    val measurements = MutableStateFlow<Map<String, Probe>>(emptyMap())
    private var test: Job? = null

    private suspend fun run(work: ServerWork, op: suspend (Profile) -> Unit) {
        if (!busy.compareAndSet(null, work)) throw LinkError("Дождитесь окончания операции")
        try {
            op(checkNotNull(profile.value))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkError) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw LinkError("Не удалось завершить операцию. Проверьте подключение.")
        } finally { busy.value = null }
    }

    private fun launch(work: ServerWork, op: suspend (Profile) -> Unit): Job = scope.launch {
        try { run(work, op) }
        catch (e: LinkError) { messages.tryEmit(e.message.orEmpty()) }
    }

    private suspend fun store(original: Profile, next: ServerLibrary, full: Boolean = false) {
        currentCoroutineContext().ensureActive()
        commit { current ->
            if (original.library != current.library) throw LinkError("Список серверов изменился. Повторите действие.")
            if (current.usesServer() && Tunnel.state.value.phase in listOf(Phase.Up, Phase.Starting)) {
                val live = Tunnel.state.value.pool.active ?: current.server?.id
                if (live !in next.byId || (current.library.automatic && !next.automatic && current.library.nodes != next.nodes))
                    throw LinkError("Сначала выберите другой сервер или отключите VPN")
            }
            current.withLibrary(next).let { if (full) it.copy(preset = Preset.FULL) else it }
        }
        measurements.update { it.filterKeys(next.byId::containsKey) }
    }

    // The editor owns this coroutine. Back cancels the HTTP request.
    suspend fun importLink(input: String, editing: String?, full: Boolean) {
        run(ServerWork("Добавление…")) { p ->
            val next = if (editing == null && !input.startsWith("vless://", true)) {
                val source = Subscription.parse(input)
                val group = app.fetchSubscription(source)
                p.library.update(group)
            } else p.library.add(parseServer(input), editing)
            store(p, next, full)
        }
    }

    fun refresh(source: Subscription) {
        launch(ServerWork("Обновление · ${source.host}")) { p ->
            if (p.library.groups.none { it.source == source }) return@launch
            val group = app.fetchSubscription(source)
            store(p, p.library.update(group))
            messages.tryEmit("Подписка обновлена")
        }
    }

    fun remove(group: ServerGroup, id: String?) {
        launch(ServerWork("Удаление…")) { p -> store(p, p.library.remove(group, id)) }
    }

    private suspend fun check(nodes: List<Server>, resolver: Resolver): List<Probe> {
        val answered = mutableListOf<Probe>()
        app.probeBatch(nodes, resolver) { id, probe ->
            answered += probe
            measurements.update { it + (id to probe) }
            busy.update { work -> work?.copy(ids = work.ids - id) }
        }
        return answered
    }

    fun measure(nodes: List<Server>) {
        if (busy.value != null) return
        val ids = nodes.mapTo(mutableSetOf()) { it.id }
        test = launch(ServerWork("Проверка серверов", ids, true)) { p ->
            for (batch in nodes.chunked(ServerLibrary.MAX_AUTO)) {
                currentCoroutineContext().ensureActive()
                check(batch, p.resolver)
            }
        }
    }

    fun cancelTest() { test?.cancel() }

    fun choose(node: Server) {
        launch(ServerWork("Выбор · ${node.name}", setOf(node.id))) { p ->
            if (!p.library.automatic && p.library.selected == node.id) return@launch
            if (p.usesServer() && Tunnel.state.value.phase == Phase.Up && Tunnel.state.value.pool.active != node.id) {
                val result = check(listOf(node), p.resolver).single()
                if (result.health == Health.HTTPS) throw LinkError("Сервер не ответил. Осталось прежнее подключение.")
            }
            store(p, p.library.choose(node.id))
        }
    }

    suspend fun auto(order: List<String>) {
        run(ServerWork("Проверка приоритетов…", order.toSet())) { p ->
            val next = p.library.copy(automatic = true, priority = order)
            if (!p.sameConnection(p.withLibrary(next)) && p.usesServer() && Tunnel.state.value.phase == Phase.Up &&
                check(next.order, p.resolver).none { it.health == Health.OK })
                throw LinkError("Нет сервера, ответившего по HTTPS и UDP. Подключение сохранено.")
            store(p, next)
        }
    }
}
