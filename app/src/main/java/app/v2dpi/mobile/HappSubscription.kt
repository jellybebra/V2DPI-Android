package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder

// A Happ subscription contains complete Xray profiles. Only export individual
// VLESS connections to the existing parser. Do not execute provider routing,
// DNS, listener, logging or update instructions.
internal fun happServers(content: String): Sequence<Server?> {
    val root = try {
        checkJsonSize(content)
        val reader = JSONTokener(content)
        val value = reader.nextValue()
        require(reader.nextClean() == '\u0000')
        if (value is JSONObject) JSONArray().put(value) else value as JSONArray
    } catch (_: Exception) {
        throw LinkError("Не удалось прочитать JSON подписки")
    }
    return sequence {
        for (i in 0 until root.length()) {
            val profile = root.optJSONObject(i)
            val outbounds = profile?.optJSONArray("outbounds")
            if (profile == null || outbounds == null) {
                yield(null)
                continue
            }
            var found = false
            for (j in 0 until outbounds.length()) {
                val out = outbounds.optJSONObject(j) ?: continue
                if (out.optString("protocol") != "vless") continue
                found = true
                val server = try { fromHapp(profile, out) } catch (_: Exception) { null }
                yield(server)
            }
            if (!found) yield(null)
        }
    }
}

// Android's JSONTokener is recursive. Bound its stack and the number of
// allocated elements before parsing an untrusted, size-limited response.
private fun checkJsonSize(content: String) {
    var depth = 0
    var tokens = 0
    var quoted = false
    var escaped = false
    for (c in content) {
        require(c != '\u0000')
        if (escaped) { escaped = false; continue }
        if (c == '"') { quoted = !quoted; continue }
        if (quoted) { escaped = c == '\\'; continue }
        when (c) {
            '{', '[' -> { depth++; tokens++ }
            '}', ']' -> depth--
            ',', ':' -> tokens++
            // Do not accept comments or single-quoted strings interpreted
            // differently by the platform and JVM implementations.
            '/', '#', '\'', ';' -> throw IllegalArgumentException()
        }
        require(depth in 0..48 && tokens <= 250_000)
    }
    require(!quoted && depth == 0)
}

private fun JSONObject.field(key: String) = if (isNull(key)) "" else get(key) as String
private fun encodePart(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun JSONArray.singleObject(): JSONObject {
    require(length() == 1)
    return getJSONObject(0)
}

private fun fromHapp(profile: JSONObject, out: JSONObject): Server {
    val settings = out.getJSONObject("settings")
    // Both Xray notations describe one server and one user per outbound.
    // Never choose an arbitrary user in an ambiguous provider profile.
    val compact = !settings.has("vnext")
    val peer = if (compact) settings else settings.getJSONArray("vnext").singleObject()
    val user = if (compact) settings else peer.getJSONArray("users").singleObject()
    val address = peer.field("address")
    require(address.length in 1..253 && address.matches(Regex("[A-Za-z0-9.-]+")))
    val port = peer.get("port").toString().toInt()
    val id = user.field("id")
    require(id.length == 36 && id.matches(Regex("[0-9a-fA-F-]+")))
    val stream = out.getJSONObject("streamSettings")
    require(out.isNull("proxySettings"))
    require(stream.isNull("sockopt") || stream.getJSONObject("sockopt").isNull("dialerProxy"))
    val security = stream.field("security")
    require(security == "reality" || security == "tls")
    val tlsKey = if (security == "reality") "realitySettings" else "tlsSettings"
    val tls = if (stream.isNull(tlsKey)) JSONObject() else stream.getJSONObject(tlsKey)
    require(listOf("allowInsecure", "insecure", "skipCertVerify", "disableSystemRoot").all {
        tls.isNull(it) || tls.opt(it) == false
    })
    require(listOf("certificates", "pinnedPeerCertificateChainSha256", "pinnedPeerCertificatePublicKeySha256",
        "pinnedPeerCertSha256", "verifyPeerCertInNames", "verifyPeerCertByName",
        "verifyPeerCertByIP").all { tls.isNull(it) })

    val q = linkedMapOf(
        "type" to stream.field("network").ifEmpty { "tcp" },
        "security" to security, "encryption" to user.field("encryption"), "flow" to user.field("flow"),
        "sni" to tls.field("serverName"), "fp" to tls.field("fingerprint")
    )
    if (security == "reality") {
        q["pbk"] = tls.field("publicKey").ifEmpty { tls.field("password") }
        q["sid"] = tls.field("shortId")
        q["spx"] = tls.field("spiderX")
        q["pqv"] = tls.field("mldsa65Verify")
    } else {
        if (!tls.isNull("alpn")) {
            val alpn = tls.getJSONArray("alpn")
            q["alpn"] = (0 until alpn.length()).joinToString(",") { alpn.get(it) as String }
        }
        q["ech"] = tls.field("echConfigList")
    }
    when (q["type"]) {
        "tcp", "raw" -> for (name in listOf("tcpSettings", "rawSettings")) {
            if (stream.isNull(name)) continue
            val tcp = stream.getJSONObject(name)
            require(tcp.isNull("header") || tcp.getJSONObject("header").field("type") == "none")
        }
        "grpc" -> {
            val grpc = stream.getJSONObject("grpcSettings")
            q["serviceName"] = grpc.field("serviceName")
            q["authority"] = grpc.field("authority")
            require(grpc.isNull("multiMode") || grpc.opt("multiMode") is Boolean)
            q["mode"] = if (grpc.opt("multiMode") == true) "multi" else "gun"
        }
        "xhttp", "splithttp" -> {
            val x = stream.optJSONObject("xhttpSettings") ?: stream.getJSONObject("splithttpSettings")
            require(x.isNull("extra") && x.isNull("headers") && x.isNull("downloadSettings"))
            for (key in listOf("path", "host", "mode")) q[key] = x.field(key)
        }
        else -> throw IllegalArgumentException()
    }
    val query = q.filterValues { it.isNotEmpty() }.entries.joinToString("&") { (key, value) ->
        require(value.length <= 8192)
        key + "=" + encodePart(value)
    }
    val label = (profile.opt("remarks") as? String).orEmpty().take(128)
    return parseServer("vless://$id@$address:$port?$query#" + encodePart(label))
}
