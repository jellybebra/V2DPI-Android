package app.v2dpi.mobile

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64

class ProfileTest {
    private val catalog = Catalog.bundled
    private val id = "13ee6fb2-17b6-49fe-89a8-07a5f088002f"
    private val base = "vless://$id@vpn.example.org:443?security="
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val ech = Base64.getEncoder().encodeToString(byteArrayOf(0, 6, -2, 13, 0, 2, 1, 2))
    private val reality = base + "reality&flow=xtls-rprx-vision&sni=front.example.org&fp=chrome&pbk=$key&sid=aabbccdd#Test%20VPN"

    @Test fun noServerNeeded() {
        val p = Profile()
        val config = JSONObject(networkOptions(p, catalog))
        val outbounds = config.getJSONArray("outbounds")
        assertEquals(listOf("direct", "dpi", "telegram-ws"),
            (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") })
        assertFalse(config.toString().contains("vless"))
        assertTrue(config.getJSONObject("log").getBoolean("disabled"))
        assertEquals("direct", config.getJSONObject("route").getString("final"))
        assertEquals(Route.DPI, p.route(catalog.byId.getValue("youtube")))
        assertEquals(Route.DPI, p.route(catalog.byId.getValue("steam")))
        assertEquals("doh", config.getJSONObject("dns").getString("final"))
        assertFalse(config.getJSONObject("dns").toString().contains("override_address"))
        assertFalse(outbounds.toString().contains("override_address"))
    }

    @Test fun onlyTheStorefrontUsesSteamPacing() {
        val store = "store.steampowered.com"
        val p = Profile(preset = Preset.CUSTOM, library = ServerLibrary(parseServer(reality)))
        fun rules(profile: Profile) = JSONObject(networkOptions(profile, catalog)).getJSONObject("route")
            .getJSONArray("rules").let { rs -> (0 until rs.length()).map(rs::getJSONObject) }
        val defaults = rules(p)
        assertTrue(defaults.any { it.optString("outbound") == "dpi" && it.optJSONArray("domain")?.optString(0) == store })
        assertFalse(defaults.any { it.toString().contains("steamcontent.com") })
        for (route in listOf(Route.VLESS, Route.DIRECT)) {
            val changed = rules(p.copy(routes = mapOf("steam" to route)))
            assertFalse(changed.any { it.toString().contains(store) })
            assertEquals(route == Route.VLESS, changed.any {
                it.optString("outbound") == "vless" && it.toString().contains("steamcontent.com") })
        }
        val manual = rules(p.copy(custom = mapOf(store to Route.DIRECT)))
        assertEquals("direct", manual.first { it.toString().contains(store) }.getString("outbound"))
    }

    @Test fun onlyLinkedInWwwCanUseTheFirstPartyAlternate() {
        fun rules(p: Profile): List<JSONObject> {
            val a = JSONObject(networkOptions(p, catalog)).getJSONObject("route").getJSONArray("rules")
            return (0 until a.length()).map(a::getJSONObject)
        }
        val host = "www.linkedin.com"
        for (resolver in Resolver.entries) {
            val p = Profile(resolver = resolver)
            val rule = rules(p).single { it.has("override_address") }
            assertEquals("linkedin.com", rule.getString("override_address"))
            assertEquals("and", rule.getString("mode"))
            assertEquals("logical", rule.getString("type"))
            assertEquals("route", rule.getString("action"))
            assertEquals("dpi", rule.getString("outbound"))
            val checks = rule.getJSONArray("rules")
            assertEquals(2, checks.length())
            val target = checks.getJSONObject(0)
            assertEquals(1, target.getJSONArray("domain").length())
            assertEquals(host, target.getJSONArray("domain").getString(0))
            assertEquals("tls", target.getString("protocol"))
            assertEquals("tcp", target.getString("network"))
            assertEquals(443, target.getInt("port"))
            val ips = checks.getJSONObject(1).getJSONArray("ip_cidr")
            assertEquals(setOf("104.18.41.41/32", "172.64.146.215/32"), (0 until ips.length()).map(ips::getString).toSet())
            val dns = JSONObject(networkOptions(p, catalog)).getJSONObject("dns")
            assertFalse(dns.toString().contains(host))
        }
        val custom = providerFixture().copy(preset = Preset.CUSTOM, library = ServerLibrary(parseServer(reality)))
        for (route in Route.entries) {
            val expected = when (route) {
                Route.DIRECT -> "direct"
                Route.VLESS -> "vless"
                Route.WARP -> "warp"
                Route.PROTON -> "proton"
                Route.DPI -> "dpi"
            }
            for (name in listOf(host, "linkedin.com")) {
                val list = rules(custom.copy(custom = mapOf(name to route)))
                val index = list.indexOfFirst { it.has("domain_suffix") && it.toString().contains(name) &&
                    it.optString("action") == "route" }
                assertTrue(index >= 0)
                assertEquals(expected, list[index].getString("outbound"))
                val alternate = list.indexOfFirst { it.has("override_address") }
                assertTrue(alternate == -1 || index < alternate)
            }
            if (route != Route.DPI) {
                val p = custom.copy(routes = mapOf("linkedin" to route))
                assertFalse(rules(p).any { it.has("override_address") })
            }
        }
        assertFalse(rules(custom.copy(preset = Preset.FULL)).any { it.has("override_address") })
    }

    @Test fun telegramAppRouteAndSharedHostsHonorUserSettings() {
        val defaults = Profile()
        assertEquals(Route.DPI, defaults.route(catalog.byId.getValue("telegram")))
        assertEquals(Route.DPI, defaults.route(catalog.byId.getValue("instagram")))
        assertTrue("static.rutracker.cc" in catalog.byId.getValue("rutracker").domains)
        fun rules(p: Profile): List<JSONObject> {
            val a = JSONObject(networkOptions(p, catalog)).getJSONObject("route").getJSONArray("rules")
            return (0 until a.length()).map(a::getJSONObject)
        }
        val app = rules(defaults).single { it.has("ip_cidr") }
        assertEquals("telegram-ws", app.getString("outbound"))
        assertEquals("tcp", app.getString("network"))
        assertEquals("[80,443,5222]", app.getJSONArray("port").toString())
        assertTrue(app.toString().contains("149.154.160.0"))
        // Telegram for Android also ships a DC2 bootstrap IP outside the published CIDRs.
        val ranges = app.getJSONArray("ip_cidr")
        assertTrue((0 until ranges.length()).any { ranges.getString(it) == "95.161.76.100/32" })
        val withServer = rules(defaults.copy(library = ServerLibrary(parseServer(reality))))
        assertEquals("telegram-ws", withServer.single { it.has("ip_cidr") }.getString("outbound"))
        val site = rules(defaults).first { it.toString().contains("t.me") }
        assertEquals("telegram-ws", site.getString("outbound"))
        assertEquals(443, site.getInt("port"))
        val custom = Profile(preset = Preset.CUSTOM, library = ServerLibrary(parseServer(reality)))
        val forced = custom.copy(custom = mapOf("t.me" to Route.VLESS, "static.licdn.com" to Route.DIRECT))
        assertEquals("vless", rules(forced).first { it.toString().contains("t.me") }.getString("outbound"))
        assertEquals("direct", rules(forced).first { it.toString().contains("static.licdn.com") }.getString("outbound"))
        for (route in listOf(Route.VLESS, Route.DIRECT)) {
            val p = custom.copy(routes = mapOf("telegram" to route, "linkedin" to route, "discord" to route))
            val raw = networkOptions(p, catalog)
            assertFalse(raw.contains("telegram-ws"))
            assertFalse(raw.contains("cdn.localizeapi.com"))
            assertFalse(raw.contains("static.licdn.com"))
            assertFalse(raw.contains("www.linkedin.com"))
            assertFalse(raw.contains("ordered-https"))
            if (route == Route.VLESS)
                assertEquals("vless", rules(p).single { it.has("ip_cidr") }.getString("outbound"))
            else assertFalse(rules(p).any { it.has("ip_cidr") })
        }
    }

    @Test fun automaticDnsUsesOnlySelectedResolversAndRespectsPrivateRules() {
        fun dns(p: Profile) = JSONObject(networkOptions(p, catalog)).getJSONObject("dns")
        val auto = Profile()
        assertEquals(Resolver.AUTO, auto.resolver)
        assertEquals(auto, Profile.decode(auto.encode()))
        val normal = dns(auto)
        assertEquals("doh", normal.getString("final"))
        assertTrue(normal.toString().contains("cloudflare-dns.com"))
        assertTrue(normal.toString().contains("dns.google"))
        val entries = normal.getJSONArray("rules")
        val tags = mutableSetOf<String>()
        for (i in 0 until entries.length()) {
            val rule = entries.getJSONObject(i)
            when (rule.getString("action")) {
                "evaluate" -> {
                    assertTrue(tags.add(rule.getString("tag")))
                    assertEquals("A", rule.getString("query_type"))
                    assertFalse(rule.toString().contains("googlevideo"))
                    assertFalse(rule.toString().contains("youtube"))
                }
                "respond" -> assertTrue(tags.remove(rule.getString("match_response")))
            }
        }
        assertTrue(tags.isEmpty())
        val cf = auto.copy(resolver = Resolver.CLOUDFLARE)
        val google = auto.copy(resolver = Resolver.GOOGLE)
        assertEquals(cf, Profile.decode(cf.encode()))
        assertEquals(google, Profile.decode(google.encode()))
        assertFalse(dns(cf).toString().contains("dns.google"))
        assertFalse(dns(cf).toString().contains("client_subnet"))
        assertFalse(dns(google).toString().contains("cloudflare-dns.com"))
        val server = parseServer(reality)
        val full = dns(Profile(library = ServerLibrary(server), preset = Preset.FULL))
        assertFalse(full.toString().contains("evaluate"))
        assertFalse(full.toString().contains("discord-doh"))
        assertEquals("private-doh", full.getString("final"))
        val manual = Profile(preset = Preset.CUSTOM, library = ServerLibrary(server),
            custom = mapOf("abs.twimg.com" to Route.VLESS, "instagram.com" to Route.DIRECT))
        val all = dns(manual).getJSONArray("rules")
        for ((host, upstream) in listOf("abs.twimg.com" to "private-doh", "instagram.com" to "doh")) {
            val first = (0 until all.length()).map(all::getJSONObject).first { it.toString().contains(host) }
            assertEquals(upstream, first.getString("server"))
            assertEquals("route", first.getString("action"))
        }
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

    @Test fun desktopVisionAndEmbeddedEch() {
        val link = reality.replace("xtls-rprx-vision", "xtls-rprx-vision-udp443")
            .replace("#", "&type=raw&spx=%2Fpath-a%2Fmore#")
        val server = parseServer(link)
        val out = server.outbound()
        assertEquals("xtls-rprx-vision-udp443", out.getString("flow"))
        assertEquals("/path-a/more", out.getString("spider_x"))
        assertFalse(out.getJSONObject("tls").optBoolean("insecure"))
        assertEquals(link, Profile.decode(Profile(library = ServerLibrary(server)).encode()).server!!.link)
        assertTrue(ech.contains('+'))
        for (encoded in listOf(ech, ech.replace("+", "%2B"), ech.trimEnd('='))) {
            val tls = parseServer(base + "tls&ech=" + encoded + "&fp=firefox").outbound()
            assertEquals(ech, tls.getString("ech_config_list"))
            assertFalse(tls.getJSONObject("tls").optBoolean("insecure"))
        }
        for (bad in listOf(base + "tls&spx=%2Ftest", base + "tls&ech=https%3A%2F%2Fexample.org",
            reality.replace("#", "&ech=$ech#"), reality.replace("#", "&spx=%2F%2Fother#"),
            reality.replace("#", "&spx=bad#"), reality.replace("#", "&spx=%2Fa%3Ftest#"))) {
            assertTrue(runCatching { parseServer(bad) }.exceptionOrNull() is LinkError)
        }
    }

    @Test fun noInsecureFallbackOrSecretInErrors() {
        val wrong = listOf("http://x", base + "none", base + "tls&allowInsecure=1",
            base + "tls&insecure=true", base + "tls&type=grpc&mode=wrong", base + "tls&flow=wrong",
            base + "tls&security=none", base + "reality", base + "tls&encryption=abc",
            base + "tls&pbk=abc", base + "tls&fp=broken", reality.replace(key, "short"),
            reality.replace("aabbccdd", "xyz"), base.replace(id, "bad") + "tls",
            base.replace("443", "65536") + "tls", base + "tls&pinsha256=abc",
            base + "tls&verify=false", base + "tls&alpn=h3", base + "tls&alpn=h2,h2",
            base + "tls&ech=unsupported", base + "tls&ech=AAQ+DQAA", reality.replace("#", "&alpn=h2#"))
        for (invalid in wrong) {
            val result = runCatching { parseServer(invalid) }
            val error = result.exceptionOrNull()
            assertTrue(error is LinkError)
            assertFalse(error.toString().contains(id))
            assertNull(error?.cause)
        }
    }

    @Test fun desktopForeignExitsAreIsolatedFromSharedGoogleAndLocalServices() {
        val noServer = Profile()
        val withServer = noServer.copy(library = ServerLibrary(parseServer(reality)))
        val privateSites = setOf("openai", "claude", "gemini", "notion", "grok", "patreon", "medium")
        assertFalse(noServer.usesServer())
        assertTrue(withServer.usesServer())
        assertEquals(20, catalog.services.size)
        assertEquals(privateSites, catalog.services.filter { it.default == Route.VLESS }.map { it.id }.toSet())
        for (id in listOf("youtube", "telegram", "twitter", "discord", "instagram", "facebook", "rutracker",
            "vercel", "linkedin", "soundcloud")) {
            for (p in listOf(noServer, withServer))
                assertEquals(Route.DPI, p.route(catalog.byId.getValue(id)))
        }

        val suffix = setOf("openai.com", "chatgpt.com", "chatgpt.site", "oaistatic.com", "oaiusercontent.com",
            "cdn.openaimerge.com", "claude.ai", "anthropic.com", "grok.com", "grokusercontent.com", "x.ai",
            "notion.com", "notion.so", "notion.site", "notionusercontent.com", "notion-static.com",
            "patreon.com", "patreonusercontent.com", "medium.com", "mediumcdn.com")
        val exact = setOf("daily-cloudcode-pa.googleapis.com", "cloudcode-pa.googleapis.com", "aicode.googleapis.com",
            "generativelanguage.googleapis.com", "gemini.google.com", "geminiweb-pa.clients.google.com",
            "geminiweb-pa.clients6.google.com", "gemini.gstatic.com", "ai.studio", "aistudio.google.com",
            "waa-pa.clients6.google.com", "alkalimakersuite-pa.clients6.google.com",
            "webchannel-alkalimakersuite-pa.clients6.google.com", "alkalimakersuiteapplets.pa.clients6.google.com")
        for (p in listOf(noServer, withServer)) {
            val config = JSONObject(networkOptions(p, catalog))
            assertEquals("direct", config.getJSONObject("route").getString("final"))
            assertTrue(config.toString().contains("telegram-ws"))
            if (p.server == null) {
                assertFalse(config.toString().contains("private-doh"))
                assertFalse(config.toString().contains("vless"))
            } else {
                val servers = config.getJSONObject("dns").getJSONArray("servers")
                val privateDns = (0 until servers.length()).map(servers::getJSONObject)
                    .single { it.getString("tag") == "private-doh" }
                assertEquals("vless", privateDns.getString("detour"))
            }
            for (section in listOf("dns", "route")) {
                val array = config.getJSONObject(section).getJSONArray("rules")
                val all = (0 until array.length()).map(array::getJSONObject)
                val privateRules = all.filter {
                    if (p.server != null) it.optString("outbound") == "vless" || it.optString("server") == "private-doh"
                    else it.optString("rcode") == "REFUSED" ||
                        it.optString("action") == "reject" && !it.has("port")
                }
                assertEquals(2, privateRules.size)
                for ((key, expected) in listOf("domain_suffix" to suffix, "domain" to exact)) {
                    val rule = privateRules.single { it.has(key) }
                    val entries = rule.getJSONArray(key)
                    assertEquals(expected, (0 until entries.length()).map(entries::getString).toSet())
                    if (p.server == null) {
                        if (section == "dns") assertEquals("predefined", rule.getString("action"))
                        else assertTrue(rule.getBoolean("no_drop"))
                    }
                }
            }
        }
        val switched = withServer.copy(preset = Preset.CUSTOM, routes = privateSites.associateWith { Route.DIRECT })
        assertFalse(switched.usesServer())
        assertFalse(networkOptions(switched, catalog).contains("private-doh"))
        assertTrue(switched.copy(preset = Preset.BUILTIN).usesServer())
    }

    @Test fun missingServerPreservesOverridesAndRejectsCustomTraffic() {
        val profile = Profile(preset = Preset.CUSTOM,
            routes = mapOf("telegram" to Route.VLESS, "notion" to Route.DIRECT),
            custom = mapOf("chatgpt.com" to Route.DIRECT, "example.net" to Route.VLESS))
        val again = Profile.decode(profile.encode())
        assertEquals(profile, again)
        val raw = networkOptions(again, catalog)
        assertFalse(raw.contains("notion.so"))
        assertFalse(raw.contains("telegram-ws"))
        for (section in listOf("dns", "route")) {
            val a = JSONObject(raw).getJSONObject(section).getJSONArray("rules")
            val all = (0 until a.length()).map(a::getJSONObject)
            val chosen = all.first { it.toString().contains("chatgpt.com") }
            if (section == "dns") assertEquals("doh", chosen.getString("server"))
            else assertEquals("direct", chosen.getString("outbound"))
            for (key in listOf("example.net", "telegram.org")) {
                val blocked = all.first { it.toString().contains(key) }
                if (section == "dns") assertEquals("REFUSED", blocked.getString("rcode"))
                else assertEquals("reject", blocked.getString("action"))
            }
            if (section == "route")
                assertEquals("reject", all.single { it.has("ip_cidr") }.getString("action"))
        }
        assertTrue(again.copy(library = ServerLibrary(parseServer(reality))).usesServer())
    }

    @Test fun profileIsolationAndRemoval() {
        val split = Profile(library = ServerLibrary(parseServer(reality)), preset = Preset.CUSTOM,
            routes = mapOf("youtube" to Route.VLESS, "twitter" to Route.DIRECT),
            custom = mapOf("example.net" to Route.VLESS, "a.example.net" to Route.DPI),
            excluded = setOf("app.example"), resolver = Resolver.GOOGLE, theme = Appearance.DARK)
        val p = Profile.decode(split.encode())
        assertEquals(split.encode(), p.encode())
        assertEquals("Test VPN", p.server!!.name)
        val builtin = p.copy(preset = Preset.BUILTIN)
        assertTrue(builtin.usesServer())
        assertEquals(networkOptions(Profile(library = ServerLibrary(p.server), resolver = Resolver.GOOGLE), catalog), networkOptions(builtin, catalog))
        assertEquals(Route.DPI, builtin.route(catalog.byId.getValue("youtube")))
        val clean = p.clearServer()
        assertNull(clean.server)
        assertEquals(p.routes, clean.routes)
        assertEquals(p.custom, clean.custom)
        assertFalse(networkOptions(clean, catalog).contains("vless"))
        assertEquals(clean, Profile.decode(clean.encode()))
        assertFalse(clean.usesServer())
        assertFalse(clean.encode().contains(id))
        assertEquals(Preset.BUILTIN, p.copy(preset = Preset.FULL).clearServer().preset)
        assertTrue(runCatching { networkOptions(Profile(preset = Preset.FULL), catalog) }.isFailure)
    }

    @Test fun orderingAndTransportScope() {
        val p = Profile(preset = Preset.CUSTOM, library = ServerLibrary(parseServer(reality)),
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
                if (rule.has("domain")) {
                    val exact = rule.getJSONArray("domain")
                    assertEquals(1, exact.length())
                    assertEquals("store.steampowered.com", exact.getString(0))
                } else assertTrue(rule.has("domain_suffix"))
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
        assertFalse(Profile(preset = Preset.FULL, library = ServerLibrary(parseServer(reality))).hasRules())
    }

    @Test fun mobileHostExceptionCannotBypassVlessOrManualRoute() {
        val host = "m.soundcloud.com"
        fun rules(p: Profile) = JSONObject(networkOptions(p, catalog)).getJSONObject("route").getJSONArray("rules")
        val builtin = rules(Profile())
        val direct = (0 until builtin.length()).map(builtin::getJSONObject).first { it.toString().contains(host) }
        assertEquals("direct", direct.getString("outbound"))
        val names = direct.getJSONArray("domain")
        assertTrue((0 until names.length()).any { names.getString(it) == host })
        val proxied = Profile(library = ServerLibrary(parseServer(reality)), preset = Preset.CUSTOM,
            routes = mapOf("soundcloud" to Route.VLESS))
        assertFalse(rules(proxied).toString().contains(host))
        assertFalse(rules(proxied.copy(preset = Preset.FULL)).toString().contains(host))
        val custom = rules(proxied.copy(routes = emptyMap(), custom = mapOf(host to Route.VLESS)))
        val first = (0 until custom.length()).map(custom::getJSONObject).first { it.toString().contains(host) }
        assertEquals("vless", first.getString("outbound"))
    }

    @Test fun youtubeEdgeRulesOnlyApplyToTheDpiRoute() {
        fun rules(profile: Profile, section: String): List<JSONObject> {
            val list = JSONObject(networkOptions(profile, catalog)).getJSONObject(section).getJSONArray("rules")
            return (0 until list.length()).map(list::getJSONObject)
        }
        val example = "rr5---sn-u14g55-5m.googlevideo.com"
        val regional = "rr5---sn-gvnuxaxjvh-3ggz.googlevideo.com"
        assertTrue(regional in catalog.youtube.regionalTcp)
        val manual = Profile(preset = Preset.CUSTOM, library = ServerLibrary(parseServer(reality)))
        for (section in listOf("route", "dns")) {
            val plan = rules(Profile(), section)
            val numbered = plan.single { it.has("domain_regex") && it.optString("action") == "route" }
            val rule = plan.single { it.has("domain_regex") && it.optString("action") != "route" }
            assertTrue(plan.indexOf(numbered) < plan.indexOf(rule))
            val exact = plan.takeWhile { it !== numbered }.filter { candidate ->
                candidate.optJSONArray("domain")?.let { names ->
                    (0 until names.length()).any { names.getString(it) == regional }
                } == true
            }
            if (section == "route") {
                assertEquals("dpi", exact.single { it.optString("network") == "tcp" }.getString("outbound"))
                assertEquals("reject", exact.single { it.optString("network") == "udp" }.getString("action"))
                assertTrue(exact.all { it.getInt("port") == 443 })
                assertEquals("tcp", numbered.getString("network"))
                assertEquals(443, numbered.getInt("port"))
                assertEquals("dpi", numbered.getString("outbound"))
            } else {
                assertEquals("doh", exact.single().getString("server"))
                assertEquals("doh", numbered.getString("server"))
            }
            fun match(host: String, network: String = "tcp") =
                plan.firstOrNull { candidate ->
                    if (candidate.has("network") && candidate.optString("network") != network) false
                    else candidate.optJSONArray("domain")?.let { names ->
                        (0 until names.length()).any { names.getString(it) == host }
                    } == true || candidate.optJSONArray("domain_regex")?.let { names ->
                        (0 until names.length()).any { Regex(names.getString(it)).matches(host) }
                    } == true
                }
            fun excluded(host: String): Boolean {
                val first = match(host)
                return first?.optString("action") == "reject" || first?.optString("rcode") == "NXDOMAIN"
            }
            for (group in listOf("gvnuxaxjvh-3gg6", "gvnuxaxjvh-3ggz", "hxb54vo-3gg6")) {
                for (n in listOf("3", "6", "10", "99")) {
                    val host = "rr$n---sn-$group.googlevideo.com"
                    assertSame(host, numbered, match(host))
                    if (section == "route") assertSame(host, rule, match(host, "udp"))
                }
                for (prefix in listOf("rr", "rrx", "rr123")) {
                    val host = "$prefix---sn-$group.googlevideo.com"
                    assertSame(host, rule, match(host))
                }
                for (other in listOf("r3---sn-$group.googlevideo.com", "rr3---sn-$group.c.youtube.com",
                    "rr3---sn-$group.googlevideo.com.example.org", "rr3---sn-${group}x.googlevideo.com")) {
                    assertNull(other, match(other))
                }
            }
            for (host in catalog.youtube.blocked + catalog.youtube.probes + listOf(example,
                "r1---sn-aj5go5-5i.googlevideo.com")) assertTrue(host, excluded(host))
            for (prefix in listOf("r1---sn-5goeen7y", "rr1---sn-5goeen7y", "r2---sn-aj5goc-5j",
                "r3---sn-5go7yner", "rr5---sn-aj5go5-5p")) {
                assertTrue(prefix, excluded("$prefix.googlevideo.com"))
                assertTrue(prefix, excluded("$prefix.c.youtube.com"))
            }
            for (host in catalog.youtube.regionalTcp + listOf("googlevideo.com", "redirector.googlevideo.com",
                "rr5---sn-5goeen7y.googlevideo.com", "rr5---sn-5goeen7y.c.youtube.com",
                "rr8---sn-8ph2xajvh-3ggl.googlevideo.com", "rr1---sn-8ph2xajvh-3ggs.googlevideo.com",
                "rr4---sn-8ph2xajvh-8vbl.googlevideo.com", "rr4---sn-gvnuxaxjvh-3ggl.googlevideo.com",
                "r4---sn-ug5onuxaxjvh-n8v6.googlevideo.com", "rr8---sn-aj5go5-53.googlevideo.com",
                "rr1---sn-aj5goc-5x.googlevideoXcom", "www.youtube.com", "a.$example", "$example.example.org")) {
                assertFalse(host, excluded(host))
            }
            if (section == "route") {
                assertEquals("reject", rule.getString("action"))
                assertEquals(443, rule.getInt("port"))
                assertTrue(rule.getBoolean("no_drop"))
            } else {
                assertEquals("predefined", rule.getString("action"))
                assertEquals("NXDOMAIN", rule.getString("rcode"))
            }
            val full = manual.copy(preset = Preset.FULL)
            assertFalse(rules(full, section).any { it.has("domain_regex") })
            for (route in listOf(Route.VLESS, Route.DIRECT)) {
                val routed = manual.copy(routes = mapOf("youtube" to route))
                assertFalse(rules(routed, section).any { it.has("domain_regex") })
                for (host in listOf(example, "rr3---sn-hxb54vo-3gg6.googlevideo.com")) {
                    val list = rules(manual.copy(custom = mapOf(host to route)), section)
                    val first = list.indexOfFirst { it.optJSONArray("domain_suffix")?.optString(0) == host }
                    assertTrue(first >= 0 && first < list.indexOfFirst { it.has("domain_regex") })
                    assertEquals("route", list[first].getString("action"))
                    if (section == "route") assertEquals(route.tag, list[first].getString("outbound"))
                    else assertEquals(route.dns, list[first].getString("server"))
                }
            }
        }
    }

    @Test fun connectionResultDoesNotConfuseHeadersWithPlayback() {
        assertTrue(Result("HTTP", 100, 200, 32000).ok)
        assertFalse(Result("HTTP", 100, 200, 20480, true).ok)
        assertFalse(Result("HTTP", 100, 403, 32000).ok)
        assertFalse(Result("HTTP", 100, 302, 700).ok)
        assertFalse(Result("HTTP", 100, 200, 0).ok)
        assertFalse(Result("TLS", 4200).ok)
    }

    @Test fun telegramReserveKeepsTheWholeServiceAndAllOtherRulesUnchanged() {
        val baseline = providerFixture().copy(library = ServerLibrary(parseServer(reality)),
            routes = mapOf("youtube" to Route.VLESS), custom = mapOf("example.net" to Route.WARP))
        fun tg(config: JSONObject) = config.getJSONArray("outbounds").let { arr ->
            (0 until arr.length()).map(arr::getJSONObject).single { it.getString("tag") == "telegram-ws" }
        }
        val before = JSONObject(networkOptions(baseline, catalog))
        assertFalse(tg(before).has("fallback"))
        assertEquals(Route.DIRECT, Profile.decode(baseline.encode()).telegramFallback)
        assertFalse(baseline.usesWarp())
        for (choice in listOf(Route.VLESS, Route.WARP)) {
            val active = baseline.copy(telegramFallback = choice)
            val saved = Profile.decode(active.encode())
            assertEquals(choice, saved.telegramFallback)
            assertTrue(active.sameConnection(saved))
            assertEquals(networkOptions(active, catalog), networkOptions(saved, catalog))
            assertFalse(baseline.sameConnection(active))
            assertEquals(Preset.BUILTIN, active.preset)
            assertEquals(Route.DPI, active.route(catalog.byId.getValue("youtube")))
            assertEquals(Route.DPI, active.route(catalog.byId.getValue("telegram")))
            val after = JSONObject(networkOptions(active, catalog))
            assertEquals(choice.tag, tg(after).getString("fallback"))
            assertEquals(before.getJSONObject("route").toString(), after.getJSONObject("route").toString())
            assertEquals(before.getJSONObject("dns").toString(), after.getJSONObject("dns").toString())
            assertEquals(choice == Route.WARP, active.usesWarp())
            val remove = if (choice == Route.VLESS) active.clearServer() else active.withoutWarp()
            assertEquals(Route.DIRECT, remove.telegramFallback)
            assertFalse(tg(JSONObject(networkOptions(remove, catalog))).has("fallback"))
            for (route in listOf(Route.DIRECT, Route.WARP, Route.VLESS, Route.PROTON)) {
                val specific = active.copy(preset = Preset.CUSTOM, routes = mapOf("telegram" to route))
                assertNull(specific.telegramTunnel)
                assertFalse(networkOptions(specific, catalog).contains("telegram-ws"))
                assertEquals(choice, specific.copy(routes = emptyMap()).telegramTunnel)
            }
            for (preset in listOf(Preset.FULL, Preset.WARP, Preset.PROTON)) {
                val full = active.copy(preset = preset)
                assertNull(full.telegramTunnel)
                assertEquals(networkOptions(baseline.copy(preset = preset), catalog), networkOptions(full, catalog))
            }
            val missing = Profile(telegramFallback = choice)
            assertNull(missing.telegramTunnel)
            assertEquals(networkOptions(Profile(), catalog), networkOptions(missing, catalog))
        }
        val isolated = baseline.copy(preset = Preset.CUSTOM, custom = emptyMap(),
            routes = catalog.foreign.associateWith { Route.DIRECT })
        assertFalse(isolated.usesServer())
        val reserve = isolated.copy(telegramFallback = Route.VLESS)
        assertTrue(reserve.usesServer())
        assertEquals("vless", tg(JSONObject(networkOptions(reserve, catalog))).getString("fallback"))
        for (bad in listOf(Route.DPI, Route.PROTON)) {
            assertTrue(runCatching { baseline.copy(telegramFallback = bad) }.isFailure)
        }
    }

    @Test fun telegramHistorySeparatesFileAndChatRetries() {
        var records = TelegramEvent.receive(emptyList(), "TELEGRAM 1 warp timeout trying", 1000)
        records = TelegramEvent.receive(records, "TELEGRAM 2 warp media_timeout trying", 1000)
        records = TelegramEvent.receive(records, "TELEGRAM 2 warp media_timeout reply", 1100)
        records = TelegramEvent.receive(records, "TELEGRAM 1 warp timeout reply", 1200)
        assertEquals(2, TelegramEvent.recent(records).size)
        assertEquals("Файлы · Нет прямого ответа за 0,8 с", records.first().reason)
        assertEquals("Нет прямого ответа за 0,8 с", records.last().reason)
        assertTrue(records.all { it.result == TelegramResult.REPLY })
        val failed = TelegramEvent.receive(records, "TELEGRAM 3 warp media_refused failed", 1300)
        assertEquals("Файлы · Сбой прямого подключения", failed.first().reason)
        assertEquals(failed, TelegramEvent.receive(failed, "TELEGRAM 4 warp media_unknown trying", 1500))
    }

    @Test fun telegramFileWatchReportsOnlyTheChosenWarpRoute() {
        for ((key, text) in listOf(
            "media_silent" to "Файлы · WebSocket не ответил за 3 с",
            "media_closed" to "Файлы · WebSocket закрылся дважды",
            "media_retries" to "Файлы · Два обрыва после ответа",
            "media_active" to "Файлы · Недавняя загрузка через WARP",
            "media_short_replies" to "Файлы · Пауза 3 с после коротких ответов",
            "media_stalled" to "Файлы · Загрузка прервалась на 3 с",
        )) {
            val attempt = TelegramEvent.receive(emptyList(), "TELEGRAM 1 warp $key trying", 1000)
            assertEquals(Route.WARP, attempt.single().route)
            assertEquals(TelegramResult.TRYING, attempt.single().result)
            assertEquals(text, attempt.single().reason)
            assertEquals(attempt, TelegramEvent.receive(attempt, "TELEGRAM 1 vless $key reply", 1100))
            assertEquals(attempt, TelegramEvent.receive(attempt, "TELEGRAM 1 vless timeout reply", 1100))
            assertEquals(attempt, TelegramEvent.receive(attempt, "TELEGRAM 1 warp timeout reply", 1100))
            assertEquals(TelegramResult.REPLY,
                TelegramEvent.receive(attempt, "TELEGRAM 1 warp $key reply", 1200).single().result)
        }
    }

    @Test fun telegramEventsReflectRepliesInsteadOfSuccessfulLocalDials() {
        var records = emptyList<TelegramEvent>()
        fun record(input: String, time: Long = 1001L) {
            records = TelegramEvent.receive(records, "TELEGRAM $input", time)
        }
        for (bad in listOf("1 warp address trying", "1 other timeout trying", "1 warp timeout reply extra",
            "x warp timeout reply", "0 vless refused trying", "1 warp timeout garbage")) record(bad)
        assertTrue(records.isEmpty())
        record("1 warp timeout trying")
        record("2 warp timeout trying")
        record("1 warp timeout reply")
        assertEquals(listOf(TelegramResult.TRYING, TelegramResult.REPLY), records.map { it.result })
        assertEquals(2, TelegramEvent.recent(records).size)
        record("2 warp timeout reply")
        assertEquals(1, TelegramEvent.recent(records).size)
        record("2 warp timeout closed")
        assertEquals(TelegramResult.REPLY, records.first().result)
        record("3 vless refused failed", 2100)
        assertEquals(2, TelegramEvent.recent(records).size)
        for (i in 4..20) record("$i warp timeout trying", 1000L * i)
        record("1 warp timeout reply")
        assertEquals(8, records.size)
        assertEquals(20L, records.first().id)
        assertEquals(13L, records.last().id)
    }

    @Test fun writeEngineFixtures() {
        val dir = File("build/engine-fixtures").apply { mkdirs() }
        val server = parseServer(reality)
        val nodes = ServerLibrary(server)
            .add(parseServer(base + "tls&type=grpc&serviceName=test&mode=multi"))
            .add(parseServer(base + "tls&type=xhttp&path=%2Fstream&mode=stream-one"))
        val auto = nodes.copy(priority = nodes.suggestedOrder(), automatic = true)
        val cases = listOf(Profile(),
            Profile(preset = Preset.FULL, library = ServerLibrary(server)),
            Profile(preset = Preset.FULL, library = ServerLibrary(parseServer(base + "tls&type=tcp&alpn=h2,http%2F1.1"))),
            Profile(preset = Preset.CUSTOM, routes = mapOf("telegram" to Route.VLESS, "discord" to Route.VLESS), library = ServerLibrary(server)),
            Profile(preset = Preset.CUSTOM, custom = (1..100).associate { "host$it.example.com" to Route.DPI }),
            Profile(library = ServerLibrary(server)),
            Profile(preset = Preset.CUSTOM, routes = mapOf("telegram" to Route.VLESS),
                custom = mapOf("example.net" to Route.VLESS, "chatgpt.com" to Route.DIRECT)),
            Profile(library = ServerLibrary(parseServer(base + "tls&ech=$ech&fp=firefox&flow=xtls-rprx-vision-udp443"))),
            Profile(library = ServerLibrary(parseServer(reality.replace("#", "&spx=%2Fprobe#")))),
            Profile(library = auto),
            Profile(library = auto, preset = Preset.FULL))
        File(dir, "11.json").writeText(probeOptions(auto.order, Resolver.AUTO))
        val reserves = listOf(providerFixture().copy(telegramFallback = Route.WARP),
            Profile(library = ServerLibrary(server), telegramFallback = Route.VLESS),
            Profile(library = auto, telegramFallback = Route.VLESS))
        for ((i, profile) in reserves.withIndex()) File(dir, "${17+i}.json").writeText(networkOptions(profile, catalog))
        for ((i, profile) in cases.withIndex()) File(dir, "$i.json").writeText(networkOptions(profile, catalog))
    }
}
