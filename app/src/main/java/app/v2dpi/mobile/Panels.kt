package app.v2dpi.mobile

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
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

@Composable
fun Choice(label: String, hint: String, chosen: Boolean, glyph: Glyph? = null,
           color: androidx.compose.ui.graphics.Color = paint.primary, action: () -> Unit) {
    val p = paint
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .background(if (chosen) color.copy(.09f) else p.card)
        .clickable(role = Role.RadioButton, onClick = action).semantics { selected = chosen }
        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (glyph != null) {
            TintIcon(glyph, color)
            Spacer(Modifier.width(13.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Line(label, 16, FontWeight.Bold)
            if (hint.isNotEmpty()) Line(hint, 13, FontWeight.Medium, p.faint, lines = 4)
        }
        Spacer(Modifier.width(8.dp))
        if (chosen) Mark(Glyph.Check, color, 21.dp, 2.4f)
        else Box(Modifier.size(20.dp).border(1.5.dp, p.dim.copy(.54f), CircleShape))
    }
}

@Composable
fun RouteChoices(selected: Route, hasServer: Boolean, service: Service? = null, change: (Route) -> Unit) {
    val hint = when {
        service?.id == "linkedin" -> "Для www — резервный узел linkedin.com. Файлы static.licdn.com идут напрямую."
        service?.id == "steam" -> "Только магазин. Игры и загрузки идут напрямую."
        service?.id == "telegram" -> "MTProto для DC2 и DC4. Остальные подключения напрямую."
        service != null && service.directInDpi.isNotEmpty() ->
            "Напрямую для " + service.directInDpi.joinToString()
        else -> "Прямое соединение с обработкой TLS"
    }
    Choice(if (service?.id == "telegram") "WebSocket" else "Обход DPI", hint,
        selected == Route.DPI, Glyph.Bolt, paint.primary) { change(Route.DPI) }
    Choice("VLESS", when {
        hasServer -> "Через ваш сервер"
        selected == Route.VLESS -> "Без сервера доступа нет. Нажмите, чтобы добавить сервер."
        else -> "Сначала добавьте сервер"
    },
        selected == Route.VLESS, Glyph.Server, paint.primary) { change(Route.VLESS) }
    Choice("Напрямую", "Без обработки трафика",
        selected == Route.DIRECT, Glyph.Globe, paint.faint) { change(Route.DIRECT) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Popup(
    type: Panel, profile: Profile, model: AppModel, picked: String, close: () -> Unit,
    next: (Panel) -> Unit, add: (String) -> Unit, routes: () -> Unit,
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
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 22.dp)) {
            val title = when (type) {
                Panel.PRESET -> "Профиль"
                Panel.ROUTE -> current?.title ?: "Маршрут"
                Panel.DNS -> "DNS через HTTPS"
                Panel.THEME -> "Тема"
                Panel.SERVER -> "Сервер VLESS"
                Panel.REMOVE -> "Удалить сервер?"
                Panel.RESET -> "Сбросить маршруты?"
            }
            Row(Modifier.padding(start = 6.dp, end = 6.dp, bottom = 18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (current != null && type == Panel.ROUTE) {
                    Brand(current.id)
                    Spacer(Modifier.width(12.dp))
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
                    Choice("Всё через VLESS", profile.server?.name ?: "Сначала добавьте сервер",
                        profile.allVless, Glyph.Server, p.primary) {
                        if (profile.server == null) add("full")
                        else change { it.copy(preset = Preset.FULL) }
                    }
                }
                Panel.ROUTE -> if (current != null) {
                    RouteChoices(profile.route(current), profile.server != null, current) { mode ->
                        if (mode == Route.VLESS && profile.server == null) add("route")
                        else {
                            val wasBuiltIn = profile.preset == Preset.BUILTIN
                            if (wasBuiltIn && mode == current.default) close()
                            else {
                                change {
                                    val rules = if (current.default == mode) it.routes - picked else it.routes + (picked to mode)
                                    it.copy(preset = Preset.CUSTOM, routes = rules)
                                }
                            }
                        }
                    }
                    if (profile.preset == Preset.BUILTIN) {
                        Line("Изменения сохранятся в профиле «Мои маршруты».", 13, FontWeight.Medium,
                            p.faint, Modifier.padding(12.dp), lines = 3)
                    }
                }
                Panel.SERVER -> {
                    val server = profile.server
                    if (server != null) {
                        Row(Modifier.fillMaxWidth().background(p.well, RoundedCornerShape(18.dp)).padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            TintIcon(Glyph.Server, p.primary)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Line(server.name, 16, FontWeight.Bold)
                                Line("TCP · " + server.security, 13, FontWeight.Medium, p.faint)
                            }
                        }
                        Spacer(Modifier.height(9.dp))
                        OptionRow(Glyph.Layers, "Профиль", profile.preset.title) { next(Panel.PRESET) }
                        OptionRow(Glyph.Refresh, "Заменить сервер") { add("") }
                        OptionRow(Glyph.Trash, "Удалить сервер", color = p.warning) { next(Panel.REMOVE) }
                    }
                }
                Panel.DNS -> Resolver.entries.forEach { d ->
                    val hint = if (d == Resolver.AUTO) "Обычно Cloudflare, для части сайтов — Google" else d.address
                    Choice(d.label, hint, d == profile.resolver) { change { it.copy(resolver = d) } }
                }
                Panel.THEME -> Appearance.entries.forEach { theme ->
                    Choice(theme.label, "", theme == profile.theme) { change { it.copy(theme = theme) } }
                }
                Panel.REMOVE, Panel.RESET -> {
                    val remove = type == Panel.REMOVE
                    Line(when {
                        !remove -> "Свои домены и изменения для сервисов будут удалены. Сервер сохранится."
                        profile.allVless -> "Включится встроенный профиль. Сервисы с маршрутом VLESS будут недоступны."
                        else -> "Маршруты сохранятся. Подключения через VLESS будут заблокированы до добавления сервера."
                    },
                        15, FontWeight.Medium, p.faint, Modifier.padding(horizontal = 8.dp), 5)
                    Spacer(Modifier.height(21.dp))
                    MainButton(if (remove) "Удалить сервер" else "Сбросить маршруты") {
                        change {
                            if (remove) it.clearServer()
                            else it.copy(preset = Preset.BUILTIN, custom = emptyMap(), routes = emptyMap())
                        }
                    }
                    TextButton(onClick = close, modifier = Modifier.fillMaxWidth()) { Line("Отмена") }
                }
            }
        }
    }
}
