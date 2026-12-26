package app.v2dpi.mobile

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
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) start()
        else model.messages.tryEmit("Для подключения нужно разрешение на VPN")
    }

    private fun start() {
        runCatching { Tunnel.start(this) }.onFailure { model.messages.tryEmit("Не удалось запустить VPN") }
    }

    private fun toggle() {
        when (Tunnel.state.value.phase) {
            Phase.Down -> runCatching { VpnService.prepare(this)?.let { permission.launch(it) } ?: start() }
                .onFailure { model.messages.tryEmit("VPN недоступен на устройстве") }
            Phase.Up -> Tunnel.stop(this)
            else -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                        profile != null -> App(model, profile, ::toggle)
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

enum class Screen { MAIN, SETTINGS, APPS, SERVER, CUSTOM, NOTICES }
enum class Panel { PRESET, SERVER, ROUTE, DNS, THEME, REMOVE, RESET }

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
        text = { Text("Сохранённый сервер и маршруты будут удалены.") },
        confirmButton = { TextButton(onClick = { confirm = false; model.reload(true) }) { Text("Сбросить") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } })
}

@Composable
private fun App(model: AppModel, profile: Profile, toggle: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var picked by rememberSaveable { mutableStateOf("") }
    var resumeAfterServer by rememberSaveable { mutableStateOf("") }
    val state by Tunnel.state.collectAsStateWithLifecycle()
    val saving by model.saving.collectAsStateWithLifecycle()
    val drafts = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(model) {
        model.messages.collect { launch { snackbar.showSnackbar(it) } }
    }
    fun close() { panel = null }
    fun back() {
        if (panel != null) return close()
        when (screen) {
            Screen.MAIN -> tab = Tab.HOME
            Screen.APPS, Screen.NOTICES -> screen = Screen.SETTINGS
            Screen.CUSTOM -> { drafts.removeState("domain"); screen = Screen.MAIN }
            Screen.SERVER -> {
                screen = if (resumeAfterServer == "custom") Screen.CUSTOM else Screen.MAIN
                resumeAfterServer = ""
            }
            else -> screen = Screen.MAIN
        }
    }
    fun addServer(after: String = "") {
        resumeAfterServer = after
        close()
        screen = Screen.SERVER
    }
    fun server() {
        if (profile.server == null) addServer() else panel = Panel.SERVER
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
                            { screen = Screen.SETTINGS }, { panel = Panel.PRESET }, ::server)
                        Tab.RULES -> Rules(model.catalog, profile,
                            choose = { panel = Panel.PRESET },
                            edit = { id, custom ->
                                picked = id
                                if (custom) screen = Screen.CUSTOM else panel = Panel.ROUTE
                            })
                        Tab.CHECKS -> CheckPage(model, state)
                    }
                }
                Navigation(tab) { tab = it }
            }
            Screen.SETTINGS -> Settings(profile, ::back, { panel = it }, { screen = it })
            Screen.NOTICES -> Notices(::back)
            Screen.APPS -> AppsPage(model, profile, ::back)
            Screen.CUSTOM -> drafts.SaveableStateProvider("domain") {
                DomainPage(model, profile, picked, ::back) { addServer("custom") }
            }
            Screen.SERVER -> ImportPage(profile, ::back) { value ->
                val after = resumeAfterServer
                resumeAfterServer = ""
                model.save { it.copy(server = value, preset = if (after == "full") Preset.FULL else it.preset) }
                screen = if (after == "custom") Screen.CUSTOM else Screen.MAIN
                if (after == "route") panel = Panel.ROUTE
                if (after.isBlank()) panel = Panel.PRESET
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)
            .padding(horizontal = 10.dp).padding(bottom = if (screen == Screen.MAIN) 90.dp else 12.dp))
    }
    panel?.let {
        Popup(it, profile, model, picked, ::close, { next -> panel = next }, ::addServer,
            { tab = Tab.RULES })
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
