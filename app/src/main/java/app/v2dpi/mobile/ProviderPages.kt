package app.v2dpi.mobile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val time = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

private fun ExitCheck.description(route: Route): String {
    val result = when {
        !ok -> "Нет ответа"
        !passed(route) -> "Маршрут не подтверждён"
        else -> "${countryLabel(country)} · $ms мс" + if (!udp) " · нет UDP" else ""
    }
    return result + " · " + time.format(Instant.ofEpochMilli(at))
}

@Composable
internal fun InfoCard(icon: Glyph, title: String, detail: String, problem: Boolean = false) {
    Block {
        Row(Modifier.padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
            TintIcon(icon)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Line(title, 17, FontWeight.Bold, lines = 2)
                Line(detail, 14, FontWeight.Medium, if (problem) paint.warning else paint.faint, lines = 4)
            }
        }
    }
}

@Composable
private fun ExternalLink(label: String, url: String) {
    val uris = LocalUriHandler.current
    var failed by remember { mutableStateOf(false) }
    TextButton(onClick = { failed = runCatching { uris.openUri(url) }.isFailure },
        modifier = Modifier.fillMaxWidth()) { Line(if (failed) url else label, 14, color = paint.primary, lines = 3) }
}

@Composable
internal fun WarpPrompt(actions: ProviderActions, request: WarpSetup) {
    val target = request.target
    val failed = request.step == WarpStep.Failed
    val title = when {
        failed -> "WARP не подключён"
        target == WarpTarget.Telegram -> "Резерв Telegram"
        target == WarpTarget.Setup -> "Cloudflare WARP"
        else -> "Подключить WARP?"
    }
    val detail = when (target) {
        WarpTarget.Setup -> "Маршруты останутся прежними."
        WarpTarget.Telegram -> "Telegram будет использовать WARP только при сбое прямого подключения."
        is WarpTarget.Full -> if (target.mode == Route.PROTON)
            "Включится профиль «Всё через Proton VPN». Для соединения с Proton используется WARP."
            else "Включится профиль «Всё через WARP»."
        is WarpTarget.Rule -> "${target.service.title} будет работать через ${target.mode.label} в профиле «Мои маршруты»."
        is WarpTarget.Domain -> "Для ${target.name} и поддоменов включится ${target.mode.label}."
    }
    val label = when {
        failed -> "Повторить"
        target == WarpTarget.Setup -> "Принять и проверить"
        else -> "Принять и подключить"
    }
    fun cancel() { actions.dismissWarp(request) }
    Dialog(onDismissRequest = ::cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Block(Modifier.widthIn(max = 440.dp).padding(horizontal = 18.dp, vertical = 16.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 21.dp, bottom = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TintIcon(Glyph.Cloud)
                    Spacer(Modifier.width(12.dp))
                    Line(title, 20, FontWeight.Bold, lines = 3)
                }
                Spacer(Modifier.height(15.dp))
                Line(request.problem ?: detail, 15, FontWeight.Medium, lines = 12)
                if (!failed) {
                    Line("Принимая условия WARP, вы разрешаете Cloudflare зарегистрировать это устройство. Закрытый ключ останется в приложении.",
                        14, FontWeight.Medium, paint.faint, Modifier.padding(top = 10.dp), lines = 12)
                    ExternalLink("Условия Cloudflare WARP", "https://www.cloudflare.com/application/terms/")
                } else Spacer(Modifier.height(18.dp))
                MainButton(label) { actions.continueWarp(request, consented = true) }
                TextButton(onClick = ::cancel, modifier = Modifier.fillMaxWidth()) { Line("Отмена") }
            }
        }
    }
}

@Composable
private fun WorkStatus(actions: ProviderActions) {
    val task by actions.busy.collectAsStateWithLifecycle()
    val canStop by actions.canStop.collectAsStateWithLifecycle()
    task?.let {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = paint.ink, trackColor = paint.line)
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp).heightIn(min = 45.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Line(it, 14, modifier = Modifier.weight(1f))
            if (canStop) TextButton(onClick = actions::stop) { Line("Остановить", 14) }
        }
    }
}

@Composable
private fun ForgetButton(actions: ProviderActions, route: Route) {
    var confirm by remember { mutableStateOf(false) }
    val warp = route == Route.WARP
    val question = if (warp) "Удалить ключ WARP?" else "Удалить настройки Proton VPN?"
    val hint = if (warp) "Ключ будет удалён с этого устройства. Маршруты WARP и Proton VPN станут недоступны."
        else "Все ключи Proton VPN будут удалены из V2DPI. Маршруты Proton VPN станут недоступны."
    TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
        Line(if (warp) "Удалить ключ WARP" else "Удалить настройки Proton VPN", 14, color = paint.warning, lines = 2)
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = paint.card,
        title = { Line(question, 20, FontWeight.Bold, lines = 3) },
        text = { Line(hint, 14, FontWeight.Medium, paint.faint, lines = 6) },
        confirmButton = { TextButton(onClick = { confirm = false; actions.forget(route) }) { Line("Удалить", color = paint.warning) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Line("Отмена") } })
}

