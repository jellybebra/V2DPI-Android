package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private val current = Catalog.bundled
    private fun next(change: (JSONObject) -> Unit = {}): String {
        val source = requireNotNull(javaClass.getResourceAsStream("/v2dpi-routing.json"))
            .bufferedReader().use { JSONObject(it.readText()) }
        source.put("revision", current.revision + 1)
        change(source.getJSONObject("shared"))
        return source.toString()
    }

    @Test fun neverRollbackOrAcceptAnIncompatibleSchema() {
        assertNull(Catalog.newer("""{"revision":1}""", current))
        assertNull(Catalog.newer(JSONObject(next()).put("revision", current.revision).toString(), current))
        assertThrows(UnsupportedCatalog::class.java) {
            Catalog.newer(next { it.put("schema", 2) }, current)
        }
        assertThrows(UnsupportedCatalog::class.java) {
            Catalog.newer(next { it.getJSONArray("android").remove(1) }, current)
        }
    }

    @Test fun rejectUnexpectedInputBeforeCompilingRules() {
        val changes = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("domains").getJSONArray("youtube").put("*.example.org") },
            { it.getJSONObject("domains").getJSONArray("telegram").put("https://example.org") },
            { it.getJSONArray("android").put(it.getJSONArray("android").getJSONObject(0)) },
            { it.getJSONArray("android").getJSONObject(0).put("route", "vless") },
            { it.getJSONObject("youtube").getJSONArray("groups").put("bad|.*") },
            { it.getJSONObject("youtube").getJSONArray("blocked").put("other.example.org") },
            { it.getJSONArray("metaDirect").put("example.org") },
            { it.put("telegramNetworks", JSONArray(listOf("0.0.0.0/0"))) },
            { it.getJSONArray("telegramNetworks").put("100.21.1.1/24") },
            { it.getJSONArray("telegramNetworks").put("127.0.0.1/32") },
        )
        for (change in changes) {
            assertThrows(IllegalArgumentException::class.java) { Catalog.newer(next(change), current) }
        }
    }

    @Test fun exactCacheBlockAndItsProbeTakePriorityOverNumberedExceptions() {
        val blocked = "rr9---sn-hxb54vo-3gg6.googlevideo.com"
        val probe = blocked.replace(".googlevideo.com", ".c.youtube.com")
        val raw = next { it.getJSONObject("youtube").getJSONArray("blocked").put(blocked) }
        val config = JSONObject(networkOptions(Profile(), requireNotNull(Catalog.newer(raw, current))))
        for (section in listOf("route", "dns")) {
            val rows = config.getJSONObject(section).getJSONArray("rules")
            val plan = (0 until rows.length()).map(rows::getJSONObject)
            val allow = plan.indexOfFirst { it.has("domain_regex") && it.optString("action") == "route" }
            val reject = plan.take(allow).single { rule ->
                val names = rule.optJSONArray("domain") ?: return@single false
                (0 until names.length()).map(names::getString).containsAll(listOf(blocked, probe))
            }
            if (section == "route") {
                assertEquals("reject", reject.getString("action"))
                assertEquals(443, reject.getInt("port"))
                assertFalse(reject.has("network"))
            } else assertEquals("NXDOMAIN", reject.getString("rcode"))
        }
    }

    @Test fun onlyBuiltinCanTryAnApprovedYouTubeSpare() {
        val first = "rr1---sn-gvnuxaxjvh-3gg6.googlevideo.com"
        val other = "rr5---sn-gvnuxaxjvh-3ggz.googlevideo.com"
        val spare = "rr6---sn-gvnuxaxjvh-3ggz.googlevideo.com"
        fun activated(profile: Profile = Profile(), catalog: Catalog = current): List<String> {
            val rows = JSONObject(networkOptions(profile, catalog)).getJSONArray("outbounds")
            val mobile = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("tag") == "dpi" }
            val names = mobile.optJSONArray("youtube_tcp_fallback") ?: return emptyList()
            return (0 until names.length()).map(names::getString)
        }
        assertEquals(listOf(first, other), activated())
        val manual = Profile(preset = Preset.CUSTOM)
        assertTrue(activated(manual).isEmpty())
        for (route in Route.entries) {
            assertTrue(activated(manual.copy(routes = mapOf("youtube" to route))).isEmpty())
            assertTrue(activated(manual.copy(custom = mapOf(spare to route))).isEmpty())
        }
        // Excluding the spare must still win when the numbered region is active.
        val blocked = next { it.getJSONObject("youtube").getJSONArray("blocked").put(spare) }
        assertEquals(listOf(first), activated(catalog = requireNotNull(Catalog.newer(blocked, current))))
        val withdrawn = next { it.getJSONObject("youtube").put("regionalTcp", JSONArray(listOf(other))) }
        assertEquals(listOf(other), activated(catalog = requireNotNull(Catalog.newer(withdrawn, current))))
    }

    @Test fun onlyExactBuiltInMediaPeersCanUseQuic() {
        val expected = mapOf(
            "rr3---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.206/32",
            "rr5---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.208/32",
            "rr6---sn-8ph2xajvh-3ggl.googlevideo.com" to "128.75.235.209/32",
            "rr2---sn-8ph2xajvh-3ggs.googlevideo.com" to "89.113.122.109/32",
            "r7---sn-ug5onuxaxjvh-n8v6.googlevideo.com" to "188.43.61.146/32",
            "rr7---sn-ug5onuxaxjvh-n8v6.googlevideo.com" to "188.43.61.146/32",
        )
        fun peers(profile: Profile = Profile(), catalog: Catalog = current): Map<String, String> {
            val config = JSONObject(networkOptions(profile, catalog))
            val items = config.getJSONObject("route").getJSONArray("rules")
            val rules = (0 until items.length()).map(items::getJSONObject)
            val hits = rules.filter { it.optBoolean("udp_connect") }
            val out = config.getJSONArray("outbounds")
            val dpi = (0 until out.length()).map(out::getJSONObject).single { it.getString("tag") == "dpi" }
            assertEquals(hits.isNotEmpty(), dpi.optBoolean("youtube_quic"))
            val deny = rules.indexOfFirst { it.optString("action") == "reject" &&
                it.optString("network") == "udp" && it.optJSONArray("domain_suffix")?.toString()?.contains("googlevideo.com") == true }
            return hits.associate { r ->
                assertTrue(rules.indexOf(r) < deny)
                assertEquals("logical", r.getString("type"))
                assertEquals("and", r.getString("mode"))
                assertEquals("dpi", r.getString("outbound"))
                val conditions = r.getJSONArray("rules")
                val host = conditions.getJSONObject(0)
                assertEquals("udp", host.getString("network"))
                assertEquals("quic", host.getString("protocol"))
                assertEquals(443, host.getInt("port"))
                assertEquals(1, host.getJSONArray("domain").length())
                val ips = conditions.getJSONObject(1).getJSONArray("ip_cidr")
                assertEquals(1, ips.length())
                host.getJSONArray("domain").getString(0) to ips.getString(0)
            }
        }
        assertEquals(expected, peers())
        for (route in Route.entries) {
            assertTrue(peers(Profile(preset = Preset.CUSTOM, routes = mapOf("youtube" to route))).isEmpty())
        }
        for (host in expected.keys) {
            val excluded = next { it.getJSONObject("youtube").getJSONArray("blocked").put(host) }
            assertEquals(expected - host, peers(catalog = requireNotNull(Catalog.newer(excluded, current))))
        }
        for (group in listOf("8ph2xajvh-3ggl", "8ph2xajvh-3ggs", "ug5onuxaxjvh-n8v6")) {
            val regional = next { it.getJSONObject("youtube").getJSONArray("groups").put(group) }
            assertEquals(expected.filterKeys { !it.endsWith("---sn-$group.googlevideo.com") },
                peers(catalog = requireNotNull(Catalog.newer(regional, current))))
        }
    }

    @Test fun onlyKnownGroupsWithSignedExceptionsExpand() {
        val raw = next { shared ->
            val youtube = shared.getJSONObject("youtube")
            youtube.getJSONArray("groups").put("example")
            youtube.put("regionalTcp", JSONArray(listOf(
                "rr1---sn-example.googlevideo.com", "rr1---sn-hxb54vo-3gg6.googlevideo.com")))
        }
        val patterns = requireNotNull(Catalog.newer(raw, current)).youtube.tcpPatterns.map(::Regex)
        assertTrue(patterns.any { it.matches("rr2---sn-hxb54vo-3gg6.googlevideo.com") })
        assertFalse(patterns.any { it.matches("rr2---sn-example.googlevideo.com") })
        assertFalse(patterns.any { it.matches("rr2---sn-gvnuxaxjvh-3gg6.googlevideo.com") })
    }

    @Test fun updatesChangeInheritedRoutesButNeverRewriteTheUserProfile() {
        val raw = next { shared ->
            shared.getJSONObject("domains").getJSONArray("discord").put("files.example.org")
            val services = shared.getJSONArray("android")
            (0 until services.length()).map(services::getJSONObject).first { it.getString("id") == "pinterest" }
                .put("route", "vless")
        }
        val newer = requireNotNull(Catalog.newer(raw, current))
        val saved = Profile(preset = Preset.CUSTOM, routes = mapOf("pinterest" to Route.DIRECT),
            custom = mapOf("files.example.org" to Route.DIRECT), excluded = setOf("app.example.local"),
            theme = Appearance.DARK)
        val applied = saved.withCatalog(newer)
        assertEquals(saved.encode(), applied.encode())
        assertTrue("pinterest" in applied.foreign)
        assertEquals(Route.DIRECT, applied.route(newer.byId.getValue("pinterest")))
        assertEquals(Route.VLESS, Profile().route(newer.byId.getValue("pinterest")))
        val rules = JSONObject(networkOptions(applied, newer)).getJSONObject("route").getJSONArray("rules")
        val matches = (0 until rules.length()).map(rules::getJSONObject)
            .filter { it.toString().contains("files.example.org") }
        assertEquals("direct", matches.first().getString("outbound"))
        assertTrue(matches.drop(1).any { it.optString("outbound") == "dpi" })
        assertNull(Catalog.newer(raw, newer))
    }

    @Test fun staticInstagramDnsStaysBelowCustomAndPrivateRoutes() {
        val name = "static.cdninstagram.com"
        fun dns(profile: Profile): List<JSONObject> {
            val rows = JSONObject(networkOptions(profile, current)).getJSONObject("dns").getJSONArray("rules")
            return (0 until rows.length()).map(rows::getJSONObject)
        }
        val base = dns(Profile())
        val exact = base.indexOfFirst { it.optJSONArray("domain")?.optString(0) == name }
        assertTrue(exact >= 0 && exact < base.indexOfFirst { it.optString("tag") == "meta" })
        assertEquals("doh", base[exact].getString("server"))
        val custom = Profile(preset = Preset.CUSTOM, custom = mapOf(name to Route.VLESS))
        assertEquals("REFUSED", dns(custom).first { it.toString().contains(name) }.getString("rcode"))
        assertFalse(dns(Profile(preset = Preset.CUSTOM, routes = mapOf("instagram" to Route.VLESS)))
            .any { it.toString().contains(name) })
    }
}
