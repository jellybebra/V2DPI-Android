package app.v2dpi.mobile

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Keep the exact choice while the provider is registering. No Activity, key or
// permission token is captured in this request, and it is never exported.
internal sealed class WarpTarget(val mode: Route = Route.WARP) {
    data object Setup : WarpTarget()
    data object Telegram : WarpTarget()
    class Full(mode: Route = Route.WARP) : WarpTarget(mode)
    class Rule(val service: Service, mode: Route = Route.WARP) : WarpTarget(mode)
    class Domain(val previous: String, val name: String, mode: Route = Route.WARP) : WarpTarget(mode)

    init { require(mode == Route.WARP || mode == Route.PROTON) }

    fun applyTo(p: Profile): Profile {
        require(p.configured(mode))
        return when (this) {
            Setup -> p
            Telegram -> p.copy(telegramFallback = Route.WARP).also {
                if (it.telegramTunnel != Route.WARP) throw LinkError("Основной маршрут Telegram изменился.")
            }
            is Full -> p.copy(preset = if (mode == Route.PROTON) Preset.PROTON else Preset.WARP)
            is Rule -> p.withServiceRoute(service, mode)
            is Domain -> {
                require(domain(name) == name && (previous.isEmpty() || previous in p.custom))
                require(name == previous || name !in p.custom)
                require(previous.isNotEmpty() || p.custom.size < Profile.CUSTOM_LIMIT)
                p.copy(custom = (p.custom - previous) + (name to mode), preset = Preset.CUSTOM)
            }
        }
    }
}

internal fun Profile.withServiceRoute(service: Service, mode: Route): Profile =
    copy(preset = Preset.CUSTOM,
        routes = if (service.default == mode) routes - service.id else routes + (service.id to mode))

internal fun Profile.needsWarp(mode: Route) =
    !configured(Route.WARP) && (mode == Route.WARP || (mode == Route.PROTON && proton != null))

internal enum class WarpStep { Consent, Working, Failed, Applied }
internal data class WarpSetup(val target: WarpTarget, val step: WarpStep,
                             val startVpn: Boolean = false, val problem: String? = null)

// Saving the resumable registration is not a route change. Verify MASQUE in
// isolation, then publish the device and the requested route in one commit.
internal suspend fun activateWarp(
    initial: Profile, target: WarpTarget, consented: Boolean,
    enroll: suspend (WarpAccount?) -> WarpAccount,
    checkTunnel: suspend (WarpAccount) -> ExitCheck,
    commit: suspend ((Profile) -> Profile) -> Unit,
) {
    currentCoroutineContext().ensureActive()
    val pending = initial.warp ?: withContext(NonCancellable) {
        // Once the user accepts, keep the bounded POST and its receipt together
        // even if the screen is closed before the response reaches the UI.
        check(consented)
        val account = enroll(null)
        check(!account.ready)
        commit { p ->
            check(p.warp == null)
            p.copy(warp = account)
        }
        account
    }
    currentCoroutineContext().ensureActive()
    val device = if (pending.ready) pending else enroll(pending)
    check(device.ready)
    if (!pending.ready && !checkTunnel(device).passed(Route.WARP))
        throw LinkError("Нет ответа через WARP. Маршрут не изменён.")
    currentCoroutineContext().ensureActive()
    commit { p ->
        // Never undo a more recent selection made while registration was in flight.
        if (p.warp != pending || (target != WarpTarget.Setup &&
            (p.preset != initial.preset || p.routes != initial.routes || p.custom != initial.custom ||
             p.telegramFallback != initial.telegramFallback ||
             (target.mode == Route.PROTON && p.proton != initial.proton))))
            throw LinkError("Маршруты изменились. Выберите нужный маршрут ещё раз.")
        target.applyTo(p.copy(warp = device))
    }
}
