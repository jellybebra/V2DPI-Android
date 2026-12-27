package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64

fun sharedLink(text: String?): String? {
    if (text.isNullOrBlank() || text.length > 32768) return null
    return text.lineSequence().map(String::trim).filter { row ->
        listOf("https://", "http://", "vless://").any { row.startsWith(it, true) }
    }.singleOrNull()?.takeIf { it.length <= 16384 && it.none(Char::isISOControl) }
}

// A source URL can contain a bearer token in either the path or the query.
class Subscription private constructor(internal val url: String, val host: String, val plain: Boolean) {
    override fun toString() = host
    override fun equals(other: Any?) = other is Subscription && url == other.url
    override fun hashCode() = url.hashCode()

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        fun parse(input: String): Subscription {
            try {
                val value = input.trim().substringBefore('#')
                require(value.length in 1..16384 && value.none { it.isISOControl() })
                val uri = URI(value)
                val scheme = uri.scheme.lowercase()
                val host = requireNotNull(uri.host).lowercase()
                require(scheme == "https" || scheme == "http")
                require(uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535))
                val standard = if (scheme == "https") 443 else 80
                val port = if (uri.port == -1 || uri.port == standard) "" else ":${uri.port}"
                // Never re-encode or sort a signed query.
                val tail = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                return Subscription("$scheme://$host$port$tail", host, scheme == "http")
            } catch (_: Exception) {
                throw LinkError("Проверьте ссылку на подписку")
            }
        }
    }
}

data class ServerGroup(
    val source: Subscription?,
    val nodes: List<Server>,
    val updated: Long = 0,
    val skipped: Int = 0,
) {
    val title get() = source?.host ?: "Мои серверы"
}

