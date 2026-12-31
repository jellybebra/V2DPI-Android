package app.v2dpi.mobile

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun Choice(label: String, hint: String, chosen: Boolean, glyph: Glyph? = null,
           color: androidx.compose.ui.graphics.Color = paint.primary,
           grouped: Boolean = false, action: () -> Unit) {
    val p = paint
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .then(if (grouped) Modifier else Modifier.background(if (chosen) color.copy(.09f) else p.card))
        .clickable(role = Role.RadioButton, onClick = action).semantics { selected = chosen }
        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (glyph != null) {
            TintIcon(glyph, color)
            Spacer(Modifier.width(13.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Line(label, 16, FontWeight.Bold, lines = 2)
            if (hint.isNotEmpty()) Line(hint, 13, FontWeight.Medium, p.faint, lines = 4)
        }
        Spacer(Modifier.width(8.dp))
        if (chosen) Mark(Glyph.Check, color, 21.dp, 2.4f)
        else Box(Modifier.size(20.dp).border(1.5.dp, p.dim.copy(.54f), CircleShape))
    }
}

@Composable
fun RouteChoices(selected: Route, profile: Profile, service: Service? = null,
                 reserve: (() -> Unit)? = null, change: (Route) -> Unit) {
    val hint = when {
        service?.id == "linkedin" -> "Для www — резервный узел linkedin.com. Файлы static.licdn.com идут напрямую."
        service?.id == "steam" -> "Только магазин. Игры и загрузки идут напрямую."
        service?.id == "telegram" -> "Чаты и файлы в DC2 и DC4"
        service != null && service.directInDpi.isNotEmpty() ->
            "Напрямую для " + service.directInDpi.joinToString()
        else -> "Прямое соединение с обработкой TLS"
    }
    val showReserve = service?.id == "telegram" && selected == Route.DPI && reserve != null
    Column(if (showReserve) Modifier.clip(RoundedCornerShape(18.dp)).background(paint.primary.copy(.09f)) else Modifier) {
        Choice(if (service?.id == "telegram") "WebSocket" else "Обход DPI", hint,
            selected == Route.DPI, Glyph.Bolt, paint.primary, grouped = showReserve) { change(Route.DPI) }
        if (showReserve) {
            HorizontalDivider(Modifier.padding(start = 69.dp, end = 16.dp), color = paint.dim.copy(.20f))
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = requireNotNull(reserve))
                .heightIn(min = 48.dp).padding(start = 69.dp, end = 16.dp, top = 7.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Line("Резерв", 15, FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Line(profile.telegramFallback.label, 14, FontWeight.SemiBold, paint.primary)
                Spacer(Modifier.width(8.dp))
                Mark(Glyph.Arrow, paint.primary, 16.dp, 2f)
            }
        }
    }
    Choice("VLESS", when {
        profile.server != null -> "Через ваш сервер"
        selected == Route.VLESS -> "Без сервера доступа нет. Нажмите, чтобы добавить сервер."
        else -> "Сначала добавьте сервер"
    },
        selected == Route.VLESS, Glyph.Server, paint.primary) { change(Route.VLESS) }
    Choice("WARP", "Cloudflare через MASQUE",
        selected == Route.WARP, Glyph.Cloud) { change(Route.WARP) }
    Choice("Proton VPN", if (profile.configured(Route.PROTON)) "${profile.proton?.peer?.name} · через WARP" else "Настроить Proton VPN",
        selected == Route.PROTON, Glyph.Shield) { change(Route.PROTON) }
    Choice("Напрямую", "Без обработки трафика",
        selected == Route.DIRECT, Glyph.Globe, paint.faint) { change(Route.DIRECT) }
}

@Composable
private fun ServiceDomains(service: Service) {
    var expanded by remember(service.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)
        .clip(RoundedCornerShape(16.dp)).background(paint.well)) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
            .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Mark(Glyph.Globe, paint.faint, 19.dp)
            Spacer(Modifier.width(10.dp))
            Line("Домены в каталоге · ${service.domains.size}", 14, modifier = Modifier.weight(1f), lines = 2)
            Mark(if (expanded) Glyph.Up else Glyph.Down, paint.ink, 18.dp)
        }
        if (expanded) {
            SelectionContainer {
                Text(service.domains.joinToString("\n"), Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                    fontFamily = inter, color = paint.ink, fontSize = 14.sp, lineHeight = 23.sp)
            }
        }
    }
}

