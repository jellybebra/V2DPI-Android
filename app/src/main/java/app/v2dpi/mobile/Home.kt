package app.v2dpi.mobile

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.*

@Composable
private fun connectionLabel(): String {
    val context = LocalContext.current
    val current = remember { mutableStateOf("Нет сети") }
    DisposableEffect(context) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val listener = object : ConnectivityManager.NetworkCallback() {
            private var active: Network? = null
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                active = network
                current.value = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                    else -> "Интернет"
                }
            }
            override fun onLost(network: Network) {
                if (active == network) current.value = "Нет сети"
            }
        }
        val wanted = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        cm.registerBestMatchingNetworkCallback(wanted, listener, android.os.Handler(context.mainLooper))
        onDispose { cm.unregisterNetworkCallback(listener) }
    }
    return current.value
}

@Composable
fun Home(profile: Profile, state: Status, enabled: Boolean, toggle: () -> Unit,
         settings: () -> Unit, choose: () -> Unit, server: () -> Unit,
         upgrade: String?, updates: () -> Unit) {
    val p = paint
    val network = connectionLabel()
    val on = state.phase == Phase.Up
    val serverFailed = on && profile.usesServer() && state.serverFailed
    val phase = when (state.phase) {
        Phase.Up -> when {
            network == "Нет сети" -> "Нет сети"
            serverFailed && profile.allVless -> "Нет связи с VLESS"
            else -> "Подключено"
        }
        Phase.Down -> "Отключено"
        Phase.Starting -> "Подключение…"
        Phase.Stopping -> "Отключение…"
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(p.panel)) {
        val short = maxHeight < 542.dp
        val scene = if (short) (maxHeight - 275.dp).coerceIn(137.dp, 256.dp)
        else (maxHeight - 332.dp).coerceIn(208.dp, 338.dp).coerceAtMost(maxWidth - 24.dp)
        val full = maxHeight
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = full)
            .padding(horizontal = if (short) 16.dp else 22.dp, vertical = if (short) 3.dp else 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().height(if (short) 46.dp else 54.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.v2dpi_mark), null, Modifier.size(if (short) 31.dp else 38.dp), tint = p.primary)
                Spacer(Modifier.width(10.dp))
                Line("V2DPI", if (short) 21 else 25, FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (upgrade != null) {
                    Row(Modifier.clip(RoundedCornerShape(24.dp)).background(p.primary)
                        .clickable(onClick = updates, role = Role.Button, onClickLabel = "Открыть обновление")
                        .padding(horizontal = 13.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Mark(Glyph.Download, p.contrast, 16.dp, 2f)
                        Spacer(Modifier.width(6.dp))
                        Line(upgrade, 13, FontWeight.Bold, p.contrast)
                    }
                    Spacer(Modifier.width(10.dp))
                }
                TapIcon(Glyph.Settings, "Настройки", settings)
            }

            Spacer(Modifier.weight(1f))
            PowerControl(scene, state.phase, enabled, toggle)
            Spacer(Modifier.height(if (full > 650.dp) 12.dp else 4.dp))
            Line(phase, if (short || serverFailed && profile.allVless) 22 else 28, FontWeight.Bold,
                if (serverFailed && profile.allVless) p.warning else p.ink,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, lines = 2)
            Spacer(Modifier.height(if (short) 3.dp else 6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                if (state.problem != null) {
                    Line(state.problem, 13, color = p.warning, lines = 2)
                } else {
                    if (network == "Wi-Fi") {
                        Mark(Glyph.Wifi, p.faint, 17.dp, 2f)
                        Spacer(Modifier.width(6.dp))
                    }
                    if (network != "Нет сети" || !on) Line(network, 14, FontWeight.Medium, p.faint)
                    if (on) {
                        if (network != "Нет сети") {
                            Spacer(Modifier.width(9.dp))
                            Box(Modifier.size(3.dp).background(p.dim, CircleShape))
                            Spacer(Modifier.width(9.dp))
                        }
                        Clock(state.started)
                    }
                }
            }
            Spacer(Modifier.height(if (short) 7.dp else 18.dp))
            Spacer(Modifier.weight(1.25f))
            Block {
                PickerRow(Glyph.Layers, "Профиль", profile.preset.title, p.primary, choose, short)
                DividerLine(76)
                if (profile.usesProton() && !profile.usesServer())
                    PickerRow(Glyph.Shield, "Proton VPN через WARP", profile.proton?.peer?.name.orEmpty(), p.primary, server, short)
                else if (profile.usesWarp() && !profile.usesServer())
                    PickerRow(Glyph.Cloud, "WARP", "Cloudflare · MASQUE", p.primary, server, short)
                else PickerRow(Glyph.Server,
                    when {
                        serverFailed && !profile.allVless -> "Нет связи с VLESS"
                        profile.library.automatic -> "Автопереключение"
                        else -> "Серверы и подписки"
                    },
                    when {
                        !profile.library.automatic -> profile.server?.name ?: "Выбрать сервер"
                        !on || !profile.usesServer() -> profile.server?.name.orEmpty()
                        serverFailed -> "Нет доступных серверов"
                        else -> profile.library.byId[state.pool.active]?.name ?: "Выбор сервера…"
                    },
                    if (serverFailed) p.warning else p.primary, server, short, profile.server == null)
            }
            Spacer(Modifier.height(if (short) 3.dp else 6.dp))
        }
    }
}

