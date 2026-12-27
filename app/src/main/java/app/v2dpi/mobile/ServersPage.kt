package app.v2dpi.mobile

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
private val dateFormat = DateTimeFormatter.ofPattern("dd.MM · HH:mm")
private fun moment(time: Long, date: Boolean = false): String =
    (if (date) dateFormat else timeFormat).format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

@Composable
private fun SmallAction(icon: Glyph, label: String, enabled: Boolean = true, tap: () -> Unit) {
    IconButton(onClick = tap, enabled = enabled, modifier = Modifier.size(44.dp)
        .semantics { contentDescription = label }) {
        Mark(icon, if (enabled) paint.ink else paint.dim.copy(.35f), 21.dp, if (icon == Glyph.More) 3.2f else 1.8f)
    }
}

@Composable
private fun ActionsMenu(
    label: String, enabled: Boolean, measure: (() -> Unit)? = null, edit: (() -> Unit)? = null,
    remove: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        SmallAction(Glyph.More, "Действия · $label", enabled) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            containerColor = paint.card, shape = RoundedCornerShape(18.dp)) {
            if (measure != null) DropdownMenuItem(text = { Line("Проверить") }, leadingIcon = { Mark(Glyph.Pulse) },
                onClick = { open = false; measure() })
            if (edit != null) DropdownMenuItem(text = { Line("Заменить ссылку") }, leadingIcon = { Mark(Glyph.Refresh) },
                onClick = { open = false; edit() })
            DropdownMenuItem(text = { Line("Удалить", color = paint.warning) },
                leadingIcon = { Mark(Glyph.Trash, paint.warning) }, onClick = { open = false; remove() })
        }
    }
}

private data class Removal(val group: ServerGroup, val node: Server?)

@Composable
private fun RemoveDialog(removal: Removal, last: Boolean, dismiss: () -> Unit, remove: () -> Unit) {
    val label = removal.node?.name ?: removal.group.title
    val detail = when {
        last -> "Без сервера подключения через VLESS будут недоступны."
        removal.node == null -> "Серверы из других подписок и добавленные вручную сохранятся."
        removal.group.source != null -> "Сервер может вернуться при обновлении подписки."
        else -> ""
    }
    AlertDialog(onDismissRequest = dismiss, containerColor = paint.card,
        title = { Line(if (removal.node == null) "Удалить подписку?" else "Удалить сервер?", 22,
            FontWeight.Bold, lines = 2) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Line(label, 16, FontWeight.Bold, lines = 2)
            if (detail.isNotEmpty()) Line(detail, 14, FontWeight.Medium, paint.faint, lines = 5)
        } },
        confirmButton = { TextButton(onClick = remove) { Line("Удалить", color = paint.warning) } },
        dismissButton = { TextButton(onClick = dismiss) { Line("Отмена") } })
}

@Composable
private fun AutoCard(profile: Profile, state: Status, enabled: Boolean, priority: () -> Unit, history: () -> Unit) {
    val library = profile.library
    val pool = state.pool
    val active = library.byId[pool.active]
    val detail = when {
        !library.automatic -> "Вручную · ${library.preferred?.name}"
        !profile.usesServer() -> "В профиле нет правил VLESS"
        state.phase != Phase.Up -> "Основной · ${library.preferred?.name}"
        active != null -> "Сейчас · ${active.name}"
        state.serverFailed -> "Нет доступных серверов"
        else -> "Выбор сервера…"
    }
    Block {
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = priority)
            .padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            TintIcon(Glyph.Route)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Line("Автопереключение", 16, FontWeight.Bold, lines = 2)
                Line(detail, 13, FontWeight.Medium, if (state.serverFailed && library.automatic) paint.warning else paint.faint)
            }
            Mark(Glyph.Arrow, paint.dim, 16.dp, 2f)
        }
        if (library.automatic && pool.events.isNotEmpty()) {
            DividerLine()
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = history)
                .padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Mark(Glyph.Clock, paint.faint, 18.dp)
                Spacer(Modifier.width(9.dp))
                Line("История выбора", 14, modifier = Modifier.weight(1f))
                Line(moment(pool.events.first().at), 13, FontWeight.Medium, paint.faint)
                Spacer(Modifier.width(6.dp))
                Mark(Glyph.Arrow, paint.dim, 16.dp, 2f)
            }
        }
    }
}

@Composable
private fun GroupHeader(group: ServerGroup, expanded: Boolean, enabled: Boolean, toggle: () -> Unit,
                        measure: () -> Unit, refresh: () -> Unit, remove: () -> Unit) {
    val source = group.source
    Row(Modifier.fillMaxWidth().padding(top = 15.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClick = toggle)
            .padding(vertical = 7.dp, horizontal = 5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Line(group.title, 15, FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(6.dp))
                Mark(if (expanded) Glyph.Down else Glyph.Arrow, paint.faint, 15.dp)
            }
            if (source != null) {
                Line(moment(group.updated, true) + if (group.skipped > 0) " · пропущено ${group.skipped}" else "",
                    12, FontWeight.Medium, paint.faint, lines = 2)
            }
        }
        SmallAction(Glyph.Pulse, "Проверить · ${group.title}", enabled, measure)
        if (source != null) {
            SmallAction(Glyph.Refresh, "Обновить · ${group.title}", enabled, refresh)
            ActionsMenu(group.title, enabled, remove = remove)
        }
    }
}

