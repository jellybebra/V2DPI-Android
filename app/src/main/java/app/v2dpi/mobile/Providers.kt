package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.Locale

// These objects are only serialized inside Vault or the anonymous pipe to the
// native engine. Never expose a .conf path, bearer token or key in UI state logs.
class WarpAccount private constructor(internal val data: String, val ready: Boolean) {
    override fun toString() = "WARP"
    override fun equals(other: Any?) = other is WarpAccount && ready == other.ready && data == other.data
    override fun hashCode() = data.hashCode()
    fun json() = JSONObject().put("ready", ready).put("data", data)

    fun outbound(): JSONObject {
        check(ready)
        return JSONObject().put("type", "warp").put("tag", "warp").put("device", JSONObject(data))
    }

    companion object {
        fun read(data: String, ready: Boolean): WarpAccount {
            require(data.length in 1..16384)
            val o = JSONObject(data)
            val keys = if (ready) listOf("privateKey", "peerKey", "endpoint")
                else listOf("ID", "Token", "PrivateKey", "PublicKey")
            for (key in keys) require(o.getString(key).isNotBlank())
            if (ready) {
                require(publicIPv4(o.getString("endpoint")))
                require(o.getJSONArray("addresses").length() in 1..2)
            }
            return WarpAccount(data, ready)
        }
        fun decode(obj: JSONObject) = read(obj.getString("data"), obj.getBoolean("ready"))
    }
}

internal fun publicIPv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map {
        val n = it.toIntOrNull() ?: return false
        if (n !in 0..255 || it != n.toString()) return false
        n
    }
    val (a, b) = octets
    return a in 1..223 && a !in setOf(10, 127) && !(a == 172 && b in 16..31) &&
        !(a == 192 && b == 168) && !(a == 169 && b == 254) && !(a == 100 && b in 64..127) &&
        !(a == 198 && b in 18..19)
}

private val peerName = Regex("[A-Z]{2}[A-Z-]*#[0-9]{1,6}")
private val keyPattern = Regex("[A-Za-z0-9+/]{43}=")
private fun validKey(value: String) = keyPattern.matches(value) && runCatching {
    val raw = Base64.getDecoder().decode(value)
    raw.size == 32 && raw.any { it != 0.toByte() } && Base64.getEncoder().encodeToString(raw) == value
}.getOrDefault(false)

fun countryLabel(code: String): String = if (code.length != 2) "" else
    Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.forLanguageTag("ru")).ifBlank { code }

data class ProtonPeer(val name: String, val city: String, internal val address: String, internal val publicKey: String) {
    val country get() = if (peerName.matches(name)) name.take(2) else ""
    init {
        require(name == "Из файла" || peerName.matches(name))
        require(city.length <= 100 && city.none(Char::isISOControl))
        require(publicIPv4(address) && validKey(publicKey))
    }
    override fun toString() = name
    fun json() = JSONObject().put("name", name).put("city", city).put("address", address).put("key", publicKey)
    fun sameEndpoint(peer: ProtonPeer) = peer.publicKey == publicKey && peer.address == address

    companion object {
        fun decode(o: JSONObject) = ProtonPeer(o.getString("name"), o.getString("city"),
            o.getString("address"), o.getString("key"))
    }
}

class ProtonAccount private constructor(private val secret: String, val original: ProtonPeer, val selected: ProtonPeer?) {
    init { require(validKey(secret)) }
    val peer get() = selected ?: original
    override fun toString() = "Proton VPN"
    override fun equals(other: Any?) = other is ProtonAccount && other.secret == secret &&
        original == other.original && selected == other.selected
    override fun hashCode() = original.hashCode()
    fun sameTunnel(other: ProtonAccount) = secret == other.secret && peer.sameEndpoint(other.peer)
    // The file peer has one canonical representation, including during
    // measurements keyed by the account and its selected endpoint.
    fun select(server: ProtonPeer?): ProtonAccount {
        val normalized = server?.takeUnless { original.sameEndpoint(it) }
        return if (selected == normalized) this else ProtonAccount(secret, original, normalized)
    }
    fun json() = JSONObject().put("key", secret).put("file", original.json()).apply {
        selected?.let { put("selected", it.json()) }
    }
    fun endpoint() = JSONObject().apply {
        put("type", "wireguard")
        put("tag", "proton")
        put("address", JSONArray(listOf("10.2.0.2/32")))
        put("private_key", secret)
        put("mtu", 1280)
        put("detour", "warp")
        put("peers", JSONArray().put(JSONObject().apply {
            put("address", peer.address)
            put("port", 51820)
            put("public_key", peer.publicKey)
            put("allowed_ips", JSONArray(listOf("0.0.0.0/0")))
            put("persistent_keepalive_interval", 25)
        }))
    }

