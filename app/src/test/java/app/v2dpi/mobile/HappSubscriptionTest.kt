package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class HappSubscriptionTest {
    private val source = Subscription.parse("https://example.org/happ/private")
    private val id = "11111111-1111-4111-8111-111111111111"
    private val key = "A".repeat(43)
    private fun profile(n: Int = 1) = JSONObject("""
      {"remarks":"🇩🇪 Узел $n + #1","log":{"loglevel":"debug"},
       "routing":{"domainStrategy":"UseIP"},"dns":{"servers":["example.org"]},
       "inbounds":[{"protocol":"socks","listen":"127.0.0.1"}],
       "outbounds":[{"protocol":"freedom","tag":"direct"},
         {"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"192.0.2.$n","port":443,
            "users":[{"id":"$id","encryption":"none","flow":"xtls-rprx-vision"}]}]},
          "streamSettings":{"network":"tcp","security":"reality","realitySettings":{
            "serverName":"front.example.org","fingerprint":"firefox",
            "publicKey":"$key","shortId":"1234","spiderX":"/"}}},
         {"protocol":"blackhole"},{"protocol":"dns"}]}
    """)
    private fun proxy(p: JSONObject) = p.getJSONArray("outbounds").getJSONObject(1)
    private fun parse(value: Any) = readSubscription(source, value.toString().toByteArray(), 77)

    @Test fun multiProfileHappRoundTripAndRefresh() {
        val content = JSONArray().put(profile()).put(profile(2)).put(profile().put("remarks", "Duplicate"))
        val plain = parse(content)
        val alternate = parse(Base64.getEncoder().encodeToString(content.toString().toByteArray()))
        assertEquals(plain.nodes.map { it.link }, alternate.nodes.map { it.link })
        assertEquals(0, plain.skipped)
        assertEquals(listOf("🇩🇪 Узел 1 + #1", "🇩🇪 Узел 2 + #1"), plain.nodes.map { it.name })
        val expected = parseServer("vless://$id@192.0.2.1:443?security=reality&pbk=$key&sid=1234" +
            "&fp=firefox&sni=front.example.org&spx=%2F&flow=xtls-rprx-vision")
        assertEquals(expected.id, plain.nodes.first().id)
        val initial = ServerLibrary().update(plain).choose(plain.nodes[1].id)
        val saved = initial.json().toString()
        for (key in listOf("routing", "domainStrategy", "inbounds", "loglevel", "outbounds"))
            assertFalse(saved.contains(key))
        val next = ServerLibrary.decode(JSONObject(saved)).update(parse(JSONArray().put(profile(3)).put(profile(2))))
        assertEquals(initial.selected, next.selected)
        assertEquals(1, next.groups.size)
        assertEquals(source, next.groups.single().source)
        assertFalse(next.toString().contains("private"))
        assertFalse(next.toString().contains(id))
    }

    @Test fun compactXrayAndOtherSupportedTransports() {
        val p = profile()
        val out = proxy(p)
        out.put("settings", JSONObject().put("address", "node.example.org").put("port", 8443).put("id", id))
        out.put("streamSettings", JSONObject("""{"network":"grpc","security":"tls",
            "tlsSettings":{"alpn":["h2"]},"grpcSettings":{"serviceName":"a+b?x=1","multiMode":true}}"""))
        val a = parse(p).nodes.single()
        assertEquals("gRPC", a.transportName)
        assertEquals("a+b?x=1", a.outbound().getJSONObject("link_transport").getString("service"))
        out.put("streamSettings", JSONObject("""{"network":"xhttp","security":"tls",
            "xhttpSettings":{"path":"/abc?foo=1&bar=2","mode":"auto"}}"""))
        val b = parse(p).nodes.single()
        assertEquals("/abc?foo=1&bar=2", b.outbound().getJSONObject("link_transport").getString("path"))
    }

    @Test fun multipleOutboundsKeepManualAndAutomaticSelectionOnRefresh() {
        val first = profile()
        first.getJSONArray("outbounds").put(proxy(profile(2)))
        val initial = ServerLibrary().update(parse(first))
        val ids = initial.nodes.map { it.id }
        assertEquals(2, ids.size)
        val ordered = initial.copy(automatic = true, priority = ids.reversed())
        val next = ordered.update(parse(JSONArray().put(profile(2)).put(profile()).put(profile(3))))
        assertTrue(next.automatic)
        assertEquals(ids.reversed(), next.order.map { it.id })
        assertEquals(initial.selected, next.selected)
        assertEquals(3, next.nodes.size)
    }

    @Test fun ambiguousAccountsAndCustomVerificationAreSkipped() {
        val ambiguous = profile()
        val users = proxy(ambiguous).getJSONObject("settings").getJSONArray("vnext")
            .getJSONObject(0).getJSONArray("users")
        users.put(users.getJSONObject(0))
        val pin = profile()
        proxy(pin).getJSONObject("streamSettings").getJSONObject("realitySettings")
            .put("pinnedPeerCertificateChainSha256", JSONArray().put("custom"))
        val next = parse(JSONArray().put(ambiguous).put(pin).put(profile(3)))
        assertEquals(2, next.skipped)
        assertEquals("🇩🇪 Узел 3 + #1", next.nodes.single().name)
        assertThrows(LinkError::class.java) { parse(profile().toString() + '\u0000' + "ignored") }
    }

    @Test fun unsupportedProfilesDoNotChangeVerificationOrBecomeServerInstructions() {
        val invalid = profile()
        proxy(invalid).getJSONObject("streamSettings").getJSONObject("realitySettings").put("allowInsecure", true)
        val chain = profile()
        proxy(chain).put("proxySettings", JSONObject().put("tag", "direct"))
        val injection = profile()
        proxy(injection).getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .put("address", "node.example.org:443?security=tls#")
        val bad = profile()
        proxy(bad).getJSONObject("streamSettings").put("security", "none")
        val group = parse(JSONArray().put(invalid).put(chain).put(injection).put(bad).put(profile(4)))
        assertEquals(4, group.skipped)
        assertEquals("🇩🇪 Узел 4 + #1", group.nodes.single().name)
        val hidden = JSONObject().put("remarks", "vless://$id@node.example.org:443?security=tls")
        for (input in listOf(invalid, bad, chain, injection, hidden, "[]", "[", "[".repeat(5000),
            "{}", """{"log":"private"} trailing""", "[null,1,2]")) {
            val error = assertThrows(LinkError::class.java) { parse(input) }
            assertFalse(error.message.orEmpty().contains("private"))
            assertFalse(error.message.orEmpty().contains(id))
        }
    }
}
