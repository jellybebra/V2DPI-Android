package app.v2dpi.mobile

import android.Manifest
import androidx.core.content.edit
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import kotlinx.coroutines.*

@Composable
fun Header(title: String, back: (() -> Unit)? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 13.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) {
            TapIcon(Glyph.Back, "Назад", back)
            Spacer(Modifier.width(14.dp))
        }
        Line(title, if (back == null) 28 else 23, FontWeight.Bold, modifier = Modifier.weight(1f), lines = 2)
        action()
    }
}

@Composable
fun FilterBox(value: String, hint: String, update: (String) -> Unit) {
    val p = paint
    BasicTextField(value, onValueChange = update,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(p.card).border(1.dp, p.line, RoundedCornerShape(17.dp)).heightIn(min = 50.dp)
            .semantics { contentDescription = hint },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
        singleLine = true, textStyle = TextStyle(color = p.ink, fontFamily = inter, fontSize = 15.sp),
        cursorBrush = SolidColor(p.primary), decorationBox = { input ->
            Row(Modifier.padding(start = 16.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Mark(Glyph.Search, p.faint, 20.dp)
                Spacer(Modifier.width(9.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isBlank()) Line(hint, 14, FontWeight.Medium, p.faint)
                    input()
                }
                if (value.isNotEmpty()) IconButton(onClick = { update("") },
                    modifier = Modifier.semantics { contentDescription = "Очистить" }) {
                    Mark(Glyph.Close, p.faint, 19.dp)
                }
            }
        })
}

@Composable
fun Section(label: String) {
    Line(label, 13, FontWeight.SemiBold, paint.faint, Modifier.padding(start = 5.dp, top = 19.dp, bottom = 10.dp))
}

@Composable
fun routeColor(route: Route) = when (route) {
    Route.DPI -> paint.primary
    Route.VLESS, Route.WARP, Route.PROTON -> paint.primary
    Route.DIRECT -> paint.faint
}

@Composable
private fun ListFilter(allLabel: String, filteredLabel: String, filtered: Boolean, change: (Boolean) -> Unit) {
    val p = paint
    Row(Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min)
        .background(p.well, RoundedCornerShape(16.dp)).padding(4.dp)) {
        for (option in listOf(false, true)) {
            val selected = option == filtered
            Box(Modifier.weight(if (option) 1.65f else 1f).fillMaxHeight().heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp)).background(if (selected) p.primary else p.well)
                .selectable(selected, role = Role.RadioButton) { change(option) }
                .padding(horizontal = 6.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                Text(if (option) filteredLabel else allLabel, fontFamily = inter, fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.Center,
                    color = if (selected) p.contrast else p.ink)
            }
        }
    }
}

@Composable
private fun RuleRow(rule: RuleMatch, profile: Profile, onClick: () -> Unit) {
    val key = rule.serviceId ?: "custom"
    val route = rule.route
    val waiting = !profile.configured(route)
    val color = if (waiting) paint.warning else routeColor(route)
    val label = when {
        waiting && route == Route.PROTON && profile.proton == null -> "Нужен .conf"
        waiting -> if (route == Route.VLESS) "Нужен VLESS" else "Нужен WARP"
        key == "telegram" && route == Route.DPI ->
            profile.telegramTunnel?.let { "WebSocket → ${it.label}" } ?: "WebSocket"
        else -> route.label
    }
    Row(Modifier.clickable(role = Role.Button, onClick = onClick).fillMaxWidth()
        .padding(horizontal = 15.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Brand(key)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Line(rule.title, 15, FontWeight.Bold, modifier = Modifier.padding(end = 5.dp), lines = 2)
                Line(label, 12, FontWeight.SemiBold, color, Modifier
                    .background(if (waiting) color.copy(alpha = .09f) else paint.well, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 6.dp), lines = 2)
            }
            rule.matchedDomain?.let {
                Line(it, 13, FontWeight.Medium, paint.faint, Modifier.padding(top = 4.dp), lines = 2)
            }
        }
        Spacer(Modifier.width(6.dp))
        Mark(Glyph.Arrow, paint.dim, 14.dp, 2.2f)
    }
}

