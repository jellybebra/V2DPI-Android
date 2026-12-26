package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.util.Locale

enum class Route(val label: String) {
    DIRECT("Напрямую"), DPI("Обход DPI"), VLESS("VLESS")
}

enum class Preset(val title: String) {
    BUILTIN("Встроенный"), CUSTOM("Мои маршруты"), FULL("Всё через VLESS")
}

enum class Resolver(val label: String, val address: String, val tlsName: String) {
    AUTO("Автоматически", "1.1.1.1", "cloudflare-dns.com"),
    CLOUDFLARE("Cloudflare", "1.1.1.1", "cloudflare-dns.com"),
    GOOGLE("Google", "8.8.8.8", "dns.google")
}

enum class Appearance(val label: String) {
    SYSTEM("Как в системе"), LIGHT("Светлая"), DARK("Тёмная")
}

data class Service(
    val id: String,
    val title: String,
    val domains: List<String>,
    val default: Route,
    val networks: List<String> = emptyList(),
    val directInDpi: List<String> = emptyList(),
)

class Catalog(json: String) {
    private val source = JSONObject(json)
    private fun service(id: String, title: String, enabled: Boolean = false,
                        directInDpi: List<String> = emptyList()): Service =
        Service(id, title, source.getJSONArray(id).strings(),
            if (enabled) Route.DPI else Route.DIRECT,
            source.optJSONArray(id + "Networks")?.strings().orEmpty(), directInDpi)

    val services = listOf(
        service("youtube", "YouTube", true),
        service("discord", "Discord", true),
        service("twitter", "X / Twitter", true),
        service("instagram", "Instagram", true),
        service("facebook", "Facebook", true),
        service("telegram", "Telegram", true),
        service("openai", "ChatGPT"),
        service("linkedin", "LinkedIn", true, directInDpi = listOf("static.licdn.com")),
        service("soundcloud", "SoundCloud", true, directInDpi = listOf("m.soundcloud.com")),
        service("rutracker", "RuTracker", true),
        service("medium", "Medium"),
        service("notion", "Notion"),
        service("patreon", "Patreon"),
        service("claude", "Claude"),
        service("twitch", "Twitch"),
        service("steam", "Steam"),
        service("pinterest", "Pinterest"),
        service("vercel", "Vercel")
    )
    val byId = services.associateBy { it.id }
}

data class Profile(
    val routes: Map<String, Route> = emptyMap(),
    val custom: Map<String, Route> = emptyMap(),
    val server: Server? = null,
    val preset: Preset = Preset.BUILTIN,
    val resolver: Resolver = Resolver.AUTO,
    val excluded: Set<String> = emptySet(),
    val theme: Appearance = Appearance.SYSTEM,
) {
    val allVless get() = preset == Preset.FULL
    fun route(service: Service) = when (preset) {
        Preset.FULL -> Route.VLESS
        Preset.BUILTIN -> service.default
        Preset.CUSTOM -> routes[service.id] ?: service.default
    }
    fun usesServer() = allVless || preset == Preset.CUSTOM && (Route.VLESS in routes.values || Route.VLESS in custom.values)
    fun hasRules() = custom.isNotEmpty() || routes.isNotEmpty()
    fun clearServer() = copy(
        server = null, preset = if (allVless) Preset.BUILTIN else preset,
        routes = routes.filterValues { it != Route.VLESS },
        custom = custom.filterValues { it != Route.VLESS },
    )

    fun encode(): String = JSONObject().apply {
        put("version", 1)
        put("routes", JSONObject(routes.mapValues { it.value.name }))
        put("custom", JSONObject(custom.mapValues { it.value.name }))
        server?.let { put("server", it.link) }
        put("preset", preset.name)
        put("resolver", resolver.name)
        put("excluded", JSONArray(excluded.toList()))
        put("theme", theme.name)
    }.toString()

    companion object {
        const val CUSTOM_LIMIT = 100

        fun decode(raw: String): Profile {
            val obj = JSONObject(raw)
            require(obj.getInt("version") == 1)
            fun rules(key: String) = obj.getJSONObject(key).let { values ->
                values.keys().asSequence().associateWith { Route.valueOf(values.getString(it)) }
            }
            return Profile(
                rules("routes"), rules("custom"),
                if (obj.has("server")) parseServer(obj.getString("server")) else null,
                Preset.valueOf(obj.getString("preset")),
                Resolver.valueOf(obj.getString("resolver")),
                obj.getJSONArray("excluded").strings().toSet(),
                Appearance.valueOf(obj.getString("theme")),
            ).also {
                require(it.server != null || !it.allVless && Route.VLESS !in it.routes.values && Route.VLESS !in it.custom.values)
                require(it.custom.size <= CUSTOM_LIMIT && it.custom.keys.all { s -> domain(s) == s })
            }
        }
    }
}

private fun JSONArray.strings() = List(length()) { getString(it) }

fun domain(input: String): String? {
    val value = input.trim().removeSuffix(".")
    if (value.isBlank() || value.length > 253) return null
    val normalized = runCatching { IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES) }
        .getOrNull()?.lowercase(Locale.ROOT) ?: return null
    if (normalized.length > 253 || '.' !in normalized || normalized.substringAfterLast('.').all { it.isDigit() }) return null
    val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    return normalized.takeIf { it.split('.').all(label::matches) }
}
