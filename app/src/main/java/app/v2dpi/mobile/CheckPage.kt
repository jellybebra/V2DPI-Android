package app.v2dpi.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
private fun ResultCell(result: Result?, inProgress: Boolean, compact: Boolean) {
    val p = paint
    Box(Modifier.width(if (compact) 68.dp else 80.dp), contentAlignment = Alignment.Center) {
        if (result != null) {
            val color = if (result.ok) p.good else p.warning
            Line(result.brief, if (compact) 11 else 12, FontWeight.Bold, color,
                Modifier.background(color.copy(.09f), CircleShape).padding(if (compact) 4.dp else 7.dp, 5.dp))
        } else if (inProgress) {
            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
        } else Line("—", 13, FontWeight.Medium, p.dim)
    }
}

@Composable
fun CheckPage(model: AppModel, status: Status) {
    val p = paint
    val checks by model.checks.collectAsStateWithLifecycle()
    val on = status.phase == Phase.Up
    val compact = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() < 365.dp }
    var details by remember { mutableStateOf<Target?>(null) }
    var session by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header("Проверка") {
            if (on) TapIcon(Glyph.Info, "Текущий сеанс", { session = true })
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth().padding(4.dp, 4.dp, 4.dp, 15.dp), verticalAlignment = Alignment.CenterVertically) {
                val problem = on && status.serverFailed
                val label = when (status.phase) {
                    Phase.Up -> if (problem) "Нет связи с VLESS" else "V2DPI подключён"
                    Phase.Down -> "V2DPI отключён"
                    Phase.Starting -> "Подключение…"
                    Phase.Stopping -> "Отключение…"
                }
                val dot = if (problem) p.warning else if (on) p.good else p.dim
                Box(Modifier.size(8.dp).background(dot, CircleShape))
                Spacer(Modifier.width(8.dp))
                Line(label, 14, color = if (problem) p.warning else p.faint)
            }
            Block {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 10.dp)) {
                    Line("Сервис", 12, FontWeight.SemiBold, p.faint, Modifier.weight(1f))
                    for (mode in listOf(false, true)) Box(Modifier.width(if (compact) 68.dp else 80.dp), contentAlignment = Alignment.Center) {
                        Line(if (mode) "Вкл." else "Выкл.", 12, FontWeight.Bold, if (mode == on) p.primary else p.faint)
                    }
                }
                targets.forEachIndexed { index, target ->
                    DividerLine(if (index == 0) 0 else if (compact) 49 else 64)
                    val key = target.service
                    val enabled = key in checks.on || key in checks.off
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { details = target }
                        .padding(start = 13.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Brand(key, compact)
                        Spacer(Modifier.width(if (compact) 6.dp else 9.dp))
                        Line(if (compact && key == "twitter") "X" else target.title, if (compact) 13 else 14, FontWeight.SemiBold, modifier = Modifier.weight(1f), lines = 2)
                        ResultCell(checks.off[key], checks.running == false, compact)
                        ResultCell(checks.on[key], checks.running == true, compact)
                    }
                }
            }
            Spacer(Modifier.height(15.dp))
            if (checks.problem != null) Line(checks.problem!!, 14, color = p.warning, lines = 3)
            else Line("Проверяем первые 32 КБ ответа сайта. Воспроизведение видео в тест не входит.",
                13, FontWeight.Medium, p.faint, Modifier.padding(horizontal = 4.dp), 4)
            Spacer(Modifier.height(17.dp))
            if (checks.running == null) {
                MainButton(if (on) "Проверить с V2DPI" else "Проверить без V2DPI",
                    status.phase == Phase.Up || status.phase == Phase.Down, Glyph.Pulse, model::runCheck)
            } else MainButton("Остановить проверку", glyph = Glyph.Close, onTap = model::stopCheck)
            Spacer(Modifier.height(10.dp))
        }
    }
    details?.let { target ->
        AlertDialog(onDismissRequest = { details = null }, containerColor = p.card,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Brand(target.service)
                    Spacer(Modifier.width(12.dp))
                    Line(target.title, 20, FontWeight.Bold)
                }
            },
            text = {
                Column {
                    Line(target.host + target.path.takeUnless { it == "/" }.orEmpty(), 14, color = p.faint, lines = 2)
                    for ((mode, result) in listOf("Без V2DPI" to checks.off[target.service],
                        "С V2DPI" to checks.on[target.service])) {
                        Section(mode)
                        Line(result?.message ?: "Нет результата", 15, FontWeight.Bold,
                            when (result?.ok) { true -> p.good; false -> p.warning; else -> p.faint }, lines = 4)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { details = null }) { Line("Закрыть", color = p.primary) } })
    }
    if (session && on) SessionInfo { session = false }
}

