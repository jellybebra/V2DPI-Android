package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject

internal class UnsupportedCatalog : Exception()

private val identifier = Regex("[a-z][A-Za-z0-9_-]{0,47}")
private val cacheHost = Regex("""rr?[0-9]+---sn-[a-z0-9-]+\.googlevideo\.com""")
private val cacheGroup = Regex("[a-z0-9-]{1,48}")

private fun JSONArray.values(max: Int = 256): List<String> {
    require(length() <= max)
    return List(length()) { get(it) as String }.also { require(it.distinct().size == it.size) }
}

private fun validNetwork(value: String): Boolean {
    val prefix = value.substringAfter('/', "").toIntOrNull() ?: return false
    val octets = value.substringBefore('/').split('.')
    if (prefix !in 8..32 || octets.size != 4) return false
    var ip = 0L
    for (part in octets) {
        val n = part.toIntOrNull() ?: return false
        if (n !in 0..255 || n.toString() != part) return false
        ip = (ip shl 8) or n.toLong()
    }
    return ip and ((1L shl (32 - prefix)) - 1) == 0L &&
        octets.first().toInt() in 1..223 && octets.first() !in listOf("10", "127") &&
        !value.startsWith("192.168.") && !value.startsWith("169.254.") &&
        !(octets.first() == "172" && octets[1].toInt() in 16..31)
}

internal class CacheRules(source: JSONObject) {
    val blocked = source.getJSONArray("blocked").values()
    val regionalTcp = source.getJSONArray("regionalTcp").values()
    val groups = source.getJSONArray("groups").values(64)
    init {
        require(groups.all(cacheGroup::matches))
        require((blocked + regionalTcp).all { cacheHost.matches(it) && domain(it) == it })
        require(regionalTcp.all { it !in blocked && it.startsWith("rr") &&
            it.substringAfter("---sn-").removeSuffix(".googlevideo.com") in groups })
    }
    val probes = blocked.map { it.removeSuffix(".googlevideo.com") + ".c.youtube.com" }
    // The signed catalog carries the regional TCP exceptions as exact names
    // for older clients. Only expand the measured groups, never remote regexes.
    private val regionalGroups = groups.filter { group ->
        group in setOf("gvnuxaxjvh-3gg6", "gvnuxaxjvh-3ggz", "hxb54vo-3gg6") &&
            regionalTcp.any { it.endsWith("---sn-$group.googlevideo.com") }
    }
    // A signed update can withdraw a primary or exclude its spare. Never
    // expand a pair to neighbouring numbers or accept a remote redirect.
    val tcpFallback = listOf(
        "rr1---sn-gvnuxaxjvh-3gg6" to "rr2---sn-gvnuxaxjvh-3gg6",
        "rr5---sn-gvnuxaxjvh-3ggz" to "rr6---sn-gvnuxaxjvh-3ggz",
    ).mapNotNull { (primary, spare) ->
        "$primary.googlevideo.com".takeIf { it in regionalTcp && "$spare.googlevideo.com" !in blocked }
    }
    // A changed address stays on the regular TCP path. Signed exclusions
    // and regional TCP-only groups take precedence over this short list.
    val quicPeers = mapOf(
        "rr3---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.206",
        "rr5---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.208",
        "rr6---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.209",
        "rr2---sn-8ph2xajvh-3ggs.googlevideo.com" to "89.113.122.109",
        "r7---sn-ug5onuxaxjvh-n8v6.googlevideo.com" to "188.43.61.146",
        "rr7---sn-ug5onuxaxjvh-n8v6.googlevideo.com" to "188.43.61.146",
    ).filterKeys { host ->
        host !in blocked && host !in regionalTcp &&
            host.substringAfter("---sn-").removeSuffix(".googlevideo.com") !in groups
    }

    val tcpPatterns = if (regionalGroups.isEmpty()) emptyList() else listOf(
        "^rr[0-9]{1,2}---sn-(" + regionalGroups.joinToString("|") + """)\.googlevideo\.com$""")
    // Generate the same bounded matcher as the desktop. No remote regex or engine JSON.
    val patterns = if (groups.isEmpty()) emptyList() else listOf(
        "^rr[^.]*---sn-(" + groups.joinToString("|") + """)\.googlevideo\.com$""")
}

class Catalog private constructor(source: JSONObject) {
    companion object {
        val bundled: Catalog by lazy {
            requireNotNull(Catalog::class.java.getResourceAsStream("/v2dpi-routing.json"))
                .bufferedReader().use { Catalog(it.readText()) }
        }

        /** Only called on the output of the engine's verify-catalog command. */
        internal fun newer(verified: String, installed: Catalog): Catalog? {
            val document = JSONObject(verified)
            if (document.getLong("revision") <= installed.revision) return null
            return Catalog(document).also { next ->
                // A missing service must never silently discard the user's selected route.
                if (!next.byId.keys.containsAll(installed.byId.keys)) throw UnsupportedCatalog()
            }
        }
    }

    internal constructor(text: String) : this(JSONObject(text))

    val revision = source.getLong("revision").also { require(it > 0) }
    private val shared = source.optJSONObject("shared")?.takeIf { it.optInt("schema") == 1 }
        ?: throw UnsupportedCatalog()
    internal val youtube = CacheRules(shared.getJSONObject("youtube"))
    internal val metaDirect = shared.getJSONArray("metaDirect").values(32)
    private val networks = shared.getJSONArray("telegramNetworks").values(64).also {
        require(it.isNotEmpty() && it.all(::validNetwork))
    }
    private fun service(rule: JSONObject): Service {
        val id = rule.getString("id")
        val title = rule.getString("title")
        require(identifier.matches(id) && title.isNotBlank() && title.length <= 60 &&
            title.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        val route = when (rule.getString("route")) {
            "direct" -> Route.DIRECT
            "dpi" -> Route.DPI
            "vless" -> Route.VLESS
            else -> throw UnsupportedCatalog()
        }
        if (id == "youtube" || id == "telegram") require(route == Route.DPI)
        val names = shared.getJSONObject("domains")
        val refs = listOf(id) + rule.optJSONArray("also")?.values(8).orEmpty()
        val hosts = refs.flatMap { names.getJSONArray(it).values() } + rule.optJSONArray("extra")?.values().orEmpty()
        val direct = rule.optJSONArray("direct")?.values(64).orEmpty()
        require(hosts.isNotEmpty() && hosts.size <= 256 && hosts.all { domain(it) == it })
        require(direct.all { d -> domain(d) == d && hosts.any { d == it || d.endsWith(".$it") } })
        return Service(id, title, hosts, route, if (id == "telegram") networks else emptyList(),
            direct, rule.optBoolean("exact"))
    }

    val services = shared.getJSONArray("android").let { rows ->
        require(rows.length() in 1..64)
        List(rows.length()) { service(rows.getJSONObject(it)) }
    }
    val byId = services.associateBy { it.id }
    val foreign = services.filter { it.default == Route.VLESS }.map { it.id }.toSet()
    init {
        require(services.size == byId.size && byId.keys.containsAll(listOf("telegram", "youtube")))
        val names = services.flatMap { it.domains }
        require(names.size <= 1500 && names.distinct().size == names.size)
        require(metaDirect.all { name -> domain(name) == name &&
            byId.getValue("instagram").domains.any { name == it || name.endsWith(".$it") } })
    }
}
