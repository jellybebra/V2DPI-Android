package app.v2dpi.mobile

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64

class ProfileTest {
    private val catalog = Catalog(File("src/main/assets/domains.json").readText())
    private val id = "13ee6fb2-17b6-49fe-89a8-07a5f088002f"
    private val base = "vless://$id@vpn.example.org:443?security="
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val reality = base + "reality&flow=xtls-rprx-vision&sni=front.example.org&fp=chrome&pbk=$key&sid=aabbccdd#Test%20VPN"

    @Test fun noServerNeeded() {
        val p = Profile()
        val config = JSONObject(networkOptions(p, catalog))
        assertEquals(2, config.getJSONArray("outbounds").length())
        assertFalse(config.toString().contains("vless"))
        assertTrue(config.getJSONObject("log").getBoolean("disabled"))
        assertEquals("direct", config.getJSONObject("route").getString("final"))
        assertEquals(Route.DPI, p.route(catalog.byId.getValue("youtube")))
        assertEquals(Route.DIRECT, p.route(catalog.byId.getValue("steam")))
        assertEquals("doh", config.getJSONObject("dns").getString("final"))
        assertFalse(config.toString().contains("override_address"))
    }

    @Test fun normalizesInternationalDomains() {
        assertEquals("xn--e1afmkfd.xn--p1ai", domain(" Пример.РФ. "))
        assertEquals("example.com", domain("EXAMPLE.COM"))
        for (invalid in listOf("localhost", "*.example.com", ".x.com", "https://x.com", "x.com/path",
            "x.com:443", "127.0.0.1", "x..com", "foo..", "-a.x", "127.0.0.1.", "x.com?b", "foo bar.example"))
            assertNull(invalid, domain(invalid))
    }

    @Test fun realityAndTlsLinks() {
        val server = parseServer(reality)
        assertEquals("Test VPN", server.name)
        assertEquals("REALITY", server.security)
        assertFalse(server.toString().contains(id))
        val out = server.outbound()
        assertEquals("vpn.example.org", out.getString("server"))
        assertEquals(443, out.getInt("server_port"))
        assertEquals(id, out.getString("uuid"))
        val tls = out.getJSONObject("tls")
        assertFalse(tls.optBoolean("insecure"))
        assertEquals(key, tls.getJSONObject("reality").getString("public_key"))
        assertTrue(tls.getJSONObject("utls").getBoolean("enabled"))
        val ordinary = parseServer(base + "tls&type=tcp").outbound().getJSONObject("tls")
        assertEquals("vpn.example.org", ordinary.getString("server_name"))
        assertFalse(ordinary.has("reality"))
        val alpn = parseServer(base + "tls&alpn=http%2F1.1%2Ch2").outbound()
            .getJSONObject("tls").getJSONArray("alpn")
        assertEquals("http/1.1", alpn.getString(0))
        assertEquals("h2", alpn.getString(1))
        assertEquals("REALITY", parseServer(reality.replace("#", "&spx=%2F#")).security)
    }

    @Test fun noInsecureFallbackOrSecretInErrors() {
        val wrong = listOf("http://x", base + "none", base + "tls&allowInsecure=1",
            base + "tls&insecure=true", base + "tls&type=grpc", base + "tls&flow=wrong",
            base + "tls&security=none", base + "reality", base + "tls&encryption=abc",
            base + "tls&pbk=abc", base + "tls&fp=broken", reality.replace(key, "short"),
            reality.replace("aabbccdd", "xyz"), base.replace(id, "bad") + "tls",
            base.replace("443", "65536") + "tls", base + "tls&pinsha256=abc",
            base + "tls&verify=false", base + "tls&alpn=h3", base + "tls&alpn=h2,h2",
            base + "tls&ech=unsupported", reality.replace("#", "&alpn=h2#"))
        for (invalid in wrong) {
            val result = runCatching { parseServer(invalid) }
            val error = result.exceptionOrNull()
            assertTrue(error is LinkError)
            assertFalse(error.toString().contains(id))
            assertNull(error?.cause)
        }
    }

    @Test fun profileIsolationAndRemoval() {
        val split = Profile(server = parseServer(reality), preset = Preset.CUSTOM,
            routes = mapOf("youtube" to Route.VLESS, "twitter" to Route.DIRECT),
            custom = mapOf("example.net" to Route.VLESS, "a.example.net" to Route.DPI),
            excluded = setOf("app.example"), resolver = Resolver.GOOGLE, theme = Appearance.DARK)
        val p = Profile.decode(split.encode())
        assertEquals(split.encode(), p.encode())
        assertEquals("Test VPN", p.server!!.name)
        val builtin = p.copy(preset = Preset.BUILTIN)
        assertFalse(builtin.usesServer())
        assertEquals(networkOptions(Profile(resolver = Resolver.GOOGLE), catalog), networkOptions(builtin, catalog))
        assertEquals(Route.DPI, builtin.route(catalog.byId.getValue("youtube")))
        val clean = p.clearServer()
        assertNull(clean.server)
        assertEquals(mapOf("twitter" to Route.DIRECT), clean.routes)
        assertEquals(mapOf("a.example.net" to Route.DPI), clean.custom)
        assertFalse(clean.usesServer())
        assertFalse(clean.encode().contains(id))
        assertEquals(Preset.BUILTIN, p.copy(preset = Preset.FULL).clearServer().preset)
        assertTrue(runCatching { networkOptions(Profile(preset = Preset.FULL), catalog) }.isFailure)
    }