@Composable
private fun NodeRow(node: Server, selected: Boolean, rank: Int, result: Probe?, waiting: Boolean, enabled: Boolean,
                    onChoose: () -> Unit, measure: () -> Unit, edit: (() -> Unit)?, remove: () -> Unit) {
    val p = paint
    val failed = !waiting && result != null && result.health in listOf(Health.HTTPS, Health.DNS)
    val color = if (failed) p.warning else p.faint
    Block {
        Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = enabled, role = Role.RadioButton, onClick = onChoose)
                .semantics { this.selected = selected }
                .padding(start = 16.dp, top = 14.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(24.dp).clip(CircleShape)
                    .background(if (selected) p.ink else p.card)
                    .border(1.5.dp, if (selected) p.ink else p.line, CircleShape),
                    contentAlignment = Alignment.Center) {
                    if (selected) Mark(Glyph.Check, p.contrast, 16.dp, 2.4f)
                    else if (rank > 0) Line(rank.toString(), 12, FontWeight.Bold, p.faint)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Line(node.name, 16, FontWeight.Bold, lines = 2)
                    val hint = when {
                        waiting -> "Проверка…"
                        result?.health == Health.WAIT -> result.label
                        result != null -> result.label + " · " + moment(result.at)
                        rank == 1 -> "Основной · " + node.security
                        rank > 1 -> "Резерв · " + node.security
                        else -> node.transportName + " · " + node.security
                    }
                    Line(hint, 13, FontWeight.Medium, color, lines = 2)
                }
            }
            ActionsMenu(node.name, enabled, measure, edit, remove)
        }
    }
}

@Composable
fun ServersPage(actions: ServerActions, profile: Profile, state: Status, back: () -> Unit, edit: (String?) -> Unit,
                priority: () -> Unit, history: () -> Unit, finder: () -> Unit) {
    val lib = profile.library
    val measurements by actions.measurements.collectAsStateWithLifecycle()
    val work by actions.busy.collectAsStateWithLifecycle()
    val free = work == null
    var removal by remember { mutableStateOf<Removal?>(null) }
    var query by remember { mutableStateOf("") }
    val collapsed = remember { mutableStateListOf<Subscription?>() }
    val active = if (!lib.automatic) lib.selected else if (state.phase == Phase.Up) state.pool.active else null
    val showSearch = lib.nodes.size > 8
    val filter = if (showSearch) query.trim() else ""
    val groups = remember(lib, filter) {
        lib.groups.mapNotNull { g ->
            val list = if (g.title.contains(filter, true)) g.nodes else g.nodes.filter { it.name.contains(filter, true) }
            if (list.isEmpty()) null else g to list
        }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Серверы", back) {
            if (lib.nodes.isNotEmpty() && free) {
                TapIcon(Glyph.Pulse, "Проверить все серверы", { actions.measure(lib.nodes) })
                Spacer(Modifier.width(9.dp))
            }
            if (free && lib.nodes.isNotEmpty()) TapIcon(Glyph.Plus, "Добавить сервер или подписку", { edit(null) }, true)
            else if (work?.test == true) TapIcon(Glyph.Close, "Остановить проверку", actions::cancelTest)
        }
        val progress = work
        if (progress != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = paint.ink, trackColor = paint.line)
            Line(if (progress.test) "Осталось проверить · ${progress.ids.size}" else progress.label,
                13, color = paint.faint, modifier = Modifier.padding(start = 24.dp, top = 7.dp, bottom = 9.dp))
        }
        if (lib.nodes.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                MainButton("Сервер или подписка", glyph = Glyph.Plus) { edit(null) }
                Spacer(Modifier.height(14.dp))
                FinderRow(finder)
            }
        } else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 22.dp)) {
            item {
                FinderRow(finder)
                Spacer(Modifier.height(10.dp))
            }
            if (lib.nodes.size > 1) item {
                AutoCard(profile, state, free, priority, history)
            }
            if (showSearch) item {
                Spacer(Modifier.height(14.dp))
                FilterBox(query, "Найти сервер или подписку") { query = it }
            }
            if (groups.isEmpty()) item { Section("Ничего не найдено") }
            groups.forEach { (group, nodes) ->
                val source = group.source
                val open = filter.isNotEmpty() || source !in collapsed
                item {
                    GroupHeader(group, open, free, toggle = {
                        if (source in collapsed) collapsed.remove(source) else collapsed.add(source)
                    }, measure = { actions.measure(group.nodes) },
                        refresh = { source?.let(actions::refresh) }, remove = { removal = Removal(group, null) })
                }
                if (open) items(nodes) { node ->
                    val live = state.pool.results[node.id]
                    val result = listOfNotNull(live, measurements[node.id]).maxByOrNull { it.at }
                    val rank = if (lib.automatic) lib.priority.indexOf(node.id) + 1 else 0
                    NodeRow(node, node.id == active, rank, result, work?.ids?.contains(node.id) == true, free,
                        onChoose = { actions.choose(node) }, measure = { actions.measure(listOf(node)) },
                        edit = if (source == null) ({ edit(node.id) }) else null,
                        remove = { removal = Removal(group, node) })
                    Spacer(Modifier.height(7.dp))
                }
            }
        }
    }
    removal?.let { target ->
        val last = lib.groups.size == 1 && (target.node == null || lib.nodes.size == 1)
        RemoveDialog(target, last, { removal = null }) {
            removal = null
            actions.remove(target.group, target.node?.id)
        }
    }
}

