package app.v2dpi.mobile

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val eventClock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

@Composable
internal fun FinderRow(open: () -> Unit) {
    val state by Finder.state.collectAsStateWithLifecycle()
    Block { OptionRow(Glyph.Search, "Поиск бесплатных серверов", if (state.running) "Идёт поиск" else "", onClick = open) }
}

@Composable
private fun ResultCard(hit: FinderHit, saved: Boolean, now: Long, add: () -> Unit) {
    val fresh = hit.fresh(maxOf(now, hit.last))
    val details = buildList {
        add(hit.server.transportName)
        if (hit.result.udp) add("UDP")
        fun rate(n: Long) = String.format(Locale.forLanguageTag("ru"), "%.1f", n / 1000.0)
        val speeds = listOfNotNull(
            if (hit.result.kbps > 0) "↓ ${rate(hit.result.kbps)}" else null,
            if (hit.result.upload > 0) "↑ ${rate(hit.result.upload)}" else null,
        )
        if (speeds.isNotEmpty()) add(speeds.joinToString(" ") + " Мбит/с")
        if (!fresh) add("Замер устарел")
        else if (!hit.ready) add("${hit.times.size} из 3")
    }.joinToString(" · ")
    val canAdd = !saved && fresh && hit.ready
    Block {
        Row(Modifier.fillMaxWidth().clickable(enabled = canAdd, onClickLabel = "Добавить сервер", onClick = add)
            .padding(horizontal = 15.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Line(hit.title, 16, FontWeight.Bold, lines = 2)
                Line(details, 13, FontWeight.Medium, paint.faint, lines = 2)
            }
            Spacer(Modifier.width(6.dp))
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Line("${hit.latency} мс", 14)
                if (hit.ready && fresh) Line(eventClock.format(Instant.ofEpochMilli(hit.result.at)), 12,
                    FontWeight.Medium, paint.faint)
            }
            if (canAdd || saved) {
                Spacer(Modifier.width(9.dp))
                Mark(if (saved) Glyph.Check else Glyph.Plus, if (saved) paint.faint else paint.ink, 20.dp)
            }
        }
    }
    Spacer(Modifier.height(7.dp))
}

@Composable
fun FinderPage(model: AppModel, profile: Profile, back: () -> Unit, settings: () -> Unit) {
    val context = LocalContext.current
    // LazyColumn can request its item keys before the parent recomposes.
    // Capture one value now so it cannot mix new ready rows with old pending rows.
    val state = Finder.state.collectAsStateWithLifecycle().value
    val options = profile.finder
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<FinderHit?>(null) }
    var history by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state.hits) {
        while (state.hits.any { it.fresh(SystemClock.elapsedRealtime()) }) {
            now = SystemClock.elapsedRealtime()
            delay(1000)
        }
        now = SystemClock.elapsedRealtime()
    }
    Column(Modifier.fillMaxSize()) {
        Header("Бесплатные серверы", back) {
            if (!state.running) TapIcon(Glyph.Settings, "Настройки поиска", settings)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 25.dp)) {
            item {
                if (state.status.isEmpty()) {
                    InfoCard(Glyph.Search, "VLESS · REALITY",
                        "Три успешные проверки за 30 секунд или дольше. Добавляйте только те серверы, которым доверяете.")
                } else {
                    val counts = buildList {
                        if (state.total > 0) add("Проверено ${state.checked} из ${state.total}")
                        if (state.loaded + state.failed > 0) add("Списки ${state.loaded}/${options.active.count { !it.rawNode }}")
                    }
                    InfoCard(Glyph.Pulse, state.status, counts.joinToString(" · ").ifEmpty { "VLESS · REALITY" })
                }
                if (state.running) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = paint.primary, trackColor = paint.line)
                }
                Spacer(Modifier.height(14.dp))
                if (state.running) MainButton("Остановить поиск", glyph = Glyph.Close) { Finder.stop(context) }
                else MainButton(if (state.status.isEmpty()) "Начать поиск" else "Искать снова", options.active.isNotEmpty(), Glyph.Search) {
                    history = false
                    Finder.start(context)
                }
                if (!state.running && state.ready.isEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Block {
                        OptionRow(Glyph.Globe, "Страны", when (options.regions.size) {
                            0 -> "Все"
                            1 -> countryLabel(options.regions.first())
                            else -> options.regions.size.toString()
                        }, onClick = settings)
                        DividerLine(69)
                        OptionRow(Glyph.Layers, "Источники", "${options.active.size} из ${options.sources.size}", onClick = settings)
                        DividerLine(69)
                        OptionRow(Glyph.Pulse, "Проверка", if (options.udp) "HTTPS и UDP" else "HTTPS", onClick = settings)
                    }
                }
            }
            if (state.ready.isNotEmpty()) {
                item { Section("Прошли проверку") }
                items(state.ready, key = { it.server.id }) { hit ->
                    ResultCard(hit, hit.server.id in profile.library.byId, now) { confirm = hit }
                }
            }
            if (state.pending.isNotEmpty()) {
                item { Section("Ожидают подтверждения") }
                items(state.pending, key = { it.server.id }) { hit ->
                    ResultCard(hit, false, now) {}
                }
            }
            if (state.events.isNotEmpty()) item {
                Spacer(Modifier.height(12.dp))
                Block {
                    OptionRow(Glyph.Clock, "Ход поиска", if (history) "Скрыть" else "") { history = !history }
                    if (history) for ((instant, text) in state.events) {
                        DividerLine()
                        Row(Modifier.fillMaxWidth().padding(13.dp)) {
                            Line(eventClock.format(Instant.ofEpochMilli(instant)), 12, FontWeight.Medium, paint.faint)
                            Spacer(Modifier.width(9.dp))
                            Line(text, 13, FontWeight.Medium, modifier = Modifier.weight(1f), lines = 3)
                        }
                    }
                    if (history && !state.running) TextButton(onClick = Finder::clear, modifier = Modifier.fillMaxWidth()) {
                        Line("Очистить результаты", 14)
                    }
                }
            }
        }
    }
    confirm?.let { hit ->
        val first = profile.library.nodes.isEmpty()
        AlertDialog(onDismissRequest = { confirm = null }, containerColor = paint.card,
            title = { Line("Добавить сервер?", 20, FontWeight.Bold) },
            text = { Line(hit.title + " · " + hit.source + ". Владелец сервера может видеть адреса посещаемых сайтов. " +
                if (first) "Это первый сервер. Он станет выбранным для маршрутов VLESS."
                else "Текущий сервер останется выбранным.", 15, FontWeight.Medium, paint.faint, lines = 8) },
            confirmButton = { TextButton(onClick = {
                confirm = null
                scope.launch {
                    try {
                        if (!hit.fresh(SystemClock.elapsedRealtime()) || hit !in Finder.state.value.ready)
                            throw LinkError("Замер устарел. Повторите поиск.")
                        model.servers.importLink(hit.forLibrary(), null, false)
                        model.messages.tryEmit("Сервер добавлен")
                    } catch (e: LinkError) { model.messages.tryEmit(e.message.orEmpty()) }
                }
            }) { Line("Добавить") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Line("Отмена") } })
    }
}

