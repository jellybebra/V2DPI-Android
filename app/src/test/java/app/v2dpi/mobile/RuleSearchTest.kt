package app.v2dpi.mobile

import org.junit.Assert.*
import org.junit.Test

class RuleSearchTest {
    private val catalog = Catalog.bundled

    @Test fun noQueryKeepsCatalogOrderAndDoesNotInventDomainMatches() {
        val result = RuleSearch(catalog, Profile(), "   ")
        assertEquals(catalog.services.map { it.id }, result.all.map { it.serviceId })
        assertTrue(result.all.all { it.matchedDomain == null })
        assertEquals(catalog.foreign, result.pending.map { it.serviceId }.toSet())
    }

    @Test fun domainSearchExplainsWhyAServiceMatched() {
        val result = RuleSearch(catalog, Profile(), "  ANTHROPIC.COM. ")
        assertEquals("claude", result.all.single().serviceId)
        assertEquals("anthropic.com", result.all.single().matchedDomain)
        assertEquals(result.all, result.pending)
        assertTrue(RuleSearch(catalog, Profile(), "no-match.example").all.isEmpty())
    }

    @Test fun pendingUsesTheActiveProfileAndTheCurrentQuery() {
        val profile = Profile(routes = mapOf("claude" to Route.DIRECT),
            custom = mapOf("my.anthropic.com" to Route.WARP))
        assertEquals("claude", RuleSearch(catalog, profile, "anthropic").pending.single().serviceId)
        val custom = profile.copy(preset = Preset.CUSTOM)
        val result = RuleSearch(catalog, custom, "anthropic")
        assertEquals(2, result.all.size)
        assertEquals("my.anthropic.com", result.pending.single().title)
        assertEquals(Route.DIRECT, result.all.last().route)
        assertTrue(RuleSearch(catalog, custom, "YouTube").pending.isEmpty())
    }

    @Test fun unicodeSearchFindsTheStoredAsciiDomain() {
        val name = requireNotNull(domain("пример.рф"))
        val profile = Profile(preset = Preset.CUSTOM, custom = mapOf(name to Route.DIRECT))
        val match = RuleSearch(catalog, profile, "ПРИМЕР.РФ").all.single()
        assertEquals(name, match.title)
        assertNull(match.serviceId)
    }
}