@Composable
private fun Clock(started: Long) {
    var seconds by remember(started) { mutableLongStateOf((SystemClock.elapsedRealtime() - started) / 1000L) }
    LaunchedEffect(started) {
        while (true) {
            val delta = SystemClock.elapsedRealtime() - started
            seconds = delta / 1000
            delay(1000L - delta % 1000)
        }
    }
    Line(String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60),
        14, FontWeight.SemiBold, paint.faint)
}

@Composable
private fun PickerRow(icon: Glyph, label: String, value: String, color: Color, onClick: () -> Unit, short: Boolean, empty: Boolean = false) {
    val p = paint
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 18.dp, vertical = if (short) 8.dp else 15.dp), verticalAlignment = Alignment.CenterVertically) {
        TintIcon(icon, color)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Line(label, 12, FontWeight.Medium, if (color == p.warning) color else p.faint)
            Line(value, 16, FontWeight.Bold, p.ink)
        }
        Spacer(Modifier.width(10.dp))
        Mark(if (empty) Glyph.Plus else Glyph.Arrow, if (empty) p.primary else p.dim, if (empty) 22.dp else 17.dp, 2.2f)
    }
}

@Composable
private fun PowerControl(diameter: Dp, phase: Phase, enabled: Boolean, toggle: () -> Unit) {
    val p = paint
    val on = phase == Phase.Up
    val busy = phase == Phase.Starting || phase == Phase.Stopping
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, spring(dampingRatio = .65f), label = "Press")
    val amount by animateFloatAsState(if (on) 1f else 0f, tween(600), label = "Connection")
    val button = diameter * .552f
    val fill = lerp(if (p.night) Color(0xFF121212) else p.card, p.primary, amount)
    val symbol = lerp(p.ink, p.contrast, amount)
    Box(Modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            fun point(angle: Float, radius: Float): Offset {
                val theta = angle * PI / 180
                return center + Offset(cos(theta).toFloat() * radius, sin(theta).toFloat() * radius)
            }
            val ink = p.ink
            val rim = if (p.night) .115f else .09f
            drawCircle(ink.copy(rim * .70f), r * .98f, style = Stroke(1.dp.toPx()))
            drawCircle(ink.copy(rim), r * .795f, style = Stroke(1.dp.toPx()))
            drawCircle(ink.copy(rim * .6f), r * .694f, style = Stroke(1.dp.toPx()))
            val sweep = Brush.sweepGradient(listOf(ink.copy(.07f),ink.copy(.57f),ink.copy(.13f),ink.copy(.51f),ink.copy(.07f)))
            for (angle in listOf(53f, -127f)) {
                val radius = .795f * r
                drawArc(sweep, angle + 50 * amount, 62f + 36 * amount, false,
                    Offset(center.x - radius, center.y - radius), Size(radius * 2, radius * 2),
                    style = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round))
            }
            for (i in 0 until 96) {
                val a = i * 360f / 96f
                val length = if (i % 4 == 0) .046f else .022f
                drawLine(ink.copy(if (i % 4 == 0) .28f else .12f), point(a, .873f * r), point(a, (.873f + length) * r),
                    1.15.dp.toPx(), cap = StrokeCap.Round)
            }
            for (angle in listOf(212f, 32f)) {
                val dot = point(angle + amount * 36, r * .98f)
                drawCircle(p.panel, .045f * r, dot)
                drawCircle(ink.copy(.83f), .019f * r, dot)
            }
        }
        Box(Modifier.size(button + 14.dp).scale(scale)
            .background(p.well, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(button).clip(CircleShape).background(fill)
                .border(1.dp, lerp(p.line, p.primary, amount), CircleShape)
                .clickable(interactionSource = source, indication = null,
                    enabled = enabled && !busy, role = Role.Button, onClick = toggle)
                .semantics { contentDescription = if (on) "Отключить" else "Подключить" },
                contentAlignment = Alignment.Center) {
                if (busy) CircularProgressIndicator(Modifier.size(button * .30f), symbol,
                    strokeWidth = 3.dp, trackColor = symbol.copy(.25f))
                else Mark(Glyph.Power, symbol, button * .345f, 1.7f)
            }
        }
    }
}
