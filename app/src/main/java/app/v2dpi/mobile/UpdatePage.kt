package app.v2dpi.mobile

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun UpdatePage(model: AppModel, update: UpdateStatus, connected: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val updater = model.updates
    val scope = rememberCoroutineScope()
    val item = update.release
    var warning by remember { mutableStateOf(false) }
    var awaiting by rememberSaveable { mutableStateOf<String?>(null) }
    val checking = update.step != UpdateStep.Idle
    val time = remember(update.checked) {
        DateTimeFormatter.ofPattern("dd.MM · HH:mm").withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(update.checked))
    }
    fun install(expected: String) {
        scope.launch {
            val intent = updater.installer(expected) ?: return@launch
            runCatching { context.startActivity(intent) }
                .onFailure { updater.message("Не удалось открыть установщик Android.") }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val expected = awaiting
        awaiting = null
        if (expected != null) scope.launch {
            // Some OEM Settings activities return before PackageManager sees the grant.
            repeat(5) {
                if (context.packageManager.canRequestPackageInstalls()) {
                    install(expected)
                    return@launch
                }
                delay(120)
            }
            updater.message("Разрешите установку из V2DPI в настройках Android.")
        }
    }
    fun requestInstall() {
        val expected = item?.sha256 ?: return
        updater.message(null)
        if (context.packageManager.canRequestPackageInstalls()) install(expected)
        else runCatching {
            awaiting = expected
            permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", context.packageName, null)))
        }.onFailure {
            awaiting = null
            updater.message("Откройте настройки Android и разрешите установку из V2DPI.")
        }
    }
    fun releases() {
        val link = item?.let { "$RELEASES/tag/v${it.version}" } ?: "$RELEASES/latest"
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link.toUri())) }
            .onFailure { updater.message("Не удалось открыть GitHub.") }
    }
    LaunchedEffect(Unit) { clearUpdateNotice(context) }
    val scroll = rememberScrollState()
    LaunchedEffect(item?.version) { scroll.scrollTo(0) }
    Column {
        Header("Обновления", back) {
            if (item != null && !checking) {
                TapIcon(Glyph.Refresh, "Проверить обновления", { model.checkUpdates(true) })
            }
        }
        Column(Modifier.verticalScroll(scroll).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Spacer(Modifier.height(12.dp))
            Block {
                Column(Modifier.fillMaxWidth().padding(19.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.v2dpi_mark), null, Modifier.size(52.dp), tint = paint.primary)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Line("V2DPI ${item?.version ?: BuildConfig.VERSION_NAME}", 21, FontWeight.Bold, lines = 2)
                            val description = when {
                                item != null -> "Установлена ${BuildConfig.VERSION_NAME}"
                                update.checked == 0L -> "Установленная версия"
                                else -> "Последняя проверка $time"
                            }
                            Line(description, 13, FontWeight.Medium, paint.faint, lines = 2)
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    val action = when (update.step) {
                        UpdateStep.Checking -> "Проверка…"
                        UpdateStep.Verifying -> "Проверка APK…"
                        UpdateStep.Downloading -> update.percent?.let { "Загрузка · $it%" } ?: "Загрузка…"
                        UpdateStep.Idle -> when {
                            item == null -> "Проверить"
                            update.ready -> "Установить"
                            else -> item.size?.let { "Скачать · ${dataSize(it)}" } ?: "Скачать"
                        }
                    }
                    MainButton(action, !checking) {
                        when {
                            item == null -> model.checkUpdates(true)
                            !update.ready -> model.fetchUpdate()
                            connected -> warning = true
                            else -> requestInstall()
                        }
                    }
                    if (checking) {
                        Spacer(Modifier.height(12.dp))
                        if (update.step == UpdateStep.Downloading && update.percent != null) {
                            LinearProgressIndicator(progress = { update.percent / 100f }, modifier = Modifier.fillMaxWidth())
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if (update.problem != null) {
                        Line(update.problem, 14, FontWeight.Medium, paint.warning, Modifier.padding(top = 12.dp), 5)
                    } else if (item == null && update.checked > 0) {
                        Line("Установлена последняя версия", 14, FontWeight.Medium, paint.faint,
                            Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, 2)
                    }
                }
                DividerLine()
                OptionRow(Glyph.Globe, "Что нового", "GitHub", onClick = ::releases)
            }
            Spacer(Modifier.height(14.dp))
            CatalogUpdate(model, connected)
            Section("Автообновление приложения")
            Block {
                UpdateSwitch("Проверять раз в сутки", update.automatic) {
                    updater.automatic(it)
                    if (it) model.checkUpdates()
                }
                if (update.automatic) {
                    DividerLine()
                    UpdateSwitch("Загружать в безлимитных сетях", update.prefetch) {
                        updater.prefetch(it)
                        if (it) model.checkUpdates()
                    }
                    DividerLine()
                    NotificationsSetting(UPDATE_CHANNEL)
                }
            }
        }
    }
    if (warning) AlertDialog(
        onDismissRequest = { warning = false },
        title = { Text("Установить обновление?") },
        text = { Text("Во время установки VPN отключится. После обновления подключите его снова.") },
        confirmButton = { TextButton(onClick = { warning = false; requestInstall() }) { Text("Установить") } },
        dismissButton = { TextButton(onClick = { warning = false }) { Text("Позже") } },
    )
}

@Composable
private fun CatalogUpdate(model: AppModel, connected: Boolean) {
    val status = model.catalogStatus
    val next = status.available
    val revision = model.catalog.revision
    var confirm by remember(next) { mutableStateOf(false) }
    val text = when {
        status.busy && next != null -> "Применение правил…"
        status.busy -> "Проверка правил…"
        next != null -> "Ревизия $revision → $next"
        status.message != null && !status.error -> "Ревизия $revision · ${status.message}"
        else -> "Ревизия $revision"
    }
    Block {
        Row(Modifier.fillMaxWidth().padding(start = 19.dp, end = 10.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Line("Встроенный профиль", 16, FontWeight.Bold, lines = 2)
                Line(text, 13, FontWeight.Medium, paint.faint, lines = 2)
            }
            if (status.busy) {
                CircularProgressIndicator(Modifier.padding(13.dp).size(22.dp), strokeWidth = 2.dp, color = paint.primary)
            } else {
                TextButton(onClick = {
                    if (next == null) model.checkCatalog()
                    else if (connected) confirm = true
                    else model.applyCatalog(next)
                }) {
                    Line(if (next == null) "Проверить" else "Применить", 14, FontWeight.Bold, paint.primary)
                }
            }
        }
        if (status.error && status.message != null) {
            Line(status.message, 13, FontWeight.Medium, paint.warning,
                Modifier.padding(start = 19.dp, end = 19.dp, bottom = 15.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }, 5)
        }
    }
    if (confirm && next != null) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Обновить правила?") },
        text = { Text("Если маршруты изменятся, VPN переподключится. Ваши правила и серверы сохранятся.") },
        confirmButton = { TextButton(onClick = { confirm = false; model.applyCatalog(next) }) { Text("Обновить") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Позже") } },
    )
}

@Composable
private fun UpdateSwitch(label: String, checked: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = set)
        .padding(horizontal = 18.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Line(label, 15, FontWeight.SemiBold, modifier = Modifier.weight(1f), lines = 3)
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}