@Composable
fun WarpPage(model: AppModel, profile: Profile, back: () -> Unit) {
    val actions = model.providers
    val work by actions.busy.collectAsStateWithLifecycle()
    val report by actions.warpStatus.collectAsStateWithLifecycle()
    val ready = profile.configured(Route.WARP)
    val pending = profile.warp != null && !ready
    val connected = Tunnel.state.collectAsStateWithLifecycle().value.phase == Phase.Up && profile.usesWarp()
    Column(Modifier.fillMaxSize()) {
        Header("WARP", back)
        WorkStatus(actions)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            InfoCard(Glyph.Cloud, when {
                connected -> "WARP используется"
                ready -> "WARP настроен"
                pending -> "Завершите регистрацию"
                else -> "Cloudflare WARP"
            }, when {
                ready -> report?.description(Route.WARP) ?: "MASQUE · HTTP/3"
                pending -> "Устройство уже зарегистрировано. Повторно создавать его не нужно."
                else -> "Для отдельных сервисов или всего трафика. Сервер VLESS не требуется."
            }, ready && report?.passed(Route.WARP) == false)
            Spacer(Modifier.height(17.dp))
            if (ready) {
                MainButton("Проверить WARP", work == null, Glyph.Pulse, actions::testWarp)
                if (profile.preset != Preset.WARP) {
                    Spacer(Modifier.height(17.dp))
                    Block {
                        OptionRow(Glyph.Globe, "Всё через WARP") {
                            if (work == null) { model.save { it.copy(preset = Preset.WARP) }; back() }
                        }
                    }
                }
            } else {
                MainButton(if (pending) "Завершить регистрацию" else "Подключить WARP", work == null) {
                    actions.requestWarp(WarpTarget.Setup)
                }
                ExternalLink("Условия Cloudflare WARP", "https://www.cloudflare.com/application/terms/")
            }
            if (profile.warp != null && work == null) ForgetButton(actions, Route.WARP)
        }
    }
}

@Composable
fun ProtonPage(model: AppModel, profile: Profile, back: () -> Unit, choose: () -> Unit) {
    val actions = model.providers
    val work by actions.busy.collectAsStateWithLifecycle()
    val results by actions.results.collectAsStateWithLifecycle()
    val account = profile.proton
    val peer = account?.peer
    val ready = profile.configured(Route.WARP)
    val measured = results[account]
    var confirmRoutes by remember { mutableStateOf(false) }
    val foreign = profile.preset == Preset.CUSTOM && profile.foreign.all { profile.routes[it] == Route.PROTON }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(actions::importFile)
    }
    fun open() {
        runCatching { launcher.launch(arrayOf("*/*")) }
            .onFailure { model.messages.tryEmit("Не удалось открыть приложение «Файлы»") }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Proton VPN", back)
        WorkStatus(actions)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            if (peer == null) {
                InfoCard(Glyph.Shield, "WireGuard через WARP",
                    "Выберите файл .conf из личного кабинета Proton VPN.")
                Spacer(Modifier.height(17.dp))
                MainButton("Выбрать файл .conf", work == null, Glyph.Plus, ::open)
                ExternalLink("Скачать .conf в Proton VPN", "https://account.protonvpn.com/downloads")
            } else {
                InfoCard(Glyph.Shield, peer.name, measured?.description(Route.PROTON)
                    ?: if (ready) "WireGuard через WARP" else "Для подключения нужен WARP",
                    measured?.passed(Route.PROTON) == false)
                Spacer(Modifier.height(17.dp))
                if (ready) MainButton("Проверить Proton VPN", work == null, Glyph.Pulse) { actions.test(listOf(peer)) }
            }
            if (!ready) {
                if (peer != null) Spacer(Modifier.height(2.dp))
                Block { OptionRow(Glyph.Cloud, "Подключить WARP") {
                    if (work == null) actions.requestWarp(WarpTarget.Setup)
                } }
            }
            if (peer != null) {
                Section("Подключение")
                Block {
                    OptionRow(Glyph.Globe, "Сервер Proton VPN", peer.name) { if (work == null) choose() }
                    DividerLine(69)
                    OptionRow(Glyph.Plus, "Добавить файл .conf") { if (work == null) open() }
                }
                if (ready) {
                    Section("Маршруты")
                    Block {
                        OptionRow(Glyph.Route, "Зарубежные сервисы", if (foreign) "Выбрано" else "") {
                            if (work == null && !foreign) confirmRoutes = true
                        }
                        DividerLine(69)
                        OptionRow(Glyph.Shield, "Всё через Proton VPN", if (profile.preset == Preset.PROTON) "Выбрано" else "") {
                            if (work == null) { model.save { it.copy(preset = Preset.PROTON) }; back() }
                        }
                    }
                }
                if (confirmRoutes) AlertDialog(onDismissRequest = { confirmRoutes = false }, containerColor = paint.card,
                    title = { Line("Зарубежные сервисы", 20, FontWeight.Bold, lines = 2) },
                    text = { Line("В профиле «Мои маршруты» ChatGPT, Claude, Gemini, Grok, Notion, Medium и Patreon " +
                        "будут использовать Proton VPN. Этот профиль станет активным.",
                        15, FontWeight.Medium, paint.faint, lines = 9) },
                    confirmButton = { TextButton(onClick = { confirmRoutes = false; actions.foreign() }) { Line("Применить") } },
                    dismissButton = { TextButton(onClick = { confirmRoutes = false }) { Line("Отмена") } })
                if (work == null) ForgetButton(actions, Route.PROTON)
            }
        }
    }
}

