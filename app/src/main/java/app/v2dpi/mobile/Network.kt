package app.v2dpi.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

fun loadCatalog(context: Context) = context.assets.open("domains.json").bufferedReader().use {
    Catalog(it.readText())
}

private fun obj(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().also {
    for ((key, value) in pairs) it.put(key, if (value is Collection<*>) JSONArray(value) else value)
}

const val TUN_ADDRESS = "172.30.0.1"
const val TUN_DNS = "172.30.0.2"
const val TUN_MTU = 1400

// Skip only the measured edge groups and a slow preflight. The player
// chooses and authenticates its own fallback. Never pin a CDN address.
private const val UNRESPONSIVE_EDGES =
    """^rr?[0-9]{1,2}---sn-(aj5go5-(5i|53|5p)|aj5goc-(5j|5x)|5go7yner|5goeen7y)\.googlevideo\.com$"""
private const val VIDEO_REDIRECTOR = """^redirector\.googlevideo\.com$"""

fun networkOptions(profile: Profile, catalog: Catalog): String {
    val upstream = profile.resolver
    fun dns(tag: String) = obj(
        "type" to "https", "tag" to tag, "server" to upstream.address,
        "tls" to obj("enabled" to true, "server_name" to upstream.tlsName),
    )

    val servers = JSONArray().put(dns("doh"))
    val outbounds = JSONArray().put(obj("type" to "direct", "tag" to "direct"))
        .put(obj("type" to "mobile", "tag" to "dpi"))
    if (profile.usesServer()) {
        val server = requireNotNull(profile.server)
        servers.put(dns("private-doh").put("detour", "vless"))
        outbounds.put(server.outbound())
    }

    val rules = JSONArray()
    rules.put(obj("port" to 53, "action" to "hijack-dns"))
    // Keep printers and local devices reachable even in the full VLESS profile.
    rules.put(obj("ip_is_private" to true, "action" to "route", "outbound" to "direct"))
    val dnsRules = JSONArray()
    dnsRules.put(obj(
        "query_type" to listOf("AAAA", "HTTPS", "SVCB"),
        "action" to "predefined", "rcode" to "NOERROR",
    ))

    fun addSites(route: Route, sites: List<String>, custom: Boolean = false) {
        if (sites.isEmpty()) return
        fun siteRule() = obj("domain_suffix" to sites)
        if (custom || route == Route.VLESS) {
            dnsRules.put(siteRule().put("action", "route")
                .put("server", if (route == Route.VLESS) "private-doh" else "doh"))
        }
        if (route == Route.DPI) {
            rules.put(siteRule().put("network", "udp").put("port", 443)
                .put("action", "reject").put("no_drop", true))
            rules.put(siteRule().put("network", "tcp").put("port", 443)
                .put("action", "route").put("outbound", "dpi"))
            // A more specific custom rule must override the parent for all ports.
            if (custom) rules.put(siteRule().put("action", "route").put("outbound", "direct"))
        } else {
            rules.put(siteRule().put("action", "route")
                .put("outbound", if (route == Route.VLESS) "vless" else "direct"))
        }
    }

    if (!profile.allVless) {
        rules.put(obj("port" to listOf(80, 443), "action" to "sniff", "timeout" to "300ms"))
        if (profile.preset == Preset.CUSTOM) profile.custom.entries.sortedByDescending { it.key.length }.forEach { (domain, mode) ->
            addSites(mode, listOf(domain), custom = true)
        }
        val groups = catalog.services.groupBy(profile::route)
        for (route in listOf(Route.VLESS, Route.DPI)) {
            val services = groups[route].orEmpty()
            if (route == Route.DPI) {
                // Site-specific direct connections come after user overrides. In
                // particular, they never override a VLESS rule for this service.
                val exceptions = services.flatMap { it.directInDpi }
                if (exceptions.isNotEmpty())
                    rules.put(obj("domain" to exceptions, "action" to "route", "outbound" to "direct"))
                if (services.any { it.id == "youtube" }) {
                    val skipped = listOf(UNRESPONSIVE_EDGES, VIDEO_REDIRECTOR)
                    dnsRules.put(obj("domain_regex" to skipped,
                        "action" to "predefined", "rcode" to "NXDOMAIN"))
                    rules.put(obj("domain_regex" to skipped,
                        "port" to 443, "action" to "reject", "no_drop" to true))
                }
            }
            addSites(route, services.flatMap { it.domains }.distinct())
            if (route == Route.VLESS) {
                val ranges = services.flatMap { it.networks }
                if (ranges.isNotEmpty()) rules.put(obj("ip_cidr" to ranges, "action" to "route", "outbound" to "vless"))
            }
        }
    }

    val network = obj(
        "log" to obj("disabled" to true),
        "dns" to obj(
            "servers" to servers, "rules" to dnsRules, "strategy" to "ipv4_only",
            "final" to if (profile.allVless) "private-doh" else "doh",
            "reverse_mapping" to !profile.allVless,
        ),
        "inbounds" to JSONArray().put(obj(
            "type" to "tun", "tag" to "in", "stack" to "gvisor",
            "address" to listOf("$TUN_ADDRESS/30"), "mtu" to TUN_MTU,
        )),
        "outbounds" to outbounds,
        "route" to obj(
            "auto_detect_interface" to true, "default_domain_resolver" to "doh",
            "rules" to rules, "final" to if (profile.allVless) "vless" else "direct",
        )
    )
    return network.toString().also { require(it.toByteArray().size < 256 * 1024) }
}
