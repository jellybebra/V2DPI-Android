package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

private fun key(b: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { b.toByte() })

private val sample = """
    [Interface]
    # US-FREE#7
    PrivateKey = ${key(1)}
    Address = 10.2.0.2/32, fd00::2/128
    DNS = 10.2.0.1

    [Peer]
    PublicKey = ${key(2)}
    AllowedIPs = 0.0.0.0/0, ::/0
    Endpoint = 192.0.2.8:51820
    PersistentKeepalive = 25
""".trimIndent()

internal fun providerFixture(): Profile {
    val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val data = JSONObject().put("privateKey", Base64.getEncoder().encodeToString(pair.private.encoded))
        .put("peerKey", Base64.getEncoder().encodeToString(pair.public.encoded))
        .put("endpoint", "192.0.2.5").put("addresses", JSONArray(listOf("172.16.0.2/32", "fd00::7/128")))
    return Profile(warp = WarpAccount.read(data.toString(), true), proton = ProtonAccount.parse(sample))
}

class ProviderTest {
    private val catalog = Catalog(File("src/main/assets/domains.json").readText())

    @Test fun importIsDeclarativeAndRedacted() {
        val account = ProtonAccount.parse("\uFEFF" + sample.replace("\n", "\r\n"))
        assertEquals("US-FREE#7", account.peer.name)
        assertFalse(account.toString().contains(key(1)))
        assertFalse(account.peer.toString().contains(key(2)))
        assertEquals("warp", account.endpoint().getString("detour"))
        assertEquals("192.0.2.8", account.endpoint().getJSONArray("peers").getJSONObject(0).getString("address"))
        for (bad in listOf(
            sample.replace("10.2.0.2", "10.10.0.2"), sample.replace(key(1), key(0)), sample.replace(key(1), "x"),
            sample.replace("0.0.0.0/0", "10.0.0.0/8"), sample.replace("51820", "443"),
            sample.replace("192.0.2.8", "192.168.9.9"), sample.replace("192.0.2.8", "127.0.0.1"),
            sample.replace("192.0.2.8", "example.org"), sample + "\n[Peer]\nPublicKey=" + key(2),
            sample + "\nEndpoint=192.0.2.7:51820", sample + "\nPostUp = never", sample + " ".repeat(32768)
        )) {
            val error = runCatching { ProtonAccount.parse(bad) }.exceptionOrNull()
            assertTrue(error is LinkError)
            assertFalse(error?.message.orEmpty().contains(key(1)))
        }
    }

    @Test fun multipleProtonFilesOnlyChangeRouteAfterSelection() {
        val configured = providerFixture().foreignProton()
        val second = ProtonAccount.parse(sample.replace("US-FREE#7", "PL-FREE#4").replace(key(1),key(3)))
        val both = configured.addProton(second)
        assertTrue(configured.sameConnection(both))
        assertEquals(2, both.protonFiles.size)
        assertEquals(configured.proton, both.proton)
        assertTrue(runCatching { both.addProton(second) }.exceptionOrNull() is LinkError)
        assertFalse(both.toString().contains(key(3)))
        val switched = both.chooseProton(second)
        assertFalse(both.sameConnection(switched))
        assertEquals(second, switched.proton)
        assertEquals(switched, Profile.decode(switched.encode()))
        assertEquals(both, switched.chooseProton(configured.proton!!))
    }

    @Test fun olderSettingsAndPendingEnrollment() {
        val old = JSONObject(Profile().encode()).put("version",2)
        assertEquals(Profile(), Profile.decode(old.toString()))
        val pending = WarpAccount.read(JSONObject().put("ID","test").put("Token","DEMO_TOKEN")
            .put("PrivateKey","one").put("PublicKey","two").toString(), false)
        val p = Profile(warp = pending)
        assertFalse(p.configured(Route.WARP))
        assertEquals(p, Profile.decode(p.encode()))
        assertFalse(p.toString().contains("DEMO_TOKEN"))
        assertTrue(p.sameConnection(providerFixture()))
        val setup = providerFixture()
        assertEquals(setup, Profile.decode(setup.encode()))
        assertFalse(setup.toString().contains(key(1)))
        assertEquals(networkOptions(Profile(), catalog), networkOptions(setup, catalog))
    }

