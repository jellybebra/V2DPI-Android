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
