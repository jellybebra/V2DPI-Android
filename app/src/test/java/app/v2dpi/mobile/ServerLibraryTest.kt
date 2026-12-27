package app.v2dpi.mobile

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64

class ServerLibraryTest {
    private val source = Subscription.parse("  https://EXAMPLE.org:443/feed?s=private%2Btoken#hidden  ")
    private val other = Subscription.parse("https://example.net/list")
    private val secret = "13ee6fb2-17b6-49fe-89a8-07a5f088002f"
    private fun link(n: Int) = "vless://$secret@vpn$n.example.org:443?security=tls&sni=front.example.org#Server $n"
    private fun node(n: Int) = parseServer(link(n))
    private fun group(vararg n: Int, url: Subscription = source) =
        readSubscription(url, n.joinToString("\n") { link(it) }.toByteArray(), 45)
    private val catalog = Catalog(File("src/main/assets/domains.json").readText())

    @Test fun previousVersionAndEncryptedSnapshotContent() {
        val old = JSONObject(Profile(preset = Preset.CUSTOM, excluded = setOf("app.test"),
            resolver = Resolver.GOOGLE, theme = Appearance.DARK).encode())
        old.remove("library")
        old.put("version", 1)
        assertTrue(Profile.decode(old.toString()).library.nodes.isEmpty())
        val p = Profile.decode(old.put("server", link(1)).toString())
        assertEquals(node(1).id, p.server!!.id)
        assertEquals(Resolver.GOOGLE, p.resolver)
        assertEquals(Appearance.DARK, p.theme)
        assertEquals(setOf("app.test"), p.excluded)
        val library = p.library.update(group(2, 3)).update(group(3, 4, url = other))
        val profile = p.withLibrary(library.copy(priority = listOf(node(4).id, node(3).id), automatic = true))
        val reloaded = Profile.decode(profile.encode())
        assertEquals(profile.encode(), reloaded.encode())
        assertEquals(4, reloaded.library.nodes.size)
        assertEquals(node(4).id, reloaded.server!!.id)
        assertEquals(source, reloaded.library.groups[1].source)
        assertFalse(profile.toString().contains(secret))
        assertFalse(profile.toString().contains("private"))
        assertTrue(profile.sameConnection(reloaded))
    }

    @Test fun subscriptionInput() {
        assertEquals("https://example.org/feed?s=private%2Btoken", source.url)
        assertEquals("example.org", source.toString())
        assertTrue(Subscription.parse("http://127.0.0.1:8080/a").plain)
        for (u in listOf("https://", "ftp://example.org", "https://a:b@example.org", "https://example.org:65536",
            "https://example.org:0", "https://example.org/\na", "http://example.org/" + "a".repeat(16384)))
            assertThrows(LinkError::class.java) { Subscription.parse(u) }
        val alt = link(1).replace("vpn1", "VPN1").replace(secret, secret.uppercase())
            .replace("security=tls&sni=front.example.org", "sni=FRONT.EXAMPLE.ORG&type=tcp&security=tls")
            .replace("Server 1", "Another")
        val plain = ("\uFEFF# comment\r\n" + link(1) + "\r\n" + alt + "\n" + link(2) + "\n" +
            "vless://invalid\nssh://skip\n").toByteArray()
        for (body in listOf(plain, Base64.getEncoder().encode(plain),
            Base64.getUrlEncoder().withoutPadding().encodeToString(plain).chunked(29).joinToString("\n").toByteArray())) {
            val result = readSubscription(source, body, 8)
            assertEquals(listOf("Server 1", "Server 2"), result.nodes.map { it.name })
            assertEquals(2, result.skipped)
            assertEquals(8L, result.updated)
        }
    }

    @Test fun brokenOrExcessiveResponsesAreRejected() {
        for (bytes in listOf(ByteArray(0), "<html>denied</html>".toByteArray(), byteArrayOf(-1),
            "ss://only".toByteArray(), ByteArray(Subscription.MAX_BYTES + 1)))
            assertThrows(LinkError::class.java) { readSubscription(source, bytes) }
        assertEquals(1024, group(*(1..1024).toList().toIntArray()).nodes.size)
        assertThrows(LinkError::class.java) { group(*(1..1025).toList().toIntArray()) }
    }

    @Test fun refreshKeepsChoiceAndSharedNodes() {
        val original = ServerLibrary().update(group(1, 2)).update(group(1, 3, url = other)).choose(node(2).id)
        val changed = original.update(readSubscription(source,
            (link(2).replace("Server 2", "Renamed") + "\n" + link(4)).toByteArray()))
        assertEquals("Renamed", changed.preferred!!.name)
        assertTrue(Profile(library = original).sameConnection(Profile(library = changed)))
        assertEquals(4, changed.nodes.size)
        val remaining = changed.remove(changed.groups.first())
        assertEquals(listOf(node(1).id, node(3).id), remaining.nodes.map { it.id })
        assertThrows(LinkError::class.java) { remaining.add(node(1)) }
        val single = remaining.add(node(8)).choose(node(8).id).add(node(9), node(8).id)
        assertEquals(node(9).id, single.preferred!!.id)
    }