@Composable
fun PriorityPage(actions: ServerActions, library: ServerLibrary, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    var ids by rememberSaveable { mutableStateOf<List<String>>(library.suggestedOrder()) }
    val chosen = ids.mapNotNull { library.byId[it] }
    val available = library.nodes.filterNot { it.id in ids }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun swap(index: Int, to: Int) {
        ids = ArrayList(ids).apply { add(to, removeAt(index)) }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Приоритеты", back)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp)) {
            item {
                Line("Сверху основной сервер. После двух сбоев V2DPI выберет резервный и вернётся к основному через минуту стабильной работы.",
                    14, FontWeight.Medium, paint.faint, Modifier.padding(start = 5.dp, end = 5.dp, bottom = 16.dp), 7)
            }
            itemsIndexed(chosen, key = { _, node -> node.id }) { index, node ->
                Block {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line((index + 1).toString(), 15, FontWeight.Bold, paint.faint)
                        Spacer(Modifier.width(14.dp))
                        Line(node.name, 15, FontWeight.Bold, modifier = Modifier.weight(1f), lines = 2)
                        SmallAction(Glyph.Up, "Выше · ${node.name}", index > 0 && !busy) { swap(index, index - 1) }
                        SmallAction(Glyph.Down, "Ниже · ${node.name}", index + 1 < chosen.size && !busy) { swap(index, index + 1) }
                        SmallAction(Glyph.Close, "Убрать из списка · ${node.name}", !busy) {
                            ids = ids - node.id
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            item {
                val note = if (chosen.size < 2) "Выберите хотя бы два сервера" else
                    "Проверка HTTPS и UDP каждые 10 секунд. Для перехода в ручной режим выберите сервер на предыдущем экране."
                Line(note, 13, FontWeight.Medium, paint.faint, Modifier.padding(6.dp), 7)
            }
            if (available.isNotEmpty()) {
                item {
                    Section(if (chosen.size == ServerLibrary.MAX_AUTO) "Выбрано ${ServerLibrary.MAX_AUTO} из ${ServerLibrary.MAX_AUTO}" else "Добавить в список")
                    if (available.size > 8) FilterBox(query, "Поиск сервера") { query = it }
                }
                items(available.filter { available.size <= 8 || it.name.contains(query, true) }) { node ->
                    val canAdd = !busy && chosen.size < ServerLibrary.MAX_AUTO
                    Row(Modifier.fillMaxWidth().clickable(enabled = canAdd) { ids = ids + node.id }
                        .padding(vertical = 15.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Line(node.name, 15, color = if (canAdd) paint.ink else paint.faint, modifier = Modifier.weight(1f))
                        Mark(Glyph.Plus, paint.faint, 18.dp)
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            error?.let { Line(it, 13, FontWeight.Medium, paint.warning, Modifier.padding(bottom = 8.dp), 3) }
            MainButton(when {
                busy -> "Проверка…"
                library.automatic -> "Сохранить порядок"
                else -> "Включить автопереключение"
            }, enabled = chosen.size >= 2 && !busy) {
                scope.launch {
                    error = null
                    busy = true
                    try { actions.auto(chosen.map { it.id }); back() }
                    catch (e: LinkError) { error = e.message }
                    finally { busy = false }
                }
            }
        }
    }
}

@Composable
fun EventsPage(pool: PoolState, back: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Header("История выбора", back)
        LazyColumn(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 5.dp)) {
            item {
                Line("Последние 32 события текущего подключения", 14, FontWeight.Medium, paint.faint,
                    Modifier.padding(start = 4.dp, bottom = 14.dp), 2)
            }
            if (pool.events.isEmpty()) item { Section("Нет событий") }
            items(pool.events) { e ->
                Block {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Line(e.name, 16, FontWeight.Bold, modifier = Modifier.weight(1f))
                            Line(moment(e.at), 13, FontWeight.Medium, paint.faint)
                        }
                        Line(e.reason, 14, FontWeight.Medium, paint.faint, lines = 2)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
