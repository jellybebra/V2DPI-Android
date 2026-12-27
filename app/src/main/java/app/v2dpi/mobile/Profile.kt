package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.net.IDN
import java.util.Locale

enum class Route(val label: String) {
    DIRECT("Напрямую"), DPI("Обход DPI"), VLESS("VLESS"), WARP("WARP"), PROTON("Proton VPN");
    val tag get() = name.lowercase(Locale.ROOT)
    val tunnel get() = this == VLESS || this == WARP || this == PROTON
    val dns get() = when (this) {
        VLESS -> "private-doh"
        WARP, PROTON -> "$tag-doh"
        else -> "doh"
    }
}

enum class Preset(val title: String) {
    BUILTIN("Встроенный"), CUSTOM("Мои маршруты"), FULL("Всё через VLESS"),
    WARP("Всё через WARP"), PROTON("Всё через Proton VPN")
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
    val exact: Boolean = false,
)

class Catalog(json: String) {
    companion object {
        // V2DPI revision 32, Routes::default() and foreign_rules().
        // Keep ordinary Google sign-in, Play, YouTube and Telegram separate.
        val foreign = setOf("openai", "claude", "gemini", "grok", "notion", "patreon", "medium")
    }
    private val source = JSONObject(json)
    private fun service(id: String, title: String, enabled: Boolean = false,
                        directInDpi: List<String> = emptyList(), exact: Boolean = false): Service =
        Service(id, title, source.getJSONArray(id).strings(),
            when {
                id in foreign -> Route.VLESS
                enabled -> Route.DPI
                else -> Route.DIRECT
            },
            source.optJSONArray(id + "Networks")?.strings().orEmpty(), directInDpi, exact)

    val services = listOf(
        service("youtube", "YouTube", true),
        service("discord", "Discord", true),
        service("twitter", "X / Twitter", true),
        service("instagram", "Instagram", true),
        service("facebook", "Facebook", true),
        service("telegram", "Telegram", true),
        service("openai", "ChatGPT"),
        service("claude", "Claude"),
        service("gemini", "Gemini и AI Studio", exact = true),
        service("grok", "Grok"),
        service("notion", "Notion"),
        service("linkedin", "LinkedIn", true, directInDpi = listOf("static.licdn.com")),
        service("soundcloud", "SoundCloud", true, directInDpi = listOf("m.soundcloud.com")),
        service("rutracker", "RuTracker", true),
        service("medium", "Medium"),
        service("patreon", "Patreon"),
        service("twitch", "Twitch"),
        service("steam", "Steam", true),
        service("pinterest", "Pinterest"),
        service("vercel", "Vercel", true)
    )
    val byId = services.associateBy { it.id }
}