// Sources have independent membership. Two providers can offer the same server.
// Its connection is only created and probed once, even across source refreshes.
data class ServerLibrary(
    val groups: List<ServerGroup> = emptyList(),
    val selected: String? = null,
    val automatic: Boolean = false,
    val priority: List<String> = emptyList(),
) {
    constructor(server: Server?) : this(
        if (server == null) emptyList() else listOf(ServerGroup(null, listOf(server))), server?.id
    )

    val nodes = groups.flatMap { it.nodes }.distinctBy { it.id }
    val byId = nodes.associateBy { it.id }
    val order = priority.map { byId.getValue(it) }
    val preferred = if (automatic) order.first() else byId[selected]
    val activeNodes = if (automatic) order else listOfNotNull(preferred)

    init {
        require(groups.distinctBy { it.source }.size == groups.size)
        require(groups.all { it.nodes.isNotEmpty() && it.nodes.distinctBy { n -> n.id }.size == it.nodes.size })
        require(if (nodes.isEmpty()) selected == null else selected in byId)
        require(priority.distinct() == priority && priority.size <= MAX_AUTO)
        require(!automatic || order.size >= 2)
        if (groups.sumOf { it.nodes.size } > MAX_STORED || groups.size > 128)
            throw LinkError("Слишком много серверов или подписок")
        if (groups.sumOf { g -> g.nodes.sumOf { it.link.length } } > 8 * 1024 * 1024)
            throw LinkError("Общий размер ссылок слишком велик")
    }

    fun suggestedOrder(): List<String> = priority.ifEmpty {
        (listOfNotNull(selected) + byId.keys).distinct().take(MAX_AUTO)
    }

    fun choose(id: String): ServerLibrary {
        require(id in byId)
        return copy(selected = id, automatic = false)
    }

    fun add(node: Server, replacing: String? = null): ServerLibrary {
        if (node.id != replacing && node.id in byId) throw LinkError("Этот сервер уже добавлен")
        val own = groups.firstOrNull { it.source == null }?.nodes.orEmpty()
        if (replacing != null && own.none { it.id == replacing }) throw LinkError("Сервер уже удалён")
        val list = if (replacing == null) own + node else own.map { if (it.id == replacing) node else it }
        return replace(ServerGroup(null, list), replacing?.let { it to node.id })
    }

    fun remove(group: ServerGroup, id: String? = null): ServerLibrary {
        require(group in groups)
        val keep = if (id == null) emptyList() else group.nodes.filterNot { it.id == id }
        return replace(group.copy(nodes = keep))
    }

    fun update(group: ServerGroup): ServerLibrary {
        require(group.source != null && group.nodes.isNotEmpty())
        return replace(group)
    }

    private fun replace(group: ServerGroup, edited: Pair<String, String>? = null): ServerLibrary {
        val existing = groups.indexOfFirst { it.source == group.source }
        val next = groups.toMutableList()
        if (existing < 0) next.add(if (group.source == null) 0 else groups.size, group)
        else if (group.nodes.isEmpty()) next.removeAt(existing)
        else next[existing] = group
        val ids = next.flatMap { it.nodes }.mapTo(linkedSetOf()) { it.id }
        fun retained(id: String?): String? = when {
            id == null -> null
            edited != null && id == edited.first -> edited.second
            id in ids -> id
            else -> null
        }
        val kept = priority.mapNotNull(::retained).distinct()
        val manual = retained(selected) ?: kept.firstOrNull() ?: ids.firstOrNull()
        return ServerLibrary(next, manual, automatic && kept.size >= 2, kept)
    }

    fun json() = JSONObject().apply {
        put("groups", JSONArray().apply {
            for (g in groups) put(JSONObject().apply {
                g.source?.let { put("source", it.url) }
                put("updated", g.updated)
                put("skipped", g.skipped)
                put("links", JSONArray(g.nodes.map { it.link }))
            })
        })
        put("selected", nodes.indexOfFirst { it.id == selected })
        put("auto", automatic)
        put("priority", JSONArray(order.map(nodes::indexOf)))
    }

    companion object {
        const val MAX_AUTO = 8
        const val MAX_STORED = 2048

        fun decode(obj: JSONObject): ServerLibrary {
            val groups = obj.getJSONArray("groups").let { all ->
                List(all.length()) { i ->
                    val g = all.getJSONObject(i)
                    val links = g.getJSONArray("links")
                    ServerGroup(if (g.has("source")) Subscription.parse(g.getString("source")) else null,
                        List(links.length()) { parseServer(links.getString(it)) }, g.getLong("updated"), g.getInt("skipped"))
                }
            }
            val nodes = groups.flatMap { it.nodes }.distinctBy { it.id }
            val selected = obj.getInt("selected")
            val priorities = obj.getJSONArray("priority")
            return ServerLibrary(groups, if (selected == -1) null else nodes[selected].id, obj.getBoolean("auto"),
                List(priorities.length()) { nodes[priorities.getInt(it)].id })
        }
    }
}

internal fun subscriptionText(body: ByteArray): String {
    if (body.size > Subscription.MAX_BYTES) throw LinkError("Подписка больше 4 МБ")
    fun decode(bytes: ByteArray) = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        .toString().trim().removePrefix("\uFEFF").trim()
    return try {
        val raw = decode(body)
        if (raw.startsWith("[") || raw.startsWith("{") || raw.contains("://")) raw else {
            val compact = raw.filterNot(Char::isWhitespace).replace('-', '+').replace('_', '/')
            decode(Base64.getDecoder().decode(compact))
        }
    } catch (_: Exception) {
        throw LinkError("Нужны ссылки VLESS, Base64 или JSON Happ")
    }
}

fun readSubscription(source: Subscription, body: ByteArray, now: Long = System.currentTimeMillis()): ServerGroup {
    val content = subscriptionText(body)
    val entries = linkedMapOf<String, Server>()
    var skipped = 0
    val nodes = if (content.startsWith("[") || content.startsWith("{")) {
        happServers(content)
    } else content.lineSequence().map(String::trim).filterNot { it.isEmpty() || it.startsWith("#") }.map {
        try { parseServer(it) } catch (_: LinkError) { null }
    }
    for (n in nodes) {
        if (n == null) { skipped++; continue }
        if (n.id in entries) continue
        if (entries.size >= 1024) throw LinkError("В подписке больше 1024 серверов")
        entries[n.id] = n
    }
    if (entries.isEmpty()) throw LinkError("В подписке нет поддерживаемых серверов VLESS")
    return ServerGroup(source, entries.values.toList(), now, skipped)
}
