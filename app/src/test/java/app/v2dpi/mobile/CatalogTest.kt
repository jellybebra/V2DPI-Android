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