data class Profile(
    val routes: Map<String, Route> = emptyMap(),
    val custom: Map<String, Route> = emptyMap(),
    val library: ServerLibrary = ServerLibrary(),
    val preset: Preset = Preset.BUILTIN,
    val resolver: Resolver = Resolver.AUTO,
    val excluded: Set<String> = emptySet(),
    val theme: Appearance = Appearance.SYSTEM,
    val warp: WarpAccount? = null,
    val proton: ProtonAccount? = null,
    val otherProton: List<ProtonAccount> = emptyList(),
    val finder: FinderOptions = FinderOptions(),
    val telegramFallback: Route = Route.DIRECT,
) {
    init {
        require(telegramFallback in setOf(Route.DIRECT, Route.WARP, Route.VLESS))
        require(otherProton.size < 32 && (proton != null || otherProton.isEmpty()))
        require(otherProton.all { it.selected == null })
        require(protonFiles.distinct().size == protonFiles.size)
    }

    val protonFiles get() = listOfNotNull(proton?.select(null)) + otherProton

    fun addProton(account: ProtonAccount): Profile {
        require(account.selected == null)
        if (proton == null) return copy(proton = account)
        if (account in protonFiles) throw LinkError("Этот файл уже добавлен")
        if (protonFiles.size >= 32) throw LinkError("Сохранено 32 файла. Сначала удалите ненужные.")
        return copy(otherProton = otherProton + account)
    }

    fun chooseProton(next: ProtonAccount): Profile {
        val file = next.select(null)
        require(file in protonFiles)
        return copy(proton = next, otherProton = protonFiles - file)
    }

    val server get() = library.preferred
    val allVless get() = preset == Preset.FULL
    val fullRoute get() = when (preset) {
        Preset.FULL -> Route.VLESS
        Preset.WARP -> Route.WARP
        Preset.PROTON -> Route.PROTON
        else -> null
    }
    fun route(service: Service) = fullRoute ?: if (preset == Preset.CUSTOM)
        routes[service.id] ?: service.default else service.default

    fun configured(mode: Route) = when (mode) {
        Route.VLESS -> server != null
        Route.WARP -> warp?.ready == true
        Route.PROTON -> warp?.ready == true && proton != null
        else -> true
    }

    fun requested(mode: Route): Boolean {
        fullRoute?.let { return it == mode }
        if (preset == Preset.BUILTIN) return mode == Route.VLESS
        return mode in routes.values || mode in custom.values ||
            (mode == Route.VLESS && Catalog.foreign.any { it !in routes })
    }
    // This is a preference of the WebSocket transport, not a rule for the
    // entire service. Switching it must not activate unrelated custom rules.
    val telegramTunnel: Route? get() = telegramFallback.takeIf {
        it.tunnel && configured(it) && fullRoute == null &&
            (preset != Preset.CUSTOM || (routes["telegram"] ?: Route.DPI) == Route.DPI)
    }

    fun usesServer() = configured(Route.VLESS) && (requested(Route.VLESS) || telegramTunnel == Route.VLESS)
    fun usesProton() = configured(Route.PROTON) && requested(Route.PROTON)
    fun usesWarp() = configured(Route.WARP) && (requested(Route.WARP) || usesProton() || telegramTunnel == Route.WARP)

    fun foreignProton(): Profile {
        require(configured(Route.PROTON))
        return copy(preset = Preset.CUSTOM, routes = routes + Catalog.foreign.associateWith { Route.PROTON })
    }
    fun hasRules() = custom.isNotEmpty() || routes.isNotEmpty() || telegramFallback != Route.DIRECT
    // A missing server must not turn a private route into an ordinary connection.
    fun withLibrary(value: ServerLibrary) = copy(library = value,
        telegramFallback = if (telegramFallback == Route.VLESS && value.nodes.isEmpty()) Route.DIRECT else telegramFallback,
        preset = if (allVless && value.nodes.isEmpty()) Preset.BUILTIN else preset)
    fun withoutWarp() = copy(warp = null,
        telegramFallback = if (telegramFallback == Route.WARP) Route.DIRECT else telegramFallback)
    fun clearServer() = withLibrary(ServerLibrary())

    fun sameConnection(other: Profile): Boolean {
        if (copy(theme = other.theme, library = other.library, warp = other.warp, proton = other.proton,
                otherProton = other.otherProton, finder = other.finder) != other) return false
        if (usesWarp() != other.usesWarp() || usesProton() != other.usesProton()) return false
        if (usesWarp() && warp != other.warp) return false
        if (usesProton() && !requireNotNull(proton).sameTunnel(requireNotNull(other.proton))) return false
        if (!usesServer() && !other.usesServer()) return true
        return library.activeNodes.map { it.id } == other.library.activeNodes.map { it.id }
    }

    fun encode(): String = JSONObject().apply {
        put("version", 3)
        warp?.let { put("warp", it.json()) }
        proton?.let { put("proton", it.json()) }
        put("finder", finder.json())
        if (telegramFallback != Route.DIRECT) put("telegramFallback", telegramFallback.name)
        put("protonFiles", JSONArray(otherProton.map { it.json() }))
        put("routes", JSONObject(routes.mapValues { it.value.name }))
        put("custom", JSONObject(custom.mapValues { it.value.name }))
        put("library", library.json())
        put("preset", preset.name)
        put("resolver", resolver.name)
        put("excluded", JSONArray(excluded.toList()))
        put("theme", theme.name)
    }.toString()

    companion object {
        const val CUSTOM_LIMIT = 100

        fun decode(raw: String): Profile {
            val obj = JSONObject(raw)
            val version = obj.getInt("version")
            require(version in 1..3)
            fun rules(key: String) = obj.getJSONObject(key).let { values ->
                values.keys().asSequence().associateWith { Route.valueOf(values.getString(it)) }
            }
            return Profile(
                rules("routes"), rules("custom"),
                if (version == 1) ServerLibrary(if (obj.has("server")) parseServer(obj.getString("server")) else null)
                else ServerLibrary.decode(obj.getJSONObject("library")),
                Preset.valueOf(obj.getString("preset")),
                Resolver.valueOf(obj.getString("resolver")),
                obj.getJSONArray("excluded").strings().toSet(),
                Appearance.valueOf(obj.getString("theme")),
                obj.optJSONObject("warp")?.let(WarpAccount::decode),
                obj.optJSONObject("proton")?.let(ProtonAccount::decode),
                obj.optJSONArray("protonFiles")?.let { files ->
                    require(files.length() < 32)
                    List(files.length()) { ProtonAccount.decode(files.getJSONObject(it)) }
                }.orEmpty(),
                obj.optJSONObject("finder")?.let(FinderOptions::decode) ?: FinderOptions(),
                Route.valueOf(obj.optString("telegramFallback", Route.DIRECT.name)),
            ).also {
                it.fullRoute?.let { mode -> require(it.configured(mode)) }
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
