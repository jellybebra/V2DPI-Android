package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

// Reachable sources from v2dpi-profile. Keep the stability thresholds of v2dpi-finder.
internal val defaultFeeds = listOf(
    "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/verified/configs.txt",
    "https://raw.githubusercontent.com/luxxuria/harvester/main/speed_tested.txt",
    "https://raw.githubusercontent.com/luxxuria/harvester/main/ping_tested.txt",
    "https://raw.githubusercontent.com/Danialsamadi/v2go/main/AllConfigsSub.txt",
    "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt",
)

private val countries = Locale.getISOCountries().toSet() + "XK"
const val POOL_SIZE = 5
const val FRESH_MS = 100_000L
internal const val FINDER_LIMIT = 450
internal const val PROBE_INTERVAL = 15_000L

class FinderSource private constructor(internal val link: String, val label: String, val enabled: Boolean) {
    override fun toString() = "Источник поиска"
    override fun hashCode() = link.hashCode()
    override fun equals(other: Any?) = other is FinderSource && link == other.link && enabled == other.enabled
    fun toggle() = FinderSource(link, label, !enabled)
    val rawNode get() = link.startsWith("vless://", true)

    companion object {
        fun parse(text: String): FinderSource {
            val value = text.trim()
            val active = !value.startsWith('#')
            val input = value.removePrefix("#").trim()
            if (input.startsWith("vless://", true)) {
                if (!parseServer(input).discoverable) throw LinkError("Для поиска нужен VLESS REALITY с публичным IPv4")
                return FinderSource(input, "VLESS · REALITY", active)
            }
            if (!input.startsWith("https://", true)) throw LinkError("Укажите подписку HTTPS или ссылку VLESS")
            val source = Subscription.parse(input)
            if (domain(source.host) == null && !publicIPv4(source.host)) throw LinkError("Укажите публичный адрес подписки")
            val name = if (source.url in defaultFeeds) {
                val path = source.url.substringAfter(".com/")
                val owner = path.substringBefore('/')
                if (owner == "luxxuria") "$owner · " + path.substringAfterLast('/').substringBefore('_') else owner
            } else source.host
            return FinderSource(source.url, name, active)
        }
    }
}

internal val defaultFinderSources by lazy { defaultFeeds.map(FinderSource::parse) }

data class FinderOptions(
    val sources: List<FinderSource> = defaultFinderSources,
    val udp: Boolean = true,
    val speed: Boolean = false,
    val regions: Set<String> = emptySet(),
) {
    init {
        if (sources.size > 64 || sources.sumOf { it.link.length } > 256 * 1024)
            throw LinkError("Слишком много источников")
        if (sources.distinctBy { it.link }.size != sources.size) throw LinkError("Этот источник уже добавлен")
        if (!regions.all { it in countries }) throw LinkError("Используйте двухбуквенные коды стран")
    }
    val active get() = sources.filter { it.enabled }
    override fun toString() = "Параметры поиска"
    fun json() = JSONObject().put("udp", udp).put("speed", speed).put("regions", JSONArray(regions.toList()))
        .put("sources", JSONArray(sources.map { (if (it.enabled) "" else "# ") + it.link }))

    fun accepts(result: ExitCheck): Boolean = result.ok && (!udp || result.udp) &&
        (regions.isEmpty() || result.country in regions)

    companion object {
        fun decode(obj: JSONObject): FinderOptions {
            fun strings(key: String) = obj.getJSONArray(key).let { values ->
                List(values.length()) { values.getString(it) }
            }
            return FinderOptions(strings("sources").map(FinderSource::parse), obj.getBoolean("udp"),
                obj.getBoolean("speed"), strings("regions").toSet())
        }
    }
}

// One endpoint per session. A feed cannot make us test multiple accounts
// on the same host and port. Input order is round-robin across subscriptions.
internal fun finderCandidates(lists: List<List<Server>>, existing: Set<String>): List<Server> {
    val result = mutableListOf<Server>()
    val seen = hashSetOf<String>()
    val queues = lists.map { it.iterator() }
    while (result.size < FINDER_LIMIT && queues.any { it.hasNext() }) {
        for (queue in queues) {
            while (queue.hasNext()) {
                val node = queue.next()
                if (node.discoverable && node.id !in existing && seen.add(node.endpointId)) {
                    result.add(node)
                    break
                }
            }
            if (result.size == FINDER_LIMIT) break
        }
    }
    return result
}

internal fun readFinderFeed(body: ByteArray): List<Server> =
    subscriptionText(body).lineSequence().map(String::trim)
        .filter { it.length <= 16384 && it.startsWith("vless://", true) }
        .take(5000).mapNotNull { try { parseServer(it.substringBefore('#')) } catch (_: LinkError) { null } }
        .filter { it.discoverable }.distinctBy { it.endpointId }.take(FINDER_LIMIT).toList()

data class FinderHit(
    val server: Server, val result: ExitCheck, val first: Long, val last: Long,
    val times: List<Long>, val number: Int, val source: String,
) {
    val ready get() = times.size >= 3 && last - first >= 30_000L
    val latency get() = times.sorted()[times.size / 2]
    val title get() = countryLabel(result.country) + " · №" + number
    val next get() = last + PROBE_INTERVAL
    fun fresh(now: Long) = now - last in 0..FRESH_MS
    fun forLibrary(): String {
        // Do not store advertising, invisible characters or names supplied by a feed.
        return server.link.substringBefore('#') + "#" + URLEncoder.encode(title, "UTF-8").replace("+", "%20")
    }

    companion object {
        fun observe(node: Server, previous: FinderHit?, report: ExitCheck, options: FinderOptions,
                    number: Int, now: Long, source: String = ""): FinderHit? {
            if (!options.accepts(report)) return null
            val prior = previous?.takeIf { it.server.id == node.id && it.result.country == report.country && it.fresh(now) }
            return FinderHit(node, report, prior?.first ?: now, now, prior?.times.orEmpty() + report.ms, number, source)
        }
    }
}
