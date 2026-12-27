package app.v2dpi.mobile

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class ProviderActions(
    private val app: Context,
    private val scope: CoroutineScope,
    private val profile: StateFlow<Profile?>,
    private val messages: MutableSharedFlow<String>,
    private val commit: suspend ((Profile) -> Profile) -> Unit,
) {
    val busy = MutableStateFlow<String?>(null)
    val directory = MutableStateFlow<List<ProtonPeer>>(emptyList())
    val warpStatus = MutableStateFlow<ExitCheck?>(null)
    val results = MutableStateFlow<Map<ProtonAccount, ExitCheck>>(emptyMap())
    val checking = MutableStateFlow<ProtonPeer?>(null)
    val canStop = MutableStateFlow(false)
    private var running: Job? = null

    private fun start(label: String, cancellable: Boolean = false, work: suspend (Profile) -> Unit) {
        if (!busy.compareAndSet(null, label)) return
        canStop.value = cancellable
        running = scope.launch {
            try { work(checkNotNull(profile.value)) }
            catch (e: CancellationException) { throw e }
            catch (e: LinkError) { messages.tryEmit(e.message.orEmpty()) }
            catch (_: Exception) { messages.tryEmit("Не удалось выполнить действие. Проверьте подключение.") }
            finally {
                checking.value = null
                canStop.value = false
                busy.value = null
            }
        }
    }

    fun stop() { if (canStop.value) running?.cancel() }

    // Only the explicit consent button may call this. A retry of a partial
    // enrollment updates the same device, even across a process restart.
    fun register() = start("Регистрация WARP…") { current ->
        if (current.warp?.ready == true) return@start
        val pending = current.warp ?: app.enrollWarp(null).also { account ->
            commit { it.copy(warp = account) }
        }
        val device = app.enrollWarp(pending)
        commit { it.copy(warp = device) }
        warpStatus.value = null
        busy.value = "Проверка WARP…"
        verifyWarp(requireNotNull(profile.value))
    }

    private suspend fun verifyWarp(p: Profile) {
        val warp = p.warp?.takeIf { it.ready } ?: throw LinkError("Сначала настройте WARP")
        val active = p.usesWarp() && Tunnel.state.value.phase == Phase.Up
        warpStatus.value = if (active) Tunnel.measure(Route.WARP) else app.testProvider(warp, null)
    }

    fun testWarp() = start("Проверка WARP…", true) { verifyWarp(it) }

    fun forget(mode: Route) = start("Удаление…") {
        commit { p ->
            if (p.fullRoute == mode || (mode == Route.WARP && p.fullRoute == Route.PROTON))
                throw LinkError("Сначала выберите другой профиль")
            if (mode == Route.WARP) p.copy(warp = null) else p.copy(proton = null, otherProton = emptyList())
        }
        if (mode == Route.WARP) warpStatus.value = null
        results.value = emptyMap()
    }

    fun importFile(uri: Uri) = start("Чтение файла…") {
        val account = withContext(Dispatchers.IO) {
            if (uri.scheme != "content") throw LinkError("Выберите файл .conf")
            val bytes = runCatching {
                app.contentResolver.openInputStream(uri)?.use { it.readNBytes(ProtonAccount.MAX_BYTES + 1) }
            }.getOrNull() ?: throw LinkError("Не удалось прочитать файл")
            try {
                if (bytes.size > ProtonAccount.MAX_BYTES) throw LinkError("Файл больше 32 КБ")
                ProtonAccount.parse(bytes.toString(Charsets.UTF_8))
            } finally { bytes.fill(0) }
        }
        commit { p -> p.addProton(account) }
        messages.tryEmit(if (it.proton == null) "Файл Proton VPN добавлен" else "Файл добавлен в «Сервер Proton VPN»")
    }

    fun removeFile(file: ProtonAccount) = start("Удаление…") { p ->
        if (file !in p.otherProton) throw LinkError("Сначала выберите другой файл")
        commit { it.copy(otherProton = it.otherProton - file) }
        results.update { old -> old.filterKeys { it.select(null) != file } }
    }

    fun foreign() = start("Сохранение…") {
        commit { it.foreignProton() }
        messages.tryEmit("Выбран профиль «Мои маршруты»")
    }

    fun refresh() = start("Загрузка каталога…", true) {
        val entries = withContext(Dispatchers.IO) {
            val bytes = app.fetchBody(Subscription.parse(PROTON_DIRECTORY), true)
            protonDirectory(bytes.toString(Charsets.UTF_8))
        }
        directory.value = entries
        results.update { old ->
            old.filterKeys { key -> key in it.protonFiles || key == it.proton ||
                (key.select(null) == it.proton?.select(null) && key.peer in entries) }
        }
    }

    private suspend fun checkPeer(p: Profile, account: ProtonAccount): ExitCheck {
        val warp = p.warp?.takeIf { it.ready } ?: throw LinkError("Сначала настройте WARP")
        val phase = Tunnel.state.value.phase
        if (phase == Phase.Starting || phase == Phase.Stopping) throw LinkError("Дождитесь переподключения")
        // Two WireGuard clients using the same key and peer compete for the
        // return path. Check an existing session without opening another one.
        val active = p.usesProton() && phase == Phase.Up && p.proton?.sameTunnel(account) == true
        checking.value = account.peer
        val verified = if (active) Tunnel.measure(Route.PROTON) else app.testProvider(warp, account)
        results.update { it + (account to verified) }
        return verified
    }

    fun test(peers: List<ProtonPeer>) = start("Проверка Proton VPN…", true) { p ->
        val account = p.proton ?: throw LinkError("Сначала выберите файл Proton VPN")
        peers.forEachIndexed { index, peer ->
            currentCoroutineContext().ensureActive()
            if (peers.size > 1) busy.value = "Проверка ${index + 1} из ${peers.size}"
            checkPeer(requireNotNull(profile.value), account.select(peer))
        }
    }

    fun select(next: ProtonAccount, back: () -> Unit) = start("Проверка сервера…", true) { p ->
        if (p.proton?.sameTunnel(next) != true) {
            if (!checkPeer(p, next).passed(Route.PROTON))
                throw LinkError("Сервер не ответил. Выбор остался прежним.")
        }
        commit { it.chooseProton(next) }
        back()
    }
}