@Composable
private fun RegionPicker(chosen: Set<String>, dismiss: () -> Unit, apply: (Set<String>) -> Unit) {
    var regions by remember { mutableStateOf(chosen) }
    var query by remember { mutableStateOf("") }
    val all = remember {
        (Locale.getISOCountries().toList() + "XK" + chosen).distinct()
            .filter { it in chosen || countryLabel(it) != it }.sortedBy { countryLabel(it) }
            .sortedByDescending { it in chosen }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Страны", dismiss) { TapIcon(Glyph.Check, "Применить", { apply(regions) }, true) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)) {
            item {
                FilterBox(query, "Страна или код") { query = it }
                Spacer(Modifier.height(12.dp))
                Block { Choice("Все страны", "", regions.isEmpty(), Glyph.Globe) { regions = emptySet() } }
                Spacer(Modifier.height(10.dp))
            }
            items(all.filter { countryLabel(it).contains(query.trim(), true) || it.contains(query.trim(), true) },
                key = { it }) { code ->
                Block { Choice(countryLabel(code), code, code in regions) {
                    regions = if (code in regions) regions - code else regions + code
                } }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
fun FinderSettings(model: AppModel, saved: FinderOptions, back: () -> Unit) {
    var options by remember { mutableStateOf(saved) }
    var region by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (region) {
        androidx.activity.compose.BackHandler { region = false }
        RegionPicker(options.regions, { region = false }) { options = options.copy(regions = it); region = false }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Header("Настройки поиска", back)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 9.dp)) {
            item {
                Block {
                    OptionRow(Glyph.Globe, "Страны", when (options.regions.size) {
                        0 -> "Все"
                        1 -> countryLabel(options.regions.first())
                        else -> options.regions.size.toString()
                    }) { region = true }
                    DividerLine()
                    Choice("Требовать UDP", "Дополнительно к HTTPS", options.udp) { options = options.copy(udp = !options.udp) }
                    DividerLine()
                    Choice("Измерять скорость", "По 256 КБ на загрузку и отправку", options.speed) {
                        options = options.copy(speed = !options.speed)
                    }
                }
                Section("Источники")
            }
            itemsIndexed(options.sources) { index, source ->
                Block {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Choice(source.label, if (source.link in defaultFeeds) "GitHub" else "", source.enabled) {
                                options = options.copy(sources = options.sources.toMutableList().apply { set(index, source.toggle()) })
                            }
                        }
                        if (source.link !in defaultFeeds) IconButton(onClick = {
                            options = options.copy(sources = options.sources - source)
                        }) { Mark(Glyph.Trash, paint.warning, 18.dp) }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            item { TextButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) { Line("Добавить источник") } }
        }
        Box(Modifier.padding(20.dp)) {
            MainButton("Сохранить") {
                scope.launch {
                    try { if (options != saved) model.saveFinder(options); back() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { model.messages.tryEmit("Не удалось сохранить параметры поиска") }
                }
            }
        }
    }
    if (adding) {
        fun close() { adding = false; error = null; link = "" }
        AlertDialog(onDismissRequest = ::close, containerColor = paint.card,
            title = { Line("Новый источник", 20, FontWeight.Bold) },
            text = {
                Column {
                    InputField(link, { link = it.take(16385); error = null }, "HTTPS или VLESS", "Вставьте ссылку", error, true)
                }
            },
            confirmButton = { TextButton(onClick = {
                try {
                    val source = FinderSource.parse(link)
                    options = options.copy(sources = options.sources + source)
                    close()
                } catch (e: LinkError) { error = e.message }
            }) { Line("Добавить") } },
            dismissButton = { TextButton(onClick = ::close) { Line("Отмена") } })
    }
}