@Composable
fun ProtonDirectoryPage(actions: ProviderActions, profile: Profile, back: () -> Unit) {
    val account = profile.proton ?: return
    val peers by actions.directory.collectAsStateWithLifecycle()
    val results by actions.results.collectAsStateWithLifecycle()
    val work by actions.busy.collectAsStateWithLifecycle()
    val checking by actions.checking.collectAsStateWithLifecycle()
    var country by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val groups = remember(peers) { peers.groupBy { it.country } }
    val selected = groups[country].orEmpty()
    var removing by remember { mutableStateOf<ProtonAccount?>(null) }
    val filtered = selected.filter { it.name.contains(query, true) || it.city.contains(query, true) }
        .sortedBy { peer -> results[account.select(peer)]?.let { if (it.passed(Route.PROTON)) it.ms else Long.MAX_VALUE }
            ?: Long.MAX_VALUE - 1 }
    val ready = profile.configured(Route.WARP)
    LaunchedEffect(Unit) { if (peers.isEmpty() && work == null) actions.refresh() }
    fun up() { if (country.isNotEmpty()) { country = ""; query = "" } else back() }
    androidx.activity.compose.BackHandler(enabled = country.isNotEmpty()) { up() }
    Column(Modifier.fillMaxSize()) {
        Header(if (country.isEmpty()) "Сервер Proton VPN" else countryLabel(country), ::up) {
            if (work == null) {
                if (country.isEmpty()) TapIcon(Glyph.Refresh, "Обновить каталог", actions::refresh)
                else if (ready && filtered.isNotEmpty()) TapIcon(Glyph.Pulse, "Проверить все", { actions.test(filtered) })
            }
        }
        WorkStatus(actions)
        key(country) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 7.dp, bottom = 25.dp)) {
                if (country.isEmpty()) {
                    item { Section("Мои файлы") }
                    itemsIndexed(profile.protonFiles) { index, file ->
                        val fileLabel = if (file.peer.name == "Из файла") "Файл ${index + 1}" else file.peer.name
                        Block {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    Choice(fileLabel, results[file]?.description(Route.PROTON)
                                        ?: if (index == 0) "Исходный сервер" else "WireGuard",
                                        account == file, Glyph.Shield) { if (work == null) actions.select(file, back) }
                                }
                                if (index > 0) IconButton(onClick = { removing = file }, enabled = work == null) {
                                    Mark(Glyph.Trash, paint.warning, 18.dp)
                                }
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                    }
                    item { Section("Бесплатные серверы") }
                    if (groups.isEmpty() && work == null) item { MainButton("Загрузить каталог") { actions.refresh() } }
                    items(groups.keys.toList(), key = { it }) { code ->
                        val list = groups.getValue(code)
                        Block { OptionRow(Glyph.Globe, countryLabel(code),
                            if (code == account.peer.country) account.peer.name else code) { country = code } }
                        Spacer(Modifier.height(7.dp))
                    }
                } else {
                    if (selected.size > 6) item {
                        FilterBox(query, "Город или сервер") { query = it }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (filtered.isEmpty()) item { Section("Ничего не найдено") }
                    items(filtered, key = { it.name }) { peer ->
                        val report = results[account.select(peer)]
                        val state = when {
                            checking == peer -> "Проверка…"
                            report != null -> report.description(Route.PROTON)
                            else -> peer.city.ifBlank { countryLabel(peer.country) }
                        }
                        Block {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    Choice(peer.name, state, account.peer.sameEndpoint(peer)) {
                                        if (work == null) actions.select(account.select(peer), back)
                                    }
                                }
                                if (ready) {
                                    IconButton(onClick = { actions.test(listOf(peer)) }, enabled = work == null) {
                                        Mark(Glyph.Pulse, paint.faint)
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                    }
                }
            }
        }
    }
    removing?.let { file ->
        AlertDialog(onDismissRequest = { removing = null }, containerColor = paint.card,
            title = { Line("Удалить файл из V2DPI?", 20, FontWeight.Bold, lines = 3) },
            text = { Line("Оригинал .conf останется в памяти устройства.", 15, FontWeight.Medium, paint.faint, lines = 4) },
            confirmButton = { TextButton(onClick = { removing = null; actions.removeFile(file) }) {
                Line("Удалить", color = paint.warning) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Line("Отмена") } })
    }
}