    @Test fun orderingAndTransportScope() {
        val p = Profile(preset = Preset.CUSTOM, server = parseServer(reality),
            routes = mapOf("telegram" to Route.VLESS, "youtube" to Route.VLESS),
            custom = mapOf("videos.example.com" to Route.DPI, "test.videos.example.com" to Route.DIRECT))
        val config = JSONObject(networkOptions(p, catalog))
        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertEquals("hijack-dns", rules.getJSONObject(0).getString("action"))
        assertTrue(rules.getJSONObject(1).getBoolean("ip_is_private"))
        assertTrue(rules.toString().indexOf("test.videos.example.com") < rules.toString().indexOf("\"videos.example.com\""))
        assertTrue(rules.toString().contains("149.154.160.0"))
        var youtube = false
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            if (rule.optString("action") == "reject") {
                assertEquals(443, rule.getInt("port"))
                assertEquals("udp", rule.getString("network"))
                assertTrue(rule.has("domain_suffix"))
            }
            if (rule.toString().contains("youtube.com")) {
                assertEquals("vless", rule.optString("outbound"))
                youtube = true
            }
        }
        assertTrue(youtube)
        val full = JSONObject(networkOptions(p.copy(preset = Preset.FULL), catalog))
        assertEquals("vless", full.getJSONObject("route").getString("final"))
        assertEquals("private-doh", full.getJSONObject("dns").getString("final"))
        assertEquals("doh", full.getJSONObject("route").getString("default_domain_resolver"))
    }

    @Test fun resettingSavedOverridesIsIndependentOfActivePreset() {
        val profile = Profile(routes = mapOf("youtube" to Route.DIRECT))
        assertTrue(profile.hasRules())
        assertFalse(Profile(preset = Preset.FULL, server = parseServer(reality)).hasRules())
    }

    @Test fun mobileHostExceptionCannotBypassVlessOrManualRoute() {
        val host = "m.soundcloud.com"
        fun rules(p: Profile) = JSONObject(networkOptions(p, catalog)).getJSONObject("route").getJSONArray("rules")
        val builtin = rules(Profile())
        val direct = (0 until builtin.length()).map(builtin::getJSONObject).first { it.toString().contains(host) }
        assertEquals("direct", direct.getString("outbound"))
        assertEquals(host, direct.getJSONArray("domain").getString(0))
        val proxied = Profile(server = parseServer(reality), preset = Preset.CUSTOM,
            routes = mapOf("soundcloud" to Route.VLESS))
        assertFalse(rules(proxied).toString().contains(host))
        assertFalse(rules(proxied.copy(preset = Preset.FULL)).toString().contains(host))
        val custom = rules(proxied.copy(routes = emptyMap(), custom = mapOf(host to Route.VLESS)))
        val first = (0 until custom.length()).map(custom::getJSONObject).first { it.toString().contains(host) }
        assertEquals("vless", first.getString("outbound"))
    }

    @Test fun connectionResultDoesNotConfuseHeadersWithPlayback() {
        assertTrue(Result("HTTP", 100, 200, 32000).ok)
        assertFalse(Result("HTTP", 100, 200, 20480, true).ok)
        assertFalse(Result("HTTP", 100, 403, 32000).ok)
        assertFalse(Result("HTTP", 100, 302, 700).ok)
        assertFalse(Result("HTTP", 100, 200, 0).ok)
        assertFalse(Result("TLS", 4200).ok)
    }

    @Test fun writeEngineFixtures() {
        val dir = File("build/engine-fixtures").apply { mkdirs() }
        val server = parseServer(reality)
        val cases = listOf(Profile(),
            Profile(preset = Preset.FULL, server = server),
            Profile(preset = Preset.FULL, server = parseServer(base + "tls&type=tcp&alpn=h2,http%2F1.1")),
            Profile(preset = Preset.CUSTOM, routes = mapOf("telegram" to Route.VLESS, "discord" to Route.VLESS), server = server),
            Profile(preset = Preset.CUSTOM, custom = (1..100).associate { "host$it.example.com" to Route.DPI }))
        for ((i, profile) in cases.withIndex()) File(dir, "$i.json").writeText(networkOptions(profile, catalog))
    }
}
