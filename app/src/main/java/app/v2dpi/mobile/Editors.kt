package app.v2dpi.mobile

import android.content.ClipboardManager
import kotlinx.coroutines.launch
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.*

@Composable
internal fun InputField(value: String, update: (String) -> Unit, title: String, hint: String,
                       error: String?, secret: Boolean = false) {
    val p = paint
    OutlinedTextField(value = value, onValueChange = update,
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
        label = { Line(title, 13, FontWeight.SemiBold, p.faint) },
        placeholder = { Line(hint, 15, FontWeight.Medium, p.dim) },
        textStyle = TextStyle(fontFamily = inter, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = p.ink),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = p.line, focusedContainerColor = p.card,
            unfocusedContainerColor = p.card),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri,
            autoCorrectEnabled = false, imeAction = ImeAction.Done),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        isError = error != null,
    )
    if (error != null) Line(error, 13, FontWeight.Medium, p.warning, Modifier.padding(10.dp), 4)
}

@Composable
fun ImportPage(actions: ServerActions, editing: String?, shared: String?, full: Boolean, back: () -> Unit, saved: () -> Unit) {
    val p = paint
    val clip = LocalContext.current.getSystemService(ClipboardManager::class.java)
    val scope = rememberCoroutineScope()
    // Never use rememberSaveable for a secret or populate it from an existing link.
    var link by remember { mutableStateOf(shared.orEmpty()) }
    var error by remember { mutableStateOf(if (shared == "") "Передайте одну ссылку VLESS или подписку" else null) }
    var busy by remember { mutableStateOf(false) }
    val replacing = editing != null
    val subscription = !replacing && (link.startsWith("http://", true) || link.startsWith("https://", true))
    fun update(input: String) {
        if (busy) return
        val value = input.trim()
        error = if (value.length > 16384) "Слишком длинная ссылка" else null
        link = if (error == null) value else ""
    }
    Column(Modifier.fillMaxSize()) {
        Header(if (replacing) "Заменить сервер" else "Добавление", back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp)) {
            TintIcon(if (subscription) Glyph.Globe else Glyph.Server)
            Spacer(Modifier.height(18.dp))
            Line(if (replacing) "VLESS" else "Сервер или подписка", 24, FontWeight.Bold, lines = 2)
            Spacer(Modifier.height(6.dp))
            val detail = remember(link, subscription) {
                when {
                    subscription -> runCatching { Subscription.parse(link).host }.getOrDefault("Подписка")
                    link.startsWith("vless://", true) -> runCatching {
                        val node = parseServer(link)
                        "${node.name} · ${node.transportName} · ${node.security}"
                    }.getOrDefault("VLESS")
                    replacing -> "TCP, gRPC или XHTTP с TLS или REALITY"
                    else -> "VLESS, HTTP или HTTPS"
                }
            }
            Line(detail, 15, FontWeight.Medium, p.faint, lines = 3)
            Spacer(Modifier.height(22.dp))
            InputField(link, ::update, "Ссылка", if (replacing) "vless://…" else "vless://… или https://…", error, secret = true)
            TextButton(enabled = !busy, onClick = {
                val text = clip.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                if (text.isNullOrBlank()) error = "В буфере обмена нет ссылки" else update(text)
            }) {
                Mark(Glyph.Clipboard, p.primary, 18.dp)
                Spacer(Modifier.width(8.dp))
                Line("Вставить из буфера", 14, FontWeight.Bold, p.primary)
            }
            if (subscription && link.startsWith("http://", true))
                Line("HTTP передаёт ссылку и ключи без шифрования.", 14, FontWeight.Medium,
                    p.warning, Modifier.padding(vertical = 8.dp), 3)
            Spacer(Modifier.height(16.dp))
            MainButton(when {
                busy -> if (subscription) "Загрузка…" else "Сохранение…"
                replacing -> "Заменить"
                subscription -> "Добавить подписку"
                else -> "Добавить"
            }, enabled = link.isNotBlank() && !busy) {
                busy = true
                error = null
                scope.launch {
                    try {
                        actions.importLink(link, editing, full)
                        link = ""
                        saved()
                    } catch (e: LinkError) {
                        error = e.message
                    } finally { busy = false }
                }
            }
        }
    }
}

@Composable
fun DomainPage(model: AppModel, profile: Profile, picked: String, back: () -> Unit, add: (Route) -> Unit) {
    val p = paint
    val editing = picked in profile.custom
    var value by rememberSaveable { mutableStateOf(picked) }
    var choice by rememberSaveable { mutableStateOf(profile.custom[picked] ?: Route.DPI) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val host = remember(value) { domain(value) }
    val error = when {
        value.isBlank() -> null
        host == null && (submitted || value.trim().any { it in ":/?# " }) ->
            "Введите домен без https://, пути и порта"
        host != null && host != picked && host in profile.custom -> "Для этого домена уже есть правило"
        !editing && profile.custom.size >= Profile.CUSTOM_LIMIT -> "Сохранено уже 100 доменов"
        else -> null
    }
    var delete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header(if (editing) "Свой домен" else "Новый домен", back) {
            if (editing) TapIcon(Glyph.Trash, "Удалить домен", { delete = true })
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
            InputField(value, { value = it.take(254); submitted = false }, "Домен", "example.com", error)
            if (error == null) {
                val hint = if (host == null) "Правило действует и для поддоменов."
                    else "Правило для $host и его поддоменов."
                Line(hint, 13, FontWeight.Medium, p.faint, Modifier.padding(9.dp), lines = 4)
            }
            if (profile.preset != Preset.CUSTOM) {
                Row(Modifier.fillMaxWidth().background(p.well, RoundedCornerShape(14.dp)).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Mark(Glyph.Layers, p.primary, 20.dp)
                    Spacer(Modifier.width(10.dp))
                    Line("После сохранения включится профиль «Мои маршруты».", 13, FontWeight.Medium, lines = 4)
                }
            }
            Section("Маршрут")
            Block {
                RouteChoices(choice, profile) {
                    choice = it
                    if (!profile.configured(it) && !profile.needsWarp(it)) add(it)
                }
            }
            Spacer(Modifier.height(20.dp))
            val requiresServer = !profile.configured(choice) && !profile.needsWarp(choice)
            MainButton(if (requiresServer) "Настроить ${choice.label}" else "Сохранить",
                enabled = value.isNotBlank() && error == null) {
                when {
                    host == null -> submitted = true
                    requiresServer -> add(choice)
                    profile.needsWarp(choice) ->
                        model.providers.requestWarp(WarpTarget.Domain(if (editing) picked else "", host, choice))
                    else -> {
                        model.save {
                            it.copy(custom = (it.custom - picked) + (host to choice), preset = Preset.CUSTOM)
                        }
                        back()
                    }
                }
            }
        }
    }
    if (delete) AlertDialog(onDismissRequest = { delete = false },
        title = { Line("Удалить правило?", 21, FontWeight.Bold) },
        text = { Line(picked, lines = 3) },
        confirmButton = { TextButton(onClick = {
            model.save { it.copy(custom = it.custom - picked) }
            back()
        }) { Line("Удалить", color = p.warning) } },
        dismissButton = { TextButton(onClick = { delete = false }) { Line("Отмена") } })
}
