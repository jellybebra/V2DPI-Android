package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.security.MessageDigest

// Keep credentials out of generated toString(), logs, navigation and saved state.
class Server internal constructor(
    internal val link: String,
    val name: String,
    val security: String,
    private val host: String,
    private val port: Int,
    private val uuid: String,
    private val serverName: String,
    private val flow: String,
    private val fingerprint: String?,
    private val alpn: List<String>,
    private val publicKey: String?,
    private val shortId: String,
    private val spiderPath: String,
    private val echConfig: String,
    private val verifyKey: String,
    private val transport: LinkTransport,
) {
    val transportName get() = transport.label

    // Discovery accepts explicit public IPv4 endpoints only. No DNS rebinding,
    // loopback or LAN connections from untrusted subscriptions.
    internal val discoverable get() = security == "REALITY" && publicIPv4(host)
    internal val endpointId get() = "$host:$port"

    // A name or the order of query parameters does not change a connection.
    // This key is local to the current process. The vault stores list positions.
    val id: String by lazy {
        val fields = listOf(host.lowercase(), port, uuid.lowercase(), security, serverName,
            flow, fingerprint.orEmpty(), alpn.joinToString(","), publicKey.orEmpty(),
            shortId.lowercase(), spiderPath, echConfig, verifyKey, transport.json().toString())
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(fields.joinToString("\u0000").toByteArray()))
    }

    fun outbound(): JSONObject = JSONObject().apply {
        put("type", "vless")
        put("tag", "vless")
        put("server", host)
        put("server_port", port)
        put("uuid", uuid)
        if (flow.isNotEmpty()) put("flow", flow)
        if (spiderPath.isNotEmpty()) put("spider_x", spiderPath)
        if (transport.label != "TCP") put("link_transport", transport.json())
        if (verifyKey.isNotEmpty()) put("verify_key", verifyKey)
        if (echConfig.isNotEmpty()) put("ech_config_list", echConfig)
        put("tls", JSONObject().apply {
            put("enabled", true)
            put("server_name", serverName)
            if (alpn.isNotEmpty()) put("alpn", JSONArray(alpn))
            if (fingerprint != null) put("utls", JSONObject().apply {
                put("enabled", true)
                put("fingerprint", fingerprint)
            })
            if (publicKey != null) put("reality", JSONObject().apply {
                put("enabled", true)
                put("public_key", publicKey)
                put("short_id", shortId)
            })
        })
    }
}

internal class LinkTransport(
    val label: String, private val service: String, private val authority: String,
    private val path: String, private val host: String, private val mode: String,
) {
    fun json() = JSONObject().apply {
        put("type", label.lowercase())
        if (service.isNotEmpty()) put("service", service)
        if (authority.isNotEmpty()) put("authority", authority)
        if (path.isNotEmpty()) put("path", path)
        if (host.isNotEmpty()) put("host", host)
        if (mode.isNotEmpty()) put("mode", mode)
    }

    companion object {
        fun parse(q: Map<String, String>): LinkTransport {
            val service = q["servicename"].orEmpty()
            val authority = q["authority"].orEmpty().lowercase()
            val path = q["path"].orEmpty()
            val host = q["host"].orEmpty().lowercase()
            val mode = q["mode"].orEmpty().lowercase()
            require(listOf(service, authority, path, host, mode).all { it.length <= 2048 })
            require(listOf(authority, host).all { it.matches(Regex("[a-z0-9.:\\[\\]-]*")) })
            return when (q["type"].orEmpty().lowercase()) {
                "", "raw", "tcp" -> {
                    require(listOf(service, authority, path, host, mode).all(String::isEmpty))
                    LinkTransport("TCP", "", "", "", "", "")
                }
                "grpc" -> {
                    require(host.isEmpty() && path.isEmpty() && mode in listOf("", "gun", "multi"))
                    LinkTransport("gRPC", service, authority, "", "", mode.ifEmpty { "gun" })
                }
                "xhttp", "splithttp" -> {
                    require(service.isEmpty() && authority.isEmpty() &&
                        mode in listOf("", "auto", "stream-up", "stream-one", "packet-up"))
                    LinkTransport("XHTTP", "", "", path.ifEmpty { "/" }, host, mode.ifEmpty { "auto" })
                }
                else -> throw LinkError("Поддерживаются TCP, gRPC и XHTTP")
            }
        }
    }
}

class LinkError(message: String) : IllegalArgumentException(message)

fun parseServer(text: String): Server {
    try {
        return parse(text.trim())
    } catch (e: LinkError) {
        throw e
    } catch (_: Exception) {
        throw LinkError("Проверьте ссылку VLESS")
    }
}

