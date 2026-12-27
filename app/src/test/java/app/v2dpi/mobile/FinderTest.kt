package app.v2dpi.mobile

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class FinderTest {
    private val id = "21f2dead-4602-4414-9472-2060bfab1158"
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 11 })
    private fun link(host: String) = "vless://$id@$host:443?security=reality&sni=front.example.org&fp=chrome&pbk=$key#Spam"
    private fun node(last: Int) = parseServer(link("192.0.2.$last"))
    private val ok = ExitCheck(300,"FR",false,true,0)
    private val defaults = FinderOptions()

    @Test fun speedReportsCheckBothDirections() {
        val fields = "259 FR false true 15131 7765".split(' ')
        val report = ExitCheck.parse(fields)
        assertEquals(15131L,report.kbps)
        assertEquals(7765L,report.upload)
        assertFalse(report.passed(Route.WARP))
        assertTrue(report.passed(Route.PROTON))
        assertThrows(IllegalArgumentException::class.java) { ExitCheck.parse(fields.dropLast(1) + "-2") }
    }

    @Test fun encryptedOptionsAndLegacyDefaults() {
        val old = JSONObject(Profile().encode()).apply { remove("finder"); put("version",2) }
        assertEquals(5,Profile.decode(old.toString()).finder.active.size)
        val single = FinderSource.parse(link("203.0.113.8"))
        val source = FinderSource.parse("# https://feeds.example.org/?token=A_SECRET")
        val opts = FinderOptions(listOf(single,source),false,true,setOf("FR","NL"))
        assertEquals(listOf(single),opts.active)
        assertFalse(source.enabled)
        val profile = Profile(finder = opts)
        assertTrue(profile.sameConnection(Profile()))
        assertEquals(profile,Profile.decode(profile.encode()))
        for (text in listOf(profile.toString(),single.toString(),source.toString())) {
            assertFalse(text.contains(id))
            assertFalse(text.contains("A_SECRET"))
        }
        assertThrows(LinkError::class.java) { FinderOptions(listOf(single,single.toggle())) }
        assertThrows(LinkError::class.java) { FinderOptions(regions=setOf("ZZ")) }
    }

    @Test fun publicSourcesAndEndpointsOnly() {
        listOf("127.0.0.1","10.0.0.1","100.64.0.4","192.168.10.1","169.254.169.254","172.20.1.1",
            "198.18.1.1","0.0.0.0","255.255.255.255","224.0.0.2","vpn.example.org").forEach {
            assertFalse(parseServer(link(it)).discoverable)
            assertThrows(LinkError::class.java) { FinderSource.parse(link(it)) }
        }
        for (s in listOf("http://x.example.org/","https://127.0.0.1/","https://user@x.example.org/",
            "https://[::1]/","vless://bad","ftp://x.example.org/"))
            assertThrows(LinkError::class.java) { FinderSource.parse(s) }
        val invalid = listOf(link("10.2.0.7"),"vless://bad","vless://$id@192.0.2.9:443?security=tls&sni=front.example.org")
        val body = ("\uFEFF"+(invalid + node(1).link + node(1).link + node(2).link).joinToString("\n")).toByteArray()
        for (bytes in listOf(body, Base64.getMimeEncoder().encode(body))) {
            assertEquals(listOf(node(1).id,node(2).id),readFinderFeed(bytes).map { it.id })
        }
    }

    @Test fun displayLabelsDoNotInvalidateTransportOrChangeIdentity() {
        val original = node(1)
        val raw = original.link.substringBefore('#')
        for (name in listOf("France | fast", "Тест [новый] # 1", "🇫🇷 | fast%20link", "Скидка 20%")) {
            val text = "$raw#$name"
            val parsed = parseServer(text)
            assertEquals(original.id,parsed.id)
            assertEquals(original.outbound().toString(),parsed.outbound().toString())
            assertEquals(raw,readFinderFeed(text.toByteArray()).single().link)
        }
        assertEquals("🇫🇷 | fast link",parseServer("$raw#🇫🇷 | fast%20link").name)
        assertThrows(LinkError::class.java) { parseServer("$raw&unknown=bad#OK") }
        assertThrows(LinkError::class.java) { parseServer("$raw&insecure=1#OK") }
    }

    @Test fun rotationAndDeduplication() {
        val rows = listOf(listOf(node(1),node(2),node(3)),listOf(node(4),node(2),node(5)))
        assertEquals(listOf(1,4,2,5).map { node(it).id },finderCandidates(rows,setOf(node(3).id)).map { it.id })
        val secondId = parseServer(node(1).link.replace(id,"11111111-2222-4333-8444-555555555555"))
        assertEquals(1,finderCandidates(listOf(listOf(node(1),secondId)),emptySet()).size)
    }

    @Test fun readyAndPendingRowsStayDisjointAcrossLiveUpdates() {
        val servers = (1..12).map(::node)
        fun checkRows(frame: FinderState, count: Int) {
            val rows = frame.ready + frame.pending
            assertEquals(count, frame.ready.size)
            assertEquals(servers.size, rows.size)
            assertEquals(servers.map { it.id }.toSet(), rows.map { it.server.id }.toSet())
            assertTrue(frame.pending.none { it.ready })
            assertTrue(frame.ready.all { it.ready })
        }
        var state = FinderState(running = true, hits = servers.mapIndexed { i, server ->
            val start = FinderHit.observe(server, null, ok, defaults, i, 0)!!
            FinderHit.observe(server, start, ok, defaults, i, 15_000)!!
        })
        for ((i, server) in servers.withIndex()) {
            val old = state
            val hit = old.pending.first { it.server.id == server.id }
            val ready = FinderHit.observe(server, hit, ok, defaults, i, 30_000)!!
            state = old.copy(hits = listOf(ready) + (old.hits - hit))
            // Both the old layout and the new layout may still be visible to Compose.
            checkRows(old, i)
            checkRows(state, i + 1)
            assertEquals(1, old.pending.count { it.server.id == server.id })
            assertEquals(0, state.pending.count { it.server.id == server.id })
        }
        assertTrue(state.copy(hits = emptyList()).pending.isEmpty())
    }

    @Test fun onlyConsecutiveFreshMeasurementsInOneCountry() {
        fun sample(before: FinderHit?, t: Long, result: ExitCheck = ok, opts: FinderOptions = defaults) =
            FinderHit.observe(node(1),before,result,opts,7,t)
        val a = sample(null,1_000)!!
        val b = sample(a,16_000,ok.copy(ms=100))!!
        assertFalse(sample(b,30_999)!!.ready)
        val ready = sample(b,31_000,ok.copy(ms=900))!!
        assertTrue(ready.ready)
        assertEquals(300L,ready.latency)
        assertTrue(ready.fresh(131_000))
        assertFalse(ready.fresh(131_001))
        assertEquals(node(1).id,parseServer(ready.forLibrary()).id)
        assertFalse(ready.forLibrary().contains("Spam"))
        assertEquals(1,sample(b,31_000,ok.copy(country="US"))!!.times.size)
        assertEquals(1,sample(b,116_001)!!.times.size)
        assertNull(sample(b,31_000,ok.copy(ms=0,country="")))
        assertNull(sample(b,31_000,ok.copy(udp=false)))
        assertTrue(sample(b,31_000,ok.copy(udp=false),defaults.copy(udp=false))!!.ready)
        assertNull(sample(b,31_000,ok,defaults.copy(regions=setOf("DE"))))
    }
}