internal fun dataSize(bytes: Long): String {
    val kb = bytes / 1024.0
    return when {
        kb < 1 -> "$bytes Б"
        kb < 1024 -> String.format(Locale.forLanguageTag("ru"), "%.1f КБ", kb)
        kb < 1024 * 1024 -> String.format(Locale.forLanguageTag("ru"), "%.1f МБ", kb / 1024)
        else -> String.format(Locale.forLanguageTag("ru"), "%.2f ГБ", kb / 1048576)
    }
}

@Composable
private fun SessionInfo(close: () -> Unit) {
    val p = paint
    val totals by Tunnel.totals.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        while (true) {
            Tunnel.samples.tryEmit(Unit)
            delay(1000)
        }
    }
    AlertDialog(onDismissRequest = close, containerColor = p.card,
        title = { Line("Текущий сеанс", 21, FontWeight.Bold) }, text = {
            Column {
                for ((name, value) in listOfNotNull(
                    "Получено" to dataSize(totals.download), "Отправлено" to dataSize(totals.upload),
                    "Напрямую" to totals.direct.toString(), "Обход DPI" to totals.dpi.toString(),
                    "VLESS" to totals.vless.toString(),
                    if (totals.warp > 0) "WARP" to totals.warp.toString() else null,
                    if (totals.proton > 0) "Proton VPN" to totals.proton.toString() else null
                )) {
                    if (name == "Напрямую") Section("Соединения по маршрутам")
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                        Line(name, color = p.faint, modifier = Modifier.weight(1f))
                        Line(value, weight = FontWeight.Bold)
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = close) { Line("Закрыть", color = p.primary) } })
}

@Composable
fun Notices(back: () -> Unit) {
    val p = paint
    val context = LocalContext.current
    val notices = mapOf("V2DPI Android" to "GPL.txt", "V2DPI" to "V2DPI-MIT.txt", "sing-box" to "sing-box.txt",
        "Xray-core" to "Xray-core.txt", "WireGuard" to "WireGuard-MIT.txt",
        "Flowseal" to "Flowseal-MIT.txt", "Inter" to "Inter-OFL.txt", "Simple Icons" to "SimpleIcons.md")
    var entry by rememberSaveable { mutableStateOf("") }
    if (entry.isNotEmpty()) {
        BackHandler { entry = "" }
        val text = remember(entry) {
            context.assets.open("legal/" + notices.getValue(entry)).bufferedReader().use { it.readText() }
                .replace(Regex("(?m)^[=-]{3,}$"), "")
                .split("\n\n").joinToString("\n\n") { paragraph ->
                    paragraph.trim().replace(Regex("^#+ +"), "").replace(Regex("\n[ ]*"), " ")
                }
        }
        Column {
            Header(entry, { entry = "" })
            Text(text, fontSize = 14.sp, color = p.ink, fontFamily = inter,
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(22.dp))
        }
        return
    }
    Column {
        Header("О приложении", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Spacer(Modifier.height(12.dp))
            Block {
                Row(Modifier.padding(19.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.v2dpi_mark), null, Modifier.size(56.dp), tint = p.primary)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Line("V2DPI", 22, FontWeight.Bold)
                        Line("Android · " + BuildConfig.VERSION_NAME, 13, color = p.faint)
                    }
                }
                DividerLine()
                Line("При обходе DPI сайты видят ваш IP. Запросы доменов получает выбранный DNS. " +
                    "Для WARP, Proton VPN и VLESS трафик идёт через выбранный туннель.",
                    14, FontWeight.Medium, p.faint, Modifier.padding(19.dp), 10)
            }
            Section("Лицензии")
            Block {
                notices.keys.forEachIndexed { i, label ->
                    if (i > 0) DividerLine()
                    Row(Modifier.fillMaxWidth().clickable { entry = label }.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Line(label, modifier = Modifier.weight(1f))
                        Mark(Glyph.Arrow, p.dim, 16.dp)
                    }
                }
            }
        }
    }
}