    @Test fun directoryFilterAndRevertToFile() {
        val good = JSONObject().put("server_name","NL-FREE#8").put("hostname","node.protonvpn.net")
            .put("city","Amsterdam").put("wgpubkey",key(3)).put("ips",JSONArray(listOf("192.0.2.15")))
            .put("free",true).put("vpn","wireguard")
        val rows = JSONArray().put(good)
        for ((k,v) in mapOf("free" to false, "tor" to true, "secure_core" to true, "wgpubkey" to key(0),
            "hostname" to "evilprotonvpn.net", "vpn" to "openvpn", "ips" to JSONArray(listOf("169.254.2.4")))) {
            val bad = JSONObject(good.toString()).put("server_name","PL-FREE#9").put(k,v)
            rows.put(bad)
        }
        val server = protonDirectory(JSONObject().put("servers", rows).toString()).single()
        val account = ProtonAccount.parse(sample)
        assertEquals("NL",server.country)
        assertSame(account,account.select(account.peer))
        assertEquals(account,account.select(server).select(account.peer))
        val checked = mapOf(account.select(account.peer) to "OK")
        assertEquals("OK",checked[account])
        assertEquals(account,account.select(server).select(null))
        val selected = providerFixture().copy(proton = account.select(server))
        assertEquals(selected, Profile.decode(selected.encode()))
    }

    @Test fun serviceDnsAndFallbackAreIndependent() {
        val p = providerFixture().foreignProton()
        assertFalse(p.usesServer())
        assertTrue(p.usesProton() && p.usesWarp())
        assertTrue(listOf("youtube","telegram").all { p.route(catalog.byId.getValue(it)) == Route.DPI })
        val config = JSONObject(networkOptions(p, catalog))
        val servers = config.getJSONObject("dns").getJSONArray("servers")
        assertTrue(servers.toString().contains("proton-doh"))
        assertFalse(servers.toString().contains("private-doh"))
        assertEquals("warp", config.getJSONArray("endpoints").getJSONObject(0).getString("detour"))
        val missing = JSONObject(networkOptions(p.copy(warp = null), catalog))
        assertFalse(missing.has("endpoints"))
        assertTrue(missing.getJSONObject("dns").getJSONArray("rules").toString().contains("REFUSED"))
        assertTrue(missing.getJSONObject("route").getJSONArray("rules").toString().contains("reject"))
        assertFalse(p.sameConnection(p.copy(warp = null)))
    }

    @Test fun fullTunnelOnlyUsesSelectedProvider() {
        val setup = providerFixture()
        for (preset in listOf(Preset.WARP,Preset.PROTON)) {
            val p = setup.copy(preset = preset)
            val config = JSONObject(networkOptions(p,catalog))
            assertEquals(p.fullRoute!!.tag,config.getJSONObject("route").getString("final"))
            assertEquals(p.fullRoute!!.dns,config.getJSONObject("dns").getString("final"))
            assertFalse(config.toString().contains("vless"))
            assertEquals(preset == Preset.PROTON,config.has("endpoints"))
            assertTrue(runCatching { networkOptions(p.copy(warp = null),catalog) }.isFailure)
        }
    }

    @Test fun additionalNetworkFixtures() {
        val p = providerFixture()
        val dir = File("build/engine-fixtures").apply { mkdirs() }
        val options = listOf(p.copy(preset = Preset.WARP), p.copy(preset = Preset.PROTON),
            p.foreignProton().copy(custom = mapOf("example.net" to Route.WARP)),
            p.copy(preset = Preset.CUSTOM, routes = mapOf("telegram" to Route.WARP, "youtube" to Route.PROTON)))
        for ((i, example) in options.withIndex()) File(dir, "${i+12}.json").writeText(networkOptions(example,catalog))
        File(dir,"16.json").writeText(providerOptions(p.warp!!,p.proton))
    }
}