@Composable
fun Rules(catalog: Catalog, profile: Profile, choose: () -> Unit, checkRules: () -> Unit, edit: (String, Boolean) -> Unit) {
    val p = paint
    var search by rememberSaveable { mutableStateOf("") }
    var pendingOnly by rememberSaveable { mutableStateOf(false) }
    val matches = remember(catalog, profile, search) { RuleSearch(catalog, profile, search) }
    val visible = if (pendingOnly) matches.pending else matches.all
    val (custom, services) = visible.partition { it.serviceId == null }
    Column {
        Header("Маршруты") {
            TapIcon(Glyph.Refresh, "Проверить обновления правил", checkRules)
            Spacer(Modifier.width(10.dp))
            TapIcon(Glyph.Plus, "Добавить домен", { edit("", true) }, solid = true)
        }
        LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 14.dp)) {
            item {
                FilterBox(search, "Найти сервис или домен") { search = it }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button, onClick = choose).heightIn(min = 52.dp)
                    .padding(vertical = 8.dp, horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Line("Профиль", 13, FontWeight.SemiBold, p.faint)
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        Line(profile.preset.title, 14, FontWeight.Bold, p.primary, lines = 2)
                    }
                    Spacer(Modifier.width(5.dp))
                    Mark(Glyph.Arrow, p.primary, 14.dp, 2.2f)
                }
                if (profile.fullRoute != null) {
                    Line("Для отдельных правил выберите «Мои маршруты». Локальная сеть и исключённые приложения идут напрямую.",
                        14, FontWeight.Medium, p.faint, Modifier.padding(6.dp, 6.dp, 6.dp, 14.dp), 4)
                }
                ListFilter("Все · ${matches.all.size}", "Нужна настройка · ${matches.pending.size}", pendingOnly) {
                    pendingOnly = it
                }
                if (custom.isEmpty()) Spacer(Modifier.height(12.dp))
                if (visible.isEmpty()) EmptyRules(search, matches.all.size, profile,
                    reset = { search = ""; pendingOnly = false },
                    showAll = { pendingOnly = false },
                    edit = { edit(it, true) })
            }
            for (rules in listOf(custom, services)) {
                if (rules.isEmpty()) continue
                val own = rules.first().serviceId == null
                if (custom.isNotEmpty()) item { Section(if (own) "Свои домены" else "Сервисы") }
                itemsIndexed(rules, key = { _, rule -> rule.serviceId ?: rule.title }) { index, rule ->
                    val top = if (index == 0) 20.dp else 0.dp
                    val bottom = if (index == rules.lastIndex) 20.dp else 0.dp
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(p.card)) {
                        if (index > 0) DividerLine(66)
                        RuleRow(rule, profile) {
                            if (profile.fullRoute != null) choose() else edit(rule.serviceId ?: rule.title, own)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyRules(search: String, matches: Int, profile: Profile, reset: () -> Unit,
                       showAll: () -> Unit, edit: (String) -> Unit) {
    Block {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (matches > 0) {
                Line(if (search.isBlank()) "Все маршруты настроены" else "Найденные маршруты уже настроены",
                    16, FontWeight.Bold, lines = 3)
                MainButton("Показать все · $matches", onTap = showAll)
            } else {
                val candidate = domain(search)
                val existing = candidate != null && candidate in profile.custom
                Line(if (existing) "Домен в профиле «Мои маршруты»" else "Ничего не найдено",
                    16, FontWeight.Bold, lines = 2)
                if (candidate != null) {
                    Line(candidate, 14, FontWeight.Medium, paint.faint, lines = 3)
                    MainButton(if (existing) "Открыть правило" else "Добавить домен",
                        glyph = if (existing) Glyph.Globe else Glyph.Plus) { edit(candidate) }
                } else {
                    Line("Проверьте название сервиса или введите домен без https:// и пути.",
                        14, FontWeight.Medium, paint.faint, lines = 4)
                }
                TextButton(onClick = reset) { Line("Сбросить поиск", 14) }
            }
        }
    }
}

@Composable
fun OptionRow(glyph: Glyph, title: String, value: String = "", color: Color = paint.primary, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 15.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        TintIcon(glyph, color)
        Spacer(Modifier.width(12.dp))
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(3.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Line(title, 15, FontWeight.Bold, modifier = Modifier.padding(end = 5.dp), lines = 2)
            if (value.isNotEmpty()) Line(value, 13, FontWeight.Medium, paint.faint, lines = 2)
        }
        Spacer(Modifier.width(6.dp))
        Mark(Glyph.Arrow, paint.dim, 16.dp, 2f)
    }
}

@Composable
internal fun NotificationsSetting(channel: String? = null) {
    val context = LocalContext.current
    val notifications = context.getSystemService(NotificationManager::class.java)
    fun enabled() = notifications.areNotificationsEnabled() && (channel == null ||
        notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE)
    var allowed by remember { mutableStateOf(enabled()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = enabled() }
    LifecycleResumeEffect(channel) {
        allowed = enabled()
        onPauseOrDispose { }
    }
    OptionRow(Glyph.Bell, "Уведомления", if (allowed) "Вкл." else "Выкл.") {
        val ui = context.getSharedPreferences("ui", 0)
        if (!notifications.areNotificationsEnabled() && !ui.getBoolean("asked", false)) {
            ui.edit { putBoolean("asked", true) }
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val settings = if (channel != null && notifications.areNotificationsEnabled() &&
                notifications.getNotificationChannel(channel) != null)
                Intent(AndroidSettings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(AndroidSettings.EXTRA_CHANNEL_ID, channel)
            else Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
            context.startActivity(settings.putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
}

@Composable
fun Settings(profile: Profile, upgrade: String?, back: () -> Unit, panel: (Panel) -> Unit, page: (Screen) -> Unit) {
    Column {
        Header("Настройки", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Section("Сеть")
            Block {
                OptionRow(Glyph.Server, "Серверы и подписки") { page(Screen.SERVERS) }
                DividerLine(69)
                OptionRow(Glyph.Cloud, "WARP", when {
                    profile.usesWarp() -> "В профиле"
                    profile.warp?.ready == true -> "Настроен"
                    profile.warp != null -> "Завершить"
                    else -> ""
                }) { page(Screen.WARP) }
                DividerLine(69)
                OptionRow(Glyph.Shield, "Proton VPN", profile.proton?.peer?.name.orEmpty()) { page(Screen.PROTON) }
                DividerLine(69)
                OptionRow(Glyph.Globe, "DNS", profile.resolver.label) { panel(Panel.DNS) }
                DividerLine(69)
                val count = profile.excluded.size
                OptionRow(Glyph.Apps, "Исключения", if (count == 0) "Нет" else count.toString(), paint.primary) { page(Screen.APPS) }
            }
            Section("Приложение")
            Block {
                OptionRow(Glyph.Moon, "Тема", profile.theme.label, paint.primary) { panel(Panel.THEME) }
                DividerLine(69)
                NotificationsSetting()
                DividerLine(69)
                OptionRow(Glyph.Download, "Обновления", upgrade?.let { "Доступна $it" }.orEmpty()) { page(Screen.UPDATES) }
                DividerLine(69)
                OptionRow(Glyph.Info, "О приложении", BuildConfig.VERSION_NAME, paint.good) { page(Screen.NOTICES) }
            }
            if (profile.hasRules()) {
                Spacer(Modifier.height(20.dp))
                Block {
                    OptionRow(Glyph.Refresh, "Сбросить мои маршруты", color = paint.warning) { panel(Panel.RESET) }
                }
            }
        }
    }
}

@Composable
fun AppsPage(model: AppModel, profile: Profile, back: () -> Unit) {
    val installed by model.apps.collectAsStateWithLifecycle()
    var selected by rememberSaveable(stateSaver = Saver<Set<String>, ArrayList<String>>(
        save = { ArrayList(it) }, restore = { it.toSet() }
    )) { mutableStateOf(profile.excluded) }
    var query by rememberSaveable { mutableStateOf("") }
    var onlySelected by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadApps() }
    // Keep saved and restored exclusions editable even when an app loses its launcher entry.
    val apps = remember(installed, profile.excluded) {
        val available = installed.orEmpty()
        val missing = (profile.excluded + selected - available.map { it.pkg }.toSet()).map { Installed(it, it) }
        (available + missing).sortedByDescending { it.pkg in profile.excluded }
    }
    val visible = remember(apps, query, onlySelected, selected) {
        val term = query.trim()
        apps.filter { (!onlySelected || it.pkg in selected) &&
            (it.label.contains(term, true) || it.pkg.contains(term, true)) }
    }
    Column(Modifier.fillMaxSize()) {
        Header("Исключения", back)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp)) {
            item {
                Line("Выбранные приложения работают в обход V2DPI.", 14, FontWeight.Medium,
                    paint.faint, Modifier.padding(start = 3.dp, bottom = 16.dp), lines = 4)
                FilterBox(query, "Найти приложение") { query = it }
                Spacer(Modifier.height(10.dp))
                ListFilter("Все · ${apps.size}", "Выбрано · ${selected.size}", onlySelected) { onlySelected = it }
                Spacer(Modifier.height(14.dp))
            }
            if (installed == null) item {
                Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (visible.isEmpty()) item {
                Block {
                    val title = when {
                        apps.isEmpty() -> "Нет доступных приложений"
                        onlySelected && selected.isEmpty() -> "Нет выбранных приложений"
                        onlySelected -> "Среди выбранных нет совпадений"
                        else -> "Ничего не найдено"
                    }
                    Line(title, 16, FontWeight.Bold, modifier = Modifier.padding(18.dp), lines = 3)
                    if (apps.isNotEmpty()) TextButton(onClick = {
                        query = ""
                        onlySelected = false
                    }, modifier = Modifier.padding(start = 6.dp, bottom = 8.dp)) {
                        Line("Показать все", color = paint.primary)
                    }
                }
            } else itemsIndexed(visible, key = { _, app -> app.pkg }) { index, app ->
                val checked = app.pkg in selected
                val top = if (index == 0) 20.dp else 0.dp
                val bottom = if (index == visible.lastIndex) 20.dp else 0.dp
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(paint.card)
                    .toggleable(checked, role = Role.Checkbox, onValueChange = {
                        selected = if (it) selected + app.pkg else selected - app.pkg
                    }).padding(horizontal = 17.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Line(app.label, 15, FontWeight.Bold, lines = 2)
                        if (app.pkg != app.label) Line(app.pkg, 12, FontWeight.Medium, paint.faint, lines = 2)
                    }
                    Checkbox(checked, onCheckedChange = null)
                }
            }
        }
        Box(Modifier.padding(20.dp)) {
            MainButton("Сохранить", enabled = selected != profile.excluded) {
                model.save { it.copy(excluded = selected) }
                back()
            }
        }
    }
}
