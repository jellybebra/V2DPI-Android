package app.v2dpi.mobile

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Installed(val pkg: String, val label: String)

class AppModel(private val app: Application) : AndroidViewModel(app) {
    val catalog = loadCatalog(app)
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
                profile.value = withContext(Dispatchers.IO) {
                    if (reset) Vault.reset(app)
                    Vault.read(app)
                }
            } catch (_: Exception) {
                loadError.value = true
            }
        }
    }

    fun save(change: (Profile) -> Profile) {
        viewModelScope.launch {
            lock.withLock {
                val current = profile.value ?: return@withLock
                val next = change(current)
                if (next == current) return@withLock
                saving.value = true
                try {
                    val reconnect = current.copy(theme = next.theme) != next
                    withContext(Dispatchers.IO) {
                        networkOptions(next, catalog)
                        Vault.write(app, next)
                    }
                    profile.value = next
                    if (reconnect) {
                        stopCheck()
                        checks.update { it.copy(on = emptyMap()) }
                        if (Tunnel.state.value.phase in listOf(Phase.Up, Phase.Starting)) {
                            Tunnel.start(app, restart = true)
                        }
                    }
                } catch (_: Exception) {
                    messages.tryEmit("Не удалось применить настройки")
                } finally {
                    saving.value = false
                }
            }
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