    companion object {
        const val MAX_BYTES = 32768
        fun decode(o: JSONObject) = ProtonAccount(o.getString("key"), ProtonPeer.decode(o.getJSONObject("file")),
            o.optJSONObject("selected")?.let(ProtonPeer::decode))

        // Only accept the declarative subset emitted by Proton. Never execute
        // wg-quick hooks or apply routes, DNS, MTU or shell text from the file.
        fun parse(source: String): ProtonAccount {
            try {
                require(source.toByteArray().size <= MAX_BYTES)
                val data = mutableMapOf<String, String>()
                var name: String? = null
                var section = ""
                for (raw in source.removePrefix("\uFEFF").lineSequence()) {
                    val line = raw.trim()
                    if (line.isBlank()) continue
                    if (line.startsWith("#")) {
                        val label = line.drop(1).trim()
                        if (name == null && peerName.matches(label)) name = label
                        continue
                    }
                    if (line == "[Interface]") { require(section.isEmpty()); section = line; continue }
                    if (line == "[Peer]") { require(section == "[Interface]"); section = line; continue }
                    val key = line.substringBefore('=').trim()
                    val value = line.substringAfter('=', "").trim()
                    val allowed = when (section) {
                        "[Interface]" -> setOf("Address", "PrivateKey", "DNS", "MTU")
                        "[Peer]" -> setOf("PublicKey", "Endpoint", "AllowedIPs", "PersistentKeepalive")
                        else -> emptySet()
                    }
                    require(key in allowed && value.isNotEmpty() && data.put(key, value) == null)
                }
                require("10.2.0.2/32" in data.getValue("Address").split(',').map(String::trim))
                require("0.0.0.0/0" in data.getValue("AllowedIPs").split(',').map(String::trim))
                val remote = data.getValue("Endpoint")
                require(remote.endsWith(":51820"))
                val peer = ProtonPeer(name ?: "Из файла", "", remote.removeSuffix(":51820"), data.getValue("PublicKey"))
                return ProtonAccount(data.getValue("PrivateKey"), peer, null)
            } catch (_: Exception) {
                throw LinkError("Нужен файл WireGuard в формате .conf из Proton VPN")
            }
        }
    }
}

const val PROTON_DIRECTORY = "https://raw.githubusercontent.com/qdm12/gluetun-servers/main/pkg/servers/protonvpn.json"

fun protonDirectory(json: String): List<ProtonPeer> {
    val rows = JSONObject(json).getJSONArray("servers")
    return (0 until rows.length()).asSequence().mapNotNull { i ->
        val item = rows.optJSONObject(i) ?: return@mapNotNull null
        if (item.opt("free") != true || item.optString("vpn") != "wireguard" ||
            item.optBoolean("secure_core") || item.optBoolean("tor") ||
            !item.optString("hostname").endsWith(".protonvpn.net")) return@mapNotNull null
        runCatching {
            val name = item.getString("server_name")
            require(peerName.matches(name))
            ProtonPeer(name, item.optString("city").takeIf { it != "null" }.orEmpty(),
                item.getJSONArray("ips").getString(0), item.getString("wgpubkey"))
        }.getOrNull()
    }.distinctBy { it.name }.take(2000)
        .sortedWith(compareBy<ProtonPeer> { countryLabel(it.country) }.thenBy { it.name.substringAfter('#').toInt() })
        .toList().also { if (it.isEmpty()) throw LinkError("В каталоге нет бесплатных серверов") }
}

data class ExitCheck(val ms: Long, val country: String, val warp: Boolean, val udp: Boolean, val kbps: Long,
                     val upload: Long = 0, val at: Long = System.currentTimeMillis()) {
    val ok get() = ms > 0
    fun passed(route: Route) = ok && if (route == Route.WARP) warp else !warp
    companion object {
        fun parse(fields: List<String>): ExitCheck {
            require(fields.size == 6)
            val (ms, country, warp, udp, kbps) = fields
            require(country == "-" || country.matches(Regex("[A-Z]{2}")))
            return ExitCheck(ms.toLong(), if (country == "-") "" else country,
                warp.toBooleanStrict(), udp.toBooleanStrict(), kbps.toLong(), fields[5].toLong()).also {
                require(it.ms in 0..60000 && it.ok == it.country.isNotEmpty() && it.kbps >= 0 && it.upload >= 0)
            }
        }
    }
}
