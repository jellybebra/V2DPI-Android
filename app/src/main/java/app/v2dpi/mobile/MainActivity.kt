package app.v2dpi.mobile

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.flow.collectLatest

private class SharedLink(val value: String)

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<SharedLink?>(null)

    // Accept one plain-text link. No URI grants, automatic fetch or selection.
    // Replace the incoming Intent immediately and keep the draft out of saved state.
    private fun receive(incoming: Intent, fresh: Boolean) {
        if (incoming.action == OPEN_UPDATES) {
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
            if (fresh) {
                shared = null
                model.openUpdates.value = true
            }
            return
        }
        if (incoming.action != Intent.ACTION_SEND) return
        setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        if (!fresh || incoming.type != "text/plain") return
        val text = runCatching { incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
        shared = SharedLink(sharedLink(text).orEmpty())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent, true)
    }

    private val model by viewModels<AppModel>()
    override fun onStart() {
        super.onStart()
        model.checkUpdates()
    }

    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) start()
        else model.messages.tryEmit("Для подключения нужно разрешение на VPN")
    }

    private fun start() {
        runCatching { Tunnel.start(this) }.onFailure { model.messages.tryEmit("Не удалось запустить VPN") }
    }

    private fun connect() {
        if (Tunnel.state.value.phase != Phase.Down) return
        runCatching { VpnService.prepare(this)?.let { permission.launch(it) } ?: start() }
            .onFailure { model.messages.tryEmit("VPN недоступен на устройстве") }
    }

    private fun toggle() {
        when (Tunnel.state.value.phase) {
            Phase.Down -> connect()
            Phase.Up -> Tunnel.stop(this)
            else -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        receive(intent, savedInstanceState == null)
        enableEdgeToEdge()
        setContent {
            val current by model.profile.collectAsStateWithLifecycle()
            val error by model.loadError.collectAsStateWithLifecycle()
            MobileTheme(current?.theme ?: Appearance.SYSTEM) {
                val profile = current
                Box(Modifier.fillMaxSize().background(paint.bg),
                    contentAlignment = Alignment.TopCenter) {
                    when {
                        error -> Box(Modifier.safeDrawingPadding()) { Recovery(model) }
                        profile != null -> App(model, profile, ::toggle, ::connect, shared) { shared = null }
                        else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}

enum class Tab(val title: String, val icon: Glyph) {
    HOME("Главная", Glyph.Home), RULES("Маршруты", Glyph.Layers), CHECKS("Проверка", Glyph.Pulse)
}

enum class Screen { MAIN, SETTINGS, UPDATES, APPS, SERVER, SERVERS, PRIORITY, EVENTS, CUSTOM, NOTICES, WARP, PROTON, PEERS, FINDER, FINDER_OPTIONS }
enum class Panel { PRESET, ROUTE, TELEGRAM, DNS, THEME, RESET }

@Composable
private fun Recovery(model: AppModel) {
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Line("Не удалось открыть настройки", 22, FontWeight.Bold, lines = 3)
        Spacer(Modifier.height(18.dp))
        MainButton("Повторить") { model.reload() }
        TextButton(onClick = { confirm = true }) { Text("Сбросить настройки") }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Сбросить настройки?") },
        text = { Text("Серверы, подписки и маршруты будут удалены.") },
        confirmButton = { TextButton(onClick = { confirm = false; model.reload(true) }) { Text("Сбросить") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } })
}

@Composable
private fun App(model: AppModel, profile: Profile, toggle: () -> Unit, connect: () -> Unit,
                shared: SharedLink?, clearShared: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var picked by rememberSaveable { mutableStateOf("") }
    var resumeAfterServer by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var fromSettings by rememberSaveable { mutableStateOf(false) }
    var providerOrigin by rememberSaveable { mutableStateOf(Screen.MAIN) }
    var providerPanel by rememberSaveable { mutableStateOf<Panel?>(null) }
    val warp by model.providers.warpSetup.collectAsStateWithLifecycle()
    val state by Tunnel.state.collectAsStateWithLifecycle()
    val saving by model.saving.collectAsStateWithLifecycle()
    val update by model.updates.state.collectAsStateWithLifecycle()
    val openUpdates by model.openUpdates.collectAsStateWithLifecycle()
    var updateOrigin by rememberSaveable { mutableStateOf(Screen.MAIN) }
    fun updates(from: Screen) {
        updateOrigin = from
        panel = null
        screen = Screen.UPDATES
    }
    LaunchedEffect(openUpdates) {
        if (openUpdates) {
            updates(Screen.MAIN)
            model.openUpdates.value = false
        }
    }
    val drafts = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(model) {
        model.messages.collectLatest { snackbar.showSnackbar(it) }
    }
    fun close() { panel = null }
    fun back() {
        if (panel != null) return close()
        when (screen) {
            Screen.MAIN -> tab = Tab.HOME
            Screen.UPDATES -> screen = updateOrigin
            Screen.APPS, Screen.NOTICES -> screen = Screen.SETTINGS
            Screen.CUSTOM -> { drafts.removeState("domain"); screen = Screen.MAIN }
            Screen.SERVER -> {
                clearShared()
                if (resumeAfterServer == "telegram") panel = Panel.TELEGRAM
                screen = when (resumeAfterServer) {
                    "custom" -> Screen.CUSTOM
                    "list" -> Screen.SERVERS
                    else -> Screen.MAIN
                }
                editing = null
                resumeAfterServer = ""
            }
            Screen.PEERS -> screen = Screen.PROTON
            Screen.PROTON, Screen.WARP -> {
                screen = providerOrigin
                panel = providerPanel
                providerPanel = null
            }
            Screen.FINDER_OPTIONS -> screen = Screen.FINDER
            Screen.PRIORITY, Screen.EVENTS, Screen.FINDER -> screen = Screen.SERVERS
            Screen.SERVERS -> {
                screen = if (fromSettings) Screen.SETTINGS else Screen.MAIN
                fromSettings = false
            }
            else -> screen = Screen.MAIN
        }
    }
    fun addServer(after: String = "") {
        resumeAfterServer = after
        close()
        screen = Screen.SERVER
    }
    fun setup(mode: Route) {
        if (mode == Route.VLESS) return addServer("custom")
        if (mode == Route.WARP && profile.warp == null) return model.providers.requestWarp(WarpTarget.Setup)
        providerOrigin = screen
        providerPanel = panel
        close()
        screen = if (mode == Route.WARP) Screen.WARP else Screen.PROTON
    }
    fun server() {
        if (profile.usesProton() && !profile.usesServer()) return setup(Route.PROTON)
        if (profile.usesWarp() && !profile.usesServer()) return setup(Route.WARP)
        fromSettings = false
        screen = Screen.SERVERS
    }
    warp?.let { request ->
        when (request.step) {
            WarpStep.Consent, WarpStep.Failed -> Unit
            WarpStep.Working -> LaunchedEffect(request) {
                close()
                if (screen != Screen.PROTON && screen != Screen.WARP)
                    snackbar.showSnackbar("Подключаем WARP…", duration = SnackbarDuration.Indefinite)
            }
            // A system VPN prompt must only be launched from a resumed Activity.
            WarpStep.Applied -> LifecycleResumeEffect(request) {
                if (model.providers.dismissWarp(request)) {
                    if (request.target is WarpTarget.Domain && screen == Screen.CUSTOM &&
                        (picked == request.target.previous || picked == request.target.name)) back()
                    if (request.startVpn) connect()
                    model.messages.tryEmit(when (request.target) {
                        WarpTarget.Telegram -> "WARP выбран для резерва Telegram"
                        WarpTarget.Setup -> "WARP готов"
                        is WarpTarget.Full -> if (request.target.mode == Route.PROTON) "Выбран Proton VPN" else "Выбран WARP"
                        else -> "Маршрут сохранён"
                    })
                }
                onPauseOrDispose { }
            }
        }
    }
    LaunchedEffect(shared) {
        if (shared != null) {
            editing = null
            fromSettings = false
            tab = Tab.HOME
            addServer()
        }
    }
    BackHandler(enabled = tab != Tab.HOME || screen != Screen.MAIN || panel != null, onBack = ::back)

    val background = if (screen == Screen.MAIN && tab == Tab.HOME) paint.panel else paint.bg
    Box(Modifier.fillMaxSize().background(background).safeDrawingPadding().wrapContentWidth()
        .widthIn(max = 610.dp).fillMaxWidth()) {
        when (screen) {
            Screen.MAIN -> Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    when (tab) {
                        Tab.HOME -> Home(profile, state, !saving, toggle,
                            { screen = Screen.SETTINGS }, { panel = Panel.PRESET }, ::server,
                            update.release?.version) { updates(Screen.MAIN) }
                        Tab.RULES -> Rules(model.catalog, profile,
                            choose = { panel = Panel.PRESET },
                            checkRules = { updates(Screen.MAIN); model.checkCatalog() },
                            edit = { id, custom ->
                                picked = id
                                if (custom) screen = Screen.CUSTOM else panel = Panel.ROUTE
                            })
                        Tab.CHECKS -> CheckPage(model, state)
                    }
                }
                Navigation(tab) { tab = it }
            }
            Screen.UPDATES -> UpdatePage(model, update, state.phase != Phase.Down, ::back)
            Screen.SETTINGS -> Settings(profile, update.release?.version, ::back, { panel = it }) {
                fromSettings = it == Screen.SERVERS
                if (it == Screen.UPDATES) updates(Screen.SETTINGS)
                else if (it == Screen.WARP || it == Screen.PROTON) setup(if (it == Screen.WARP) Route.WARP else Route.PROTON)
                else screen = it
            }
            Screen.WARP -> WarpPage(model, profile, ::back)
            Screen.PROTON -> ProtonPage(model, profile, ::back) { screen = Screen.PEERS }
            Screen.PEERS -> ProtonDirectoryPage(model.providers, profile, ::back)
            Screen.NOTICES -> Notices(::back)
            Screen.APPS -> AppsPage(model, profile, ::back)
            Screen.CUSTOM -> drafts.SaveableStateProvider("domain") {
                DomainPage(model, profile, picked, ::back, ::setup)
            }
            Screen.SERVERS -> ServersPage(model.servers, profile, state, ::back,
                edit = { id -> editing = id; addServer("list") },
                priority = { screen = Screen.PRIORITY }, history = { screen = Screen.EVENTS },
                finder = { screen = Screen.FINDER })
            Screen.FINDER -> FinderPage(model, profile, ::back) { screen = Screen.FINDER_OPTIONS }
            Screen.FINDER_OPTIONS -> FinderSettings(model, profile.finder, ::back)
            Screen.PRIORITY -> PriorityPage(model.servers, profile.library, ::back)
            Screen.EVENTS -> EventsPage(state.pool, ::back)
            Screen.SERVER -> key(shared) {
                ImportPage(model.servers, editing, shared?.value, resumeAfterServer == "full", ::back) {
                    val after = resumeAfterServer
                    resumeAfterServer = ""
                    editing = null
                    clearShared()
                    screen = when (after) {
                        "custom" -> Screen.CUSTOM
                        "route", "full", "telegram" -> Screen.MAIN
                        else -> Screen.SERVERS
                    }
                    if (after == "route") panel = Panel.ROUTE
                    if (after == "telegram") panel = Panel.TELEGRAM
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)
            .padding(horizontal = 10.dp).padding(bottom = if (screen == Screen.MAIN) 90.dp else 12.dp))
    }
    panel?.let {
        Popup(it, profile, model, picked, ::close, { next -> panel = next }, ::addServer,
            { tab = Tab.RULES }, ::setup)
    }
    warp?.let { request ->
        if (request.step == WarpStep.Consent || request.step == WarpStep.Failed)
            WarpPrompt(model.providers, request)
    }
}

@Composable
private fun Navigation(current: Tab, change: (Tab) -> Unit) {
    val p = paint
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)
        .clip(RoundedCornerShape(23.dp)).background(p.card).border(1.dp, p.line, RoundedCornerShape(23.dp)).padding(7.dp),
        horizontalArrangement = Arrangement.SpaceEvenly) {
        Tab.entries.forEach { tab ->
            val selected = current == tab
            val color by animateColorAsState(if (selected) p.primary else p.faint, label = "Tab")
            Column(Modifier.weight(1f).clip(RoundedCornerShape(17.dp))
                .background(if (selected) p.wash else p.card)
                .clickable(role = Role.Tab) { change(tab) }.semantics { this.selected = selected }
                .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Mark(tab.icon, color, 22.dp, if (selected) 2.1f else 1.8f)
                Line(tab.title, 12, if (selected) FontWeight.Bold else FontWeight.SemiBold, color)
            }
        }
    }
}
