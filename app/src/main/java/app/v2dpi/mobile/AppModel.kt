package app.v2dpi.mobile

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Installed(val pkg: String, val label: String)

class AppModel(private val app: Application) : AndroidViewModel(app) {
    internal val updates = (app as MobileApplication).updates
    internal val openUpdates = MutableStateFlow(false)

    fun checkUpdates(manual: Boolean = false) {
        viewModelScope.launch { updates.check(manual) }
    }

    fun fetchUpdate() {
        viewModelScope.launch { updates.fetch() }
    }

    private val catalogs = (app as MobileApplication).catalogs
    var catalog by mutableStateOf(Catalog.bundled)
        private set
    internal var catalogStatus by mutableStateOf(CatalogStatus())
        private set
    private var pendingCatalog: PendingCatalog? = null
    val profile = MutableStateFlow<Profile?>(null)
    val loadError = MutableStateFlow(false)
    val saving = MutableStateFlow(false)
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 3)
    val apps = MutableStateFlow<List<Installed>?>(null)
    val checks = MutableStateFlow(Checks())
    private var checkJob: Job? = null
    private val lock = Mutex()

    init {
        reload()
        scheduleCheck(app, updates.state.value.automatic)
        viewModelScope.launch {
            Tunnel.state.map { it.phase }.distinctUntilChanged().collect {
                if (it == Phase.Starting || it == Phase.Stopping) {
                    stopCheck()
                    checks.update { result -> result.copy(problem = null) }
                }
            }
        }
    }

    fun reload(reset: Boolean = false) {
        viewModelScope.launch {
            loadError.value = false
            try {
                catalog = catalogs.active()
                if (catalogs.offlineError) catalogStatus = CatalogStatus(
                    message = "Не удалось открыть сохранённые правила. Используются правила из приложения.", error = true)
                profile.value = withContext(Dispatchers.IO) {
                    if (reset) Vault.reset(app)
                    Vault.read(app).withCatalog(catalog)
                }
            } catch (_: Exception) {
                loadError.value = true
            }
        }
    }

    fun checkCatalog() {
        if (catalogStatus.busy || profile.value == null) return
        pendingCatalog = null
        catalogStatus = CatalogStatus(busy = true)
        viewModelScope.launch {
            catalogStatus = try {
                val pending = catalogs.check()
                pendingCatalog = pending
                if (pending == null) CatalogStatus(message = "Правила актуальны")
                else CatalogStatus(available = pending.catalog.revision)
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsupportedCatalog) {
                CatalogStatus(message = "Для этих правил нужна новая версия V2DPI.", error = true)
            } catch (_: InvalidCatalog) {
                CatalogStatus(message = "Проверка подписи или правил не пройдена.", error = true)
            } catch (_: Exception) {
                CatalogStatus(message = "Не удалось получить правила с GitHub.", error = true)
            }
        }
    }

    fun applyCatalog(revision: Long) {
        val update = pendingCatalog ?: return
        if (catalogStatus.busy || update.catalog.revision != revision) return
        catalogStatus = CatalogStatus(busy = true, available = revision)
        viewModelScope.launch {
            lock.withLock {
                saving.value = true
                try {
                    val before = requireNotNull(profile.value)
                    withContext(NonCancellable) {
                        val changed = catalogs.install(update, before)
                        catalog = update.catalog
                        profile.value = before.withCatalog(catalog)
                        pendingCatalog = null
                        catalogStatus = CatalogStatus(message = "Правила обновлены")
                        if (changed) {
                            stopCheck()
                            checks.update { it.copy(on = emptyMap()) }
                            if (Tunnel.state.value.phase in listOf(Phase.Up, Phase.Starting)) {
                                runCatching { Tunnel.start(app, restart = true) }.onFailure {
                                    catalogStatus = CatalogStatus(message = "Правила обновлены. Переподключите VPN.", error = true)
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    pendingCatalog = null
                    catalogStatus = CatalogStatus(message = "Не удалось применить правила. Оставлена прежняя версия.", error = true)
                } finally { saving.value = false }
            }
        }
    }

    val providers = ProviderActions(app, viewModelScope, profile, messages, ::commit)
    val servers = ServerActions(app, viewModelScope, profile, messages, ::commit)

    suspend fun saveFinder(options: FinderOptions) {
        if (Finder.state.value.running) throw LinkError("Сначала остановите поиск")
        commit { it.copy(finder = options) }
        Finder.clear()
    }

    fun save(change: (Profile) -> Profile) {
        viewModelScope.launch {
            try { commit(change) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.tryEmit("Не удалось применить настройки") }
        }
    }

    private suspend fun commit(change: (Profile) -> Profile) {
        lock.withLock {
            val current = profile.value ?: throw LinkError("Настройки ещё загружаются")
            val next = change(current)
            if (next == current) return@withLock
            saving.value = true
            try {
                val reconnect = !current.sameConnection(next)
                // Cancellation may stop an import up to this point. Once the atomic
                // write starts, publish the same snapshot to the UI and service.
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        networkOptions(next, catalog)
                        Vault.write(app, next)
                    }
                    profile.value = next
                    if (!reconnect && current.library != next.library) {
                        val labels = next.library.labels()
                        Tunnel.state.update { state ->
                            if (state.members.map { it.id } == labels.map { it.id }) state.copy(members = labels)
                            else state
                        }
                    }
                    if (reconnect) {
                        stopCheck()
                        checks.update { it.copy(on = emptyMap()) }
                        if (Tunnel.state.value.phase in listOf(Phase.Up, Phase.Starting)) {
                            Tunnel.start(app, restart = true)
                        }
                    }
                }
            } finally { saving.value = false }
        }
    }

    fun loadApps() {
        viewModelScope.launch {
            apps.value = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != app.packageName }
                    .map { Installed(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                    .distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
            }
        }
    }

    fun stopCheck() {
        checkJob?.cancel()
        checks.update { it.copy(running = null) }
    }

    fun runCheck() {
        if (checks.value.running != null) return
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(network)
        val on = Tunnel.state.value.phase == Phase.Up
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val error = when {
            network == null -> "Нет подключения к сети"
            vpn && !on -> "Включён другой VPN. Отключите его для сравнения."
            !vpn && on -> "Android ещё подключает VPN. Повторите проверку."
            else -> null
        }
        if (error != null || network == null) {
            checks.update { it.copy(problem = error) }
            return
        }
        checks.update {
            if (on) it.copy(on = emptyMap(), running = true, problem = null)
            else it.copy(off = emptyMap(), running = false, problem = null)
        }
        checkJob = viewModelScope.launch {
            coroutineScope {
                targets.forEach { target ->
                    launch {
                        val result = withContext(Dispatchers.IO) { checkHost(target, network) }
                        checks.update {
                            val pair = target.service to result
                            if (on) it.copy(on = it.on + pair) else it.copy(off = it.off + pair)
                        }
                    }
                }
            }
            if (cm.activeNetwork != network) {
                checks.update {
                    Checks(problem = "Сеть изменилась. Повторите проверку.")
                }
            } else checks.update { it.copy(running = null) }
        }
    }
}
