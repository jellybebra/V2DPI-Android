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
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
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
private fun RuleRow(key: String, title: String, route: Route, profile: Profile, onClick: () -> Unit) {
    val waiting = !profile.configured(route)
    val color = if (waiting) paint.faint else routeColor(route)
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
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Line(title, 15, FontWeight.Bold, modifier = Modifier.padding(end = 5.dp), lines = 2)
            Line(label, 12, FontWeight.SemiBold, color,
                Modifier.background(paint.well, RoundedCornerShape(10.dp)).padding(horizontal = 9.dp, vertical = 6.dp))
        }
        Spacer(Modifier.width(6.dp))
        Mark(Glyph.Arrow, paint.dim, 14.dp, 2.2f)
    }
}

@Composable
fun Rules(catalog: Catalog, profile: Profile, choose: () -> Unit, checkRules: () -> Unit, edit: (String, Boolean) -> Unit) {
    val p = paint
    var search by rememberSaveable { mutableStateOf("") }
    val term = search.lowercase().trim()
    val items = catalog.services.filter { item ->
        term in item.title.lowercase() || item.domains.any { term in it }
    }
    val own = profile.custom.filterKeys { term in it }.takeIf { profile.preset == Preset.CUSTOM }.orEmpty()
    Column {
        Header("Маршруты") {
            TapIcon(Glyph.Refresh, "Проверить обновления правил", checkRules)
            Spacer(Modifier.width(10.dp))
            TapIcon(Glyph.Plus, "Добавить домен", { edit("", true) }, solid = true)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 14.dp)) {
            item {
                FilterBox(search, "Найти сервис или домен") { search = it }
                Row(Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(16.dp))
                    .clickable(onClick = choose).padding(vertical = 10.dp, horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Line("Профиль", 13, FontWeight.SemiBold, p.faint)
                    Spacer(Modifier.weight(1f))
                    Line(profile.preset.title, 14, FontWeight.Bold, p.primary)
                    Spacer(Modifier.width(5.dp))
                    Mark(Glyph.Arrow, p.primary, 14.dp, 2.2f)
                }
                if (profile.fullRoute != null) {
                    Line("Для отдельных правил выберите «Мои маршруты». Локальная сеть и исключённые приложения идут напрямую.",
                        14, FontWeight.Medium, p.faint, Modifier.padding(6.dp, 6.dp, 6.dp, 14.dp), 4)
                }
                if (own.isNotEmpty()) {
                    Block {
                        own.toList().forEachIndexed { index, (domain, mode) ->
                            if (index > 0) DividerLine(66)
                            RuleRow("custom", domain, mode, profile) { edit(domain, true) }
                        }
                    }
                    Section("Сервисы")
                }
                if (items.isEmpty() && own.isEmpty()) {
                    Block {
                        Line("Ничего не найдено", 16, FontWeight.Bold, modifier = Modifier.padding(18.dp))
                        TextButton(onClick = { edit(term, true) }, modifier = Modifier.padding(start = 6.dp, bottom = 8.dp)) {
                            Line("Добавить домен", color = p.primary)
                        }
                    }
                }
            }
            itemsIndexed(items, key = { _, service -> service.id }) { index, service ->
                val top = if (index == 0) 20.dp else 0.dp
                val bottom = if (index == items.lastIndex) 20.dp else 0.dp
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(p.card)) {
                    if (index > 0) DividerLine(66)
                    RuleRow(service.id, service.title, profile.route(service), profile) {
                        if (profile.fullRoute != null) choose() else edit(service.id, false)
                    }
                }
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
    var selected by remember { mutableStateOf(profile.excluded) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) { model.loadApps() }
    Column {
        Header("Исключения", back)
        Column(Modifier.weight(1f).padding(horizontal = 20.dp)) {
            Line("Выбранные приложения будут работать в обход V2DPI.", 14, FontWeight.Medium,
                paint.faint, Modifier.padding(start = 3.dp, bottom = 16.dp), lines = 3)
            FilterBox(query, "Найти приложение") { query = it }
            Spacer(Modifier.height(14.dp))
            if (installed == null) {
                CircularProgressIndicator(Modifier.padding(28.dp).align(Alignment.CenterHorizontally))
            } else {
                val list = remember(installed, query) {
                    val apps = installed.orEmpty()
                    val missing = profile.excluded.minus(apps.map { it.pkg }.toSet()).map { Installed(it, it) }
                    (apps + missing).filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
                        .sortedByDescending { it.pkg in profile.excluded }
                }
                if (list.isEmpty()) Line("Нет приложений", color = paint.faint, modifier = Modifier.padding(12.dp))
                LazyColumn(Modifier.clip(RoundedCornerShape(24.dp)).background(paint.card)) {
                    items(list, key = { it.pkg }) { app ->
                        val checked = app.pkg in selected
                        Row(Modifier.fillMaxWidth().clickable(role = Role.Checkbox) {
                            selected = if (checked) selected - app.pkg else selected + app.pkg
                        }.semantics { this.selected = checked }.padding(horizontal = 17.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Line(app.label, 15, FontWeight.Bold)
                                if (app.pkg != app.label) Line(app.pkg, 12, FontWeight.Medium, paint.faint)
                            }
                            Checkbox(checked, onCheckedChange = null)
                        }
                    }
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
