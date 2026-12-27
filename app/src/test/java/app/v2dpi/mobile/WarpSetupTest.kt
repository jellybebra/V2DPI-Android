package app.v2dpi.mobile

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WarpSetupTest {
    private val pending = WarpAccount.read(JSONObject().put("ID", "test").put("Token", "test")
        .put("PrivateKey", "test").put("PublicKey", "test").toString(), false)
    private val device = requireNotNull(providerFixture().warp)
    private val reply = ExitCheck(240, "RU", true, true, 0)
    private val youtube = Service("youtube", "YouTube", listOf("youtube.com"), Route.DPI)

    private inner class Trial(var p: Profile = Profile()) {
        val steps = mutableListOf<String>()
        val commits = mutableListOf<Profile>()
        var failFinish = false
        var probe: () -> ExitCheck = { reply }

        fun activate(target: WarpTarget, consent: Boolean = true) = runBlocking {
            activateWarp(p, target, consent, { account ->
                if (account == null) {
                    steps += "register"
                    pending
                } else {
                    steps += "masque"
                    assertEquals(pending, p.warp)
                    assertEquals(pending, account)
                    if (failFinish) throw LinkError("offline")
                    device
                }
            }, {
                steps += "check"
                assertEquals(device, it)
                probe()
            }, { update ->
                p = update(p)
                commits += p
            })
        }
    }

    @Test fun noRegistrationBeforeConsent() {
        val run = Trial()
        assertThrows(IllegalStateException::class.java) { run.activate(WarpTarget.Full(), false) }
        assertTrue(run.steps.isEmpty())
        assertTrue(run.commits.isEmpty())
        assertEquals(Profile(), run.p)
    }

    @Test fun closingDuringRegistrationSavesReceiptButDoesNotActivateVpn() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<WarpAccount>()
        var saved = Profile()
        val operation = launch {
            activateWarp(saved, WarpTarget.Full(), true, { previous ->
                assertNull(previous)
                started.complete(Unit)
                response.await()
            }, { error("The cancelled request must not reach the tunnel check") }, { saved = it(saved) })
        }
        started.await()
        operation.cancel()
        response.complete(pending)
        operation.join()
        assertTrue(operation.isCancelled)
        assertEquals(Profile(warp = pending), saved)
    }

    @Test fun reserveDoesNotSwitchProfileOrTouchMainTelegramRoute() {
        val base = Profile(routes = mapOf("youtube" to Route.DIRECT), theme = Appearance.DARK)
        val run = Trial(base)
        run.activate(WarpTarget.Telegram)
        assertEquals(listOf("register", "masque", "check"), run.steps)
        assertEquals(2, run.commits.size)
        assertTrue(base.sameConnection(run.commits.first()))
        assertEquals(base.copy(warp = device, telegramFallback = Route.WARP), run.p)
        assertEquals(Route.WARP, run.p.telegramTunnel)
        assertNull(run.p.fullRoute)
        assertFalse(base.sameConnection(run.p))
        assertEquals(run.p, Profile.decode(run.p.encode()))
        run.activate(WarpTarget.Full(), false)
        assertEquals(Preset.WARP, run.p.preset)
        assertEquals(3, run.steps.size)
    }

    @Test fun interruptedEnrollmentReusesSameDeviceAfterRestart() {
        val run = Trial()
        run.failFinish = true
        assertThrows(LinkError::class.java) { run.activate(WarpTarget.Full()) }
        assertEquals(Profile(warp = pending), run.p)
        val resumed = Trial(Profile.decode(run.p.encode()))
        resumed.activate(WarpTarget.Full(), false)
        assertEquals(listOf("masque", "check"), resumed.steps)
        assertEquals(Profile(warp = device, preset = Preset.WARP), resumed.p)
    }

    @Test fun unverifiedConnectionNeverAppliesRoute() {
        for (invalid in listOf(reply.copy(ms = 0), reply.copy(warp = false))) {
            val run = Trial()
            run.probe = { invalid }
            assertThrows(LinkError::class.java) { run.activate(WarpTarget.Rule(youtube)) }
            assertEquals(Profile(warp = pending), run.p)
            assertFalse(run.p.usesWarp())
            assertEquals(Route.DPI, run.p.route(youtube))
            run.probe = { reply }
            run.activate(WarpTarget.Rule(youtube), false)
            assertEquals(1, run.steps.count { it == "register" })
            assertEquals(Preset.CUSTOM, run.p.preset)
            assertEquals(mapOf("youtube" to Route.WARP), run.p.routes)
        }
    }

    @Test fun staleResultCannotOverrideLaterRuleOrReviveDeletedAccount() {
        for (changed in listOf(Profile(), Profile(warp = pending, preset = Preset.CUSTOM,
            routes = mapOf("youtube" to Route.DIRECT)))) {
            val run = Trial()
            run.probe = { run.p = changed; reply }
            assertThrows(LinkError::class.java) { run.activate(WarpTarget.Full()) }
            assertEquals(changed, run.p)
        }
    }

    @Test fun domainUpdateKeepsUnrelatedSettings() {
        val base = Profile(custom = mapOf("old.example" to Route.DPI, "keep.example" to Route.DIRECT))
        val run = Trial(base)
        run.probe = { run.p = run.p.copy(theme = Appearance.DARK); reply }
        run.activate(WarpTarget.Domain("old.example", "new.example"))
        assertEquals(base.copy(warp = device, theme = Appearance.DARK, preset = Preset.CUSTOM, custom = mapOf(
            "new.example" to Route.WARP, "keep.example" to Route.DIRECT)), run.p)
        assertThrows(IllegalArgumentException::class.java) {
            run.activate(WarpTarget.Domain("", "keep.example"))
        }
        assertEquals(Route.DIRECT, run.p.custom["keep.example"])
    }

    @Test fun setupDoesNotActivateVpnAndProtonKeepsItsOwnRoute() {
        val base = providerFixture().copy(warp = null)
        assertTrue(base.needsWarp(Route.PROTON))
        assertFalse(Profile().needsWarp(Route.PROTON))
        assertFalse(base.needsWarp(Route.VLESS))
        val run = Trial(base)
        run.activate(WarpTarget.Setup)
        assertEquals(base.copy(warp = device), run.p)
        assertFalse(run.p.usesWarp())
        assertFalse(run.p.needsWarp(Route.WARP))
        run.activate(WarpTarget.Rule(youtube, Route.PROTON), false)
        assertEquals(Route.PROTON, run.p.route(youtube))
        run.activate(WarpTarget.Full(Route.PROTON), false)
        assertEquals(Preset.PROTON, run.p.preset)
        assertTrue(run.p.usesProton())
        assertTrue(run.p.usesWarp())
    }
}