@Composable
private fun TelegramReserve(profile: Profile, choose: (Route) -> Unit) {
    val selected = profile.telegramFallback
    val events = TelegramEvent.recent(Tunnel.state.collectAsStateWithLifecycle().value.telegram)
    val hint = if (selected == Route.WARP)
        "Если за 0,8 с нет прямой связи, включится WARP. Резерв для файлов действует 30 с и продлевается на минуту при загрузке."
    else "Выбранный туннель включится, если прямое соединение не установится за 0,8 с."
    Line(hint,
        14, FontWeight.Medium, paint.faint, Modifier.padding(start = 8.dp, end = 8.dp, bottom = 12.dp), 4)
    Choice("Напрямую", "Без дополнительного туннеля", selected == Route.DIRECT, Glyph.Globe) { choose(Route.DIRECT) }
    Choice("WARP", "Cloudflare через MASQUE",
        selected == Route.WARP, Glyph.Cloud) { choose(Route.WARP) }
    Choice("VLESS", when {
        profile.server == null -> "Добавить сервер"
        profile.library.automatic -> "Автопереключение серверов"
        else -> profile.server?.name.orEmpty()
    }, selected == Route.VLESS, Glyph.Server) { choose(Route.VLESS) }
    if (events.isNotEmpty()) {
        val clock = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
        Section("За это подключение")
        for (event in events) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Line("${event.route.label} · ${event.result.label}", 14, lines = 2)
                    Line(event.reason, 13, FontWeight.Medium, paint.faint, lines = 2)
                }
                Line(clock.format(Instant.ofEpochMilli(event.at)), 12, FontWeight.Medium, paint.faint,
                    Modifier.padding(start = 10.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Popup(
    type: Panel, profile: Profile, model: AppModel, picked: String, close: () -> Unit, open: (Panel) -> Unit,
    add: (String) -> Unit, routes: () -> Unit, setup: (Route) -> Unit,
) {
    val p = paint
    val current = model.catalog.byId[picked]
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun change(f: (Profile) -> Profile) {
        model.save(f)
        close()
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = state,
        containerColor = p.card, contentColor = p.ink, tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = p.dim.copy(.45f)) }) {
        // Material's sheet has a separate window which otherwise follows the OS theme.
        val view = LocalView.current
        SideEffect {
            val window = ((view as? DialogWindowProvider) ?: (view.parent as? DialogWindowProvider))?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !p.night
                    isAppearanceLightNavigationBars = !p.night
                }
                window.isNavigationBarContrastEnforced = false
            }
        }
        val scroll = rememberScrollState()
        LaunchedEffect(type) { scroll.scrollTo(0) }
        Column(Modifier.verticalScroll(scroll).padding(start = 18.dp, end = 18.dp, bottom = 22.dp)) {
            val title = when (type) {
                Panel.PRESET -> "Профиль"
                Panel.ROUTE -> current?.title ?: "Маршрут"
                Panel.TELEGRAM -> "Резерв Telegram"
                Panel.DNS -> "DNS через HTTPS"
                Panel.THEME -> "Тема"
                Panel.RESET -> "Сбросить маршруты?"
            }
            Row(Modifier.padding(start = 6.dp, end = 6.dp, bottom = 18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (current != null && type == Panel.ROUTE) {
                    Brand(current.id)
                    Spacer(Modifier.width(12.dp))
                }
                if (type == Panel.TELEGRAM) {
                    TapIcon(Glyph.Back, "Назад", { open(Panel.ROUTE) })
                    Spacer(Modifier.width(10.dp))
                }
                Line(title, 23, FontWeight.Bold, lines = 2)
            }
            when (type) {
                Panel.PRESET -> {
                    Choice("Встроенный", "Локальный обход. Для части сервисов нужен VLESS.",
                        profile.preset == Preset.BUILTIN, Glyph.Bolt) {
                        change { it.copy(preset = Preset.BUILTIN) }
                    }
                    Choice("Мои маршруты", "Свой способ подключения для каждого сервиса",
                        profile.preset == Preset.CUSTOM, Glyph.Layers) {
                        change { it.copy(preset = Preset.CUSTOM) }
                        routes()
                    }
                    Choice("Всё через VLESS", if (profile.library.automatic) "Автопереключение" else profile.server?.name ?: "Сначала добавьте сервер",
                        profile.allVless, Glyph.Server, p.primary) {
                        if (profile.server == null) add("full")
                        else change { it.copy(preset = Preset.FULL) }
                    }
                    Choice(Preset.WARP.title, "Cloudflare через MASQUE",
                        profile.preset == Preset.WARP, Glyph.Cloud) {
                        if (profile.needsWarp(Route.WARP)) model.providers.requestWarp(WarpTarget.Full())
                        else change { it.copy(preset = Preset.WARP) }
                    }
                    Choice(Preset.PROTON.title, if (profile.configured(Route.PROTON)) "${profile.proton?.peer?.name} · через WARP" else "Настроить Proton VPN",
                        profile.preset == Preset.PROTON, Glyph.Shield) {
                        if (profile.needsWarp(Route.PROTON)) model.providers.requestWarp(WarpTarget.Full(Route.PROTON))
                        else if (profile.configured(Route.PROTON)) change { it.copy(preset = Preset.PROTON) }
                        else setup(Route.PROTON)
                    }
                }
                Panel.ROUTE -> if (current != null) {
                    ServiceDomains(current)
                    RouteChoices(profile.route(current), profile, current, reserve = { open(Panel.TELEGRAM) }) { mode ->
                        if (mode == Route.VLESS && profile.server == null) add("route")
                        else if (profile.needsWarp(mode)) model.providers.requestWarp(WarpTarget.Rule(current, mode))
                        else if (!profile.configured(mode)) setup(mode)
                        else {
                            val wasBuiltIn = profile.preset == Preset.BUILTIN
                            if (wasBuiltIn && mode == current.default) close()
                            else change { it.withServiceRoute(current, mode) }
                        }
                    }
                    if (profile.preset == Preset.BUILTIN) {
                        Line(if (current.id == "telegram") "Смена основного маршрута включит «Мои маршруты»."
                            else "Изменения сохранятся в профиле «Мои маршруты».", 13, FontWeight.Medium,
                            p.faint, Modifier.padding(12.dp), lines = 3)
                    }
                }
                Panel.TELEGRAM -> TelegramReserve(profile) { mode ->
                    when {
                        mode == Route.VLESS && profile.server == null -> add("telegram")
                        profile.needsWarp(mode) -> model.providers.requestWarp(WarpTarget.Telegram)
                        !profile.configured(mode) -> setup(mode)
                        else -> {
                            model.save { it.copy(telegramFallback = mode) }
                            open(Panel.ROUTE)
                        }
                    }
                }
                Panel.DNS -> Resolver.entries.forEach { d ->
                    val hint = if (d == Resolver.AUTO) "Обычно Cloudflare, для части сайтов — Google" else d.address
                    Choice(d.label, hint, d == profile.resolver) { change { it.copy(resolver = d) } }
                }
                Panel.THEME -> Appearance.entries.forEach { theme ->
                    Choice(theme.label, "", theme == profile.theme) { change { it.copy(theme = theme) } }
                }
                Panel.RESET -> {
                    Line("Свои домены и изменения для сервисов будут удалены. Серверы и подписки сохранятся.",
                        15, FontWeight.Medium, p.faint, Modifier.padding(horizontal = 8.dp), 5)
                    Spacer(Modifier.height(21.dp))
                    MainButton("Сбросить маршруты") {
                        change { it.copy(preset = Preset.BUILTIN, custom = emptyMap(), routes = emptyMap(),
                            telegramFallback = Route.DIRECT) }
                    }
                    TextButton(onClick = close, modifier = Modifier.fillMaxWidth()) { Line("Отмена") }
                }
            }
        }
    }
}