    @Test fun engineOnlyReceivesActiveMembers() {
        val base = ServerLibrary().update(group(1, 2, 3))
        val auto = base.copy(automatic = true, priority = listOf(node(2).id, node(1).id))
        val p = Profile(library = auto)
        val net = networkOptions(p, catalog)
        assertFalse(net.contains("private%2B"))
        assertFalse(net.contains("vpn3.example.org"))
        assertFalse(net.contains("Server 2"))
        assertTrue(net.contains("telegram-ws"))
        val outs = JSONObject(net).getJSONArray("outbounds")
        val list = (0 until outs.length()).map(outs::getJSONObject).associateBy { it.getString("tag") }
        assertEquals("priority", list.getValue("vless").getString("type"))
        assertEquals("vpn2.example.org", list.getValue("member-0").getString("server"))
        assertFalse(p.sameConnection(p.withLibrary(auto.choose(node(1).id))))
        assertTrue(p.sameConnection(p.withLibrary(auto.update(group(2, 1, 5)))))
        assertFalse(auto.update(group(1, 3)).automatic)
        assertTrue(p.withLibrary(auto.remove(auto.groups.first())).server == null)
        assertFalse(probeOptions(auto.order, Resolver.AUTO).contains("inbounds"))
    }

    @Test fun vlessTransportSettings() {
        val base = link(1).substringBefore('#')
        fun transport(link: String) = parseServer(link).outbound().getJSONObject("link_transport")
        val grpc = base + "&type=grpc&serviceName=Test&authority=EXAMPLE.ORG&mode=multi"
        val xhttp = base + "&type=splithttp&path=%2Fstream%3Fx%3D1&mode=stream-one&host=example.org"
        val group = readSubscription(source, listOf(base, grpc, xhttp, xhttp.replace("splithttp", "xhttp"))
            .joinToString("\n").toByteArray())
        assertEquals(listOf("TCP", "gRPC", "XHTTP"), group.nodes.map { it.transportName })
        assertEquals("multi", transport(grpc).getString("mode"))
        assertEquals("example.org", transport(grpc).getString("authority"))
        assertEquals("Test", transport(grpc).getString("service"))
        assertEquals("/stream?x=1", transport(xhttp).getString("path"))
        assertEquals("xhttp", transport(xhttp).getString("type"))
        for (suffix in listOf("type=ws", "type=grpc&host=x", "type=xhttp&authority=a", "type=tcp&path=x",
            "type=xhttp&mode=wrong", "type=grpc&authority=x%0d%0a", "type=xhttp&host=a%40b", "pqv=abc",
            "type=grpc&serviceName=" + "a".repeat(2050)))
            assertThrows(LinkError::class.java) { parseServer("$base&$suffix") }
    }

    @Test fun visibleAutomaticDecisions() {
        val members = listOf(PoolMember("id1", "First"), PoolMember("id2", "Second"))
        val first = PoolState().receive("POOL 1 124:ok 0:wait", members, 1)
        val stable = first.receive("POOL 1 125:ok 121:ok", members, 2)
        assertEquals(1, stable.events.size)
        val backup = stable.receive("POOL 2 0:https 44:ok", members, 3)
        assertEquals("Second", backup.events.first().name)
        assertEquals("Две неудачные проверки подряд", backup.events.first().reason)
        val renamed = listOf(PoolMember("id1", "New"), members.last())
        val returned = backup.receive("POOL 1 150:ok 88:ok", renamed, 4)
        assertEquals("New", returned.events.first().name)
        assertEquals("Минута стабильной работы", returned.events.first().reason)
        val none = returned.receive("POOL 0 41:dns 0:https", renamed, 5)
        assertNull(none.active)
        assertEquals(Health.DNS, none.results.getValue("id1").health)
        assertEquals(4, none.events.size)
        var again = none.receive("POOL 2 0:https 33:ok", renamed, 6)
        assertEquals("Связь восстановлена", again.events.first().reason)
        repeat(40) { i -> again = again.receive("POOL ${1 + i % 2} 20:ok 33:ok", renamed, i + 7L) }
        assertEquals(32, again.events.size)
        assertEquals(46L, again.events.first().at)
        for (line in listOf("POOL 3 2:ok 2:ok", "POOL 0 0:ok 1:ok", "POOL 0")) {
            assertThrows(IllegalArgumentException::class.java) { none.receive(line, members, 9) }
        }
        val switched = again.receive("POOL -1 0:wait 0:wait", renamed, 50)
        assertNull(switched.active)
        assertEquals(0L, switched.checked)
        assertEquals("Смена сети", switched.events.first().name)
        val missedOnce = backup.receive("POOL 1 124:ok 0:https", members, 51)
        assertEquals("Минута стабильной работы", missedOnce.events.first().reason)
        val missedTwice = backup.receive("POOL 2 124:ok 0:https", members, 51)
            .receive("POOL 1 124:ok 0:https", members, 52)
        assertEquals("Две неудачные проверки подряд", missedTwice.events.first().reason)
    }

    @Test fun sharingRequiresASingleLinkAndDoesNotExtractEmbeddedText() {
        assertEquals(link(2), sharedLink("Heading\n  " + link(2) + "  "))
        assertEquals(source.url, sharedLink(source.url))
        assertNull(sharedLink(null))
        assertNull(sharedLink(link(2) + "\n" + source.url))
        assertNull(sharedLink("Find https://example.org/here"))
        assertNull(sharedLink("file:///data/local/file"))
        assertNull(sharedLink("https://example.org/" + "q".repeat(16385)))
    }
}
