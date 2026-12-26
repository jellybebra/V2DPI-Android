package app.v2dpi.mobile

import android.content.ClipboardManager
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
private fun InputField(value: String, update: (String) -> Unit, title: String, hint: String,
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
fun ImportPage(profile: Profile, back: () -> Unit, save: (Server) -> Unit) {
    val p = paint
    val clip = LocalContext.current.getSystemService(ClipboardManager::class.java)
    // Deliberately not saveable: an unfinished secret must not enter the activity state bundle.
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val replacing = profile.server != null
    fun update(input: String) {
        error = if (input.length > 4096) "Ссылка длиннее 4096 символов" else null
        link = if (error == null) input.trim() else ""
    }
    Column(Modifier.fillMaxSize()) {
        Header(if (replacing) "Заменить сервер" else "Новый сервер", back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp)) {
            TintIcon(Glyph.Server, p.primary)
            Spacer(Modifier.height(18.dp))
            Line("VLESS", 26, FontWeight.Bold)
            Line("TCP с TLS или REALITY", 15, FontWeight.Medium, p.faint)
            Spacer(Modifier.height(23.dp))
            InputField(link, ::update, "Ссылка на сервер", "vless://…", error, secret = true)
            TextButton(onClick = {
                val text = clip.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                if (text.isNullOrBlank()) error = "В буфере обмена нет ссылки" else update(text)
            }) {
                Mark(Glyph.Clipboard, p.primary, 18.dp)
                Spacer(Modifier.width(8.dp))
                Line("Вставить из буфера", 14, FontWeight.Bold, p.primary)
            }
            Line(if (replacing) "После сохранения маршруты VLESS будут использовать новый сервер."
                else "После сохранения трафик по правилам VLESS пойдёт через этот сервер.", 14,
                FontWeight.Medium, p.faint, Modifier.padding(vertical = 8.dp), 4)
            Spacer(Modifier.height(22.dp))
            MainButton(if (replacing) "Заменить" else "Добавить сервер", enabled = link.isNotBlank()) {
                try {
                    val server = parseServer(link)
                    link = ""
                    save(server)
                } catch (e: LinkError) {
                    error = e.message
                }
            }
        }
    }
}

@Composable
fun DomainPage(model: AppModel, profile: Profile, picked: String, back: () -> Unit, add: () -> Unit) {
    val p = paint
    val editing = picked in profile.custom
    var value by rememberSaveable { mutableStateOf(picked) }
    var choice by rememberSaveable { mutableStateOf(profile.custom[picked] ?: Route.DPI) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var delete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Header(if (editing) "Свой домен" else "Новый домен", back) {
            if (editing) TapIcon(Glyph.Trash, "Удалить домен", { delete = true })
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
            InputField(value, { value = it.take(254); error = null }, "Домен", "example.com", error)
            if (error == null) {
                Line("Правило действует и для поддоменов.", 13, FontWeight.Medium, p.faint,
                    Modifier.padding(9.dp), lines = 2)
            }
            Section("Маршрут")
            Block {
                RouteChoices(choice, profile.server != null) {
                    choice = it
                    if (it == Route.VLESS && profile.server == null) add()
                }
            }
            Spacer(Modifier.height(20.dp))
            val requiresServer = choice == Route.VLESS && profile.server == null
            MainButton(if (requiresServer) "Добавить сервер" else "Сохранить", enabled = value.isNotBlank()) {
                if (requiresServer) add()
                else {
                    val domain = domain(value)
                    when {
                        domain == null -> error = "Введите домен без https://, пути и порта"
                        domain != picked && domain in profile.custom -> error = "Для этого домена уже есть правило"
                        !editing && profile.custom.size >= Profile.CUSTOM_LIMIT -> error = "Сохранено уже 100 доменов"
                        else -> {
                            model.save {
                                it.copy(custom = (it.custom - picked) + (domain to choice), preset = Preset.CUSTOM)
                            }
                            back()
                        }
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