private fun parse(link: String): Server {
    if (!link.startsWith("vless://", ignoreCase = true)) throw LinkError("Нужна ссылка vless://")
    require(link.length <= 16384 && link.none { it.isISOControl() })
    // Display labels may contain unescaped bars and spaces. Only the
    // connection part must be a strict URI.
    val uri = URI(link.substringBefore('#'))
    require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
    val host = requireNotNull(uri.host)
    val ipv4 = host.split('.').let { parts ->
        parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }
    }
    if (domain(host) == null && !ipv4) throw LinkError("Нужен адрес IPv4 или домен сервера")
    if (uri.port !in 1..65535) throw LinkError("Укажите порт в ссылке")
    val uuid = requireNotNull(uri.userInfo)
    require(uuid.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")))

    // VLESS is a URI, not a form. A literal plus can be part of Base64.
    fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    val q = mutableMapOf<String, String>()
    for (part in uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }) {
        val key = decode(part.substringBefore('=')).lowercase()
        val value = decode(part.substringAfter('=', ""))
        require(q.put(key, value) == null && value.none { it.isISOControl() })
    }
    val allowed = setOf("type", "headertype", "encryption", "security", "pbk", "sid", "fp",
        "flow", "sni", "alpn", "spx", "ech", "allowinsecure", "insecure", "skipcertverify",
        "servicename", "authority", "path", "host", "mode", "pqv", "support-x25519mlkem768")
    if (q.keys.any { it !in allowed })
        throw LinkError("В ссылке есть неподдерживаемые параметры")
    val transport = LinkTransport.parse(q)
    if (q["headertype"].orEmpty() !in setOf("", "none") || q["encryption"].orEmpty() !in setOf("", "none")) {
        throw LinkError("В ссылке нестандартное шифрование или заголовок")
    }
    if (listOf("allowinsecure", "insecure", "skipcertverify").any { q[it].orEmpty().lowercase() !in setOf("", "false", "0") })
        throw LinkError("Нужна ссылка с проверкой сертификата")
    val security = q["security"].orEmpty().lowercase()
    if (security != "tls" && security != "reality") throw LinkError("Поддерживаются TLS и REALITY")
    val alpn = q["alpn"]?.takeIf(String::isNotEmpty)?.split(',').orEmpty()
    val path = q["spx"].orEmpty()
    var ech = q["ech"].orEmpty()
    if (ech.isNotEmpty()) {
        val bytes = runCatching { Base64.getDecoder().decode(ech) }.getOrNull()
        if (security != "tls" || bytes == null || bytes.size !in 7..3072 ||
            (bytes[0].toInt() and 255) * 256 + (bytes[1].toInt() and 255) != bytes.size - 2)
            throw LinkError("Проверьте встроенную конфигурацию ECH")
        // The JVM also accepts unpadded input. Xray requires padded Base64.
        ech = Base64.getEncoder().encodeToString(bytes)
    }
    if (alpn.distinct() != alpn || alpn.any { it !in setOf("h2", "http/1.1") } ||
        security == "reality" && alpn.isNotEmpty() ||
        path.isNotEmpty() && (security != "reality" || !path.matches(Regex("/[a-zA-Z0-9._~/-]*")) ||
            path.startsWith("//")))
        throw LinkError("В ссылке есть неподдерживаемые параметры TLS")
    val flow = q["flow"].orEmpty()
    if (flow !in setOf("", "xtls-rprx-vision", "xtls-rprx-vision-udp443")) throw LinkError("Поддерживается стандартный VLESS или Vision")
    val sni = domain(q["sni"].orEmpty().ifEmpty { host })
        ?: throw LinkError("Укажите имя сервера в параметре sni")
    val fingerprint = q["fp"]?.takeIf { it.isNotEmpty() } ?: if (security == "reality") "chrome" else null
    if (fingerprint != null && fingerprint !in setOf("chrome", "firefox", "safari", "ios", "android", "edge", "random", "randomized"))
        throw LinkError("Этот отпечаток TLS не поддерживается")
    val pbk = q["pbk"]?.trimEnd('=')?.replace('+', '-')?.replace('/', '_')
    val verifyKey = q["pqv"].orEmpty().trimEnd('=')
    val support = q["support-x25519mlkem768"]
    val sid = q["sid"].orEmpty()
    if (security == "reality") {
        require(support == null || support in setOf("true", "false"))
        if (verifyKey.isNotEmpty()) require(Base64.getUrlDecoder().decode(verifyKey).size == 1952)
        if (pbk == null || pbk.length != 43 || runCatching { Base64.getUrlDecoder().decode(pbk).size }.getOrNull() != 32 ||
            !sid.matches(Regex("(?:[a-fA-F0-9]{2}){0,8}"))) throw LinkError("Проверьте ключ и короткий ID REALITY")
    } else {
        require(pbk.isNullOrBlank() && sid.isEmpty() && verifyKey.isEmpty() && support == null)
    }
    val name = runCatching { decode(link.substringAfter('#', "")) }.getOrNull()?.replace(Regex("[\\p{Cc}\\p{Cf}]"), "")?.trim()
        ?.takeIf { it.isNotBlank() && !it.contains("://") }?.take(48) ?: host
    return Server(link, name, security.uppercase(), host, uri.port, uuid, sni, flow,
        fingerprint, alpn, pbk.takeIf { security == "reality" }, sid, path, ech, verifyKey, transport)
}
