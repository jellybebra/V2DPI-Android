package app.v2dpi.mobile

import org.json.JSONArray
import org.json.JSONObject

private fun obj(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().also {
    for ((key, value) in pairs) it.put(key, if (value is Collection<*>) JSONArray(value) else value)
}

const val TUN_ADDRESS = "172.30.0.1"
const val TUN_DNS = "172.30.0.2"
const val TUN_MTU = 1400

fun networkOptions(settings: Profile, catalog: Catalog): String {
    val profile = settings.withCatalog(catalog)
    val full = profile.fullRoute
    if (full != null) require(profile.configured(full))
    val upstream = profile.resolver
    fun dns(tag: String, resolver: Resolver = upstream) = obj(
        "type" to "https", "tag" to tag, "server" to resolver.address,
        "tls" to obj("enabled" to true, "server_name" to resolver.tlsName),
    )

    val servers = JSONArray().put(dns("doh"))
    val mobile = obj("type" to "mobile", "tag" to "dpi")
    val outbounds = JSONArray().put(obj("type" to "direct", "tag" to "direct")).put(mobile)
    if (profile.usesServer()) {
        val server = requireNotNull(profile.server)
        servers.put(dns("private-doh").put("detour", "vless"))
        if (profile.library.automatic) {
            val tags = profile.library.order.mapIndexed { i, member ->
                "member-$i".also { outbounds.put(member.outbound().put("tag", it)) }
            }
            outbounds.put(obj("type" to "priority", "tag" to "vless", "outbounds" to tags))
        } else outbounds.put(server.outbound())
    }

    if (profile.usesWarp()) {
        outbounds.put(requireNotNull(profile.warp).outbound())
        if (profile.requested(Route.WARP)) servers.put(dns(Route.WARP.dns).put("detour", "warp"))
        if (profile.usesProton()) servers.put(dns(Route.PROTON.dns).put("detour", "proton"))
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

    fun addSites(route: Route, sites: List<String>, custom: Boolean = false, exact: Boolean = false) {
        if (sites.isEmpty()) return
        fun siteRule() = obj((if (exact) "domain" else "domain_suffix") to sites)
        if (route.tunnel && !profile.configured(route)) {
            // Keep the tunnel usable without a server. Never resolve a private name
            // through the direct resolver or fall through on cached TLS connections.
            dnsRules.put(siteRule().put("action", "predefined").put("rcode", "REFUSED"))
            rules.put(siteRule().put("action", "reject").put("no_drop", true))
            return
        }
        if (custom || route.tunnel) {
            dnsRules.put(siteRule().put("action", "route")
                .put("server", route.dns))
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
                .put("outbound", route.tag))
        }
    }

    // Service lookups stay below user overrides and VLESS lookups. Each hint is
    // a fixed public EDNS prefix, never the device's IP or the local network.
    fun tuneSites(services: List<Service>) {
        val active = services.map { it.id }.toSet()
        if ("instagram" in active && catalog.metaDirect.isNotEmpty())
            dnsRules.put(obj("domain" to catalog.metaDirect, "action" to "route", "server" to "doh"))
        if ("discord" in active) {
            servers.put(dns("discord-doh").put("type", "ordered-https"))
            dnsRules.put(obj("domain" to listOf("discord.com", "cdn.prod.website-files.com"), "query_type" to "A",
                "action" to "route", "server" to "discord-doh"))
        }
        if (upstream == Resolver.CLOUDFLARE) return
        val alternate = if (upstream == Resolver.AUTO) "google" else "doh"
        var used = false
        fun query(key: String, hosts: List<String>, hint: String?, tag: String): JSONObject {
            used = true
            return obj(key to hosts, "query_type" to "A", "action" to "evaluate",
                "server" to alternate, "tag" to tag, "timeout" to "1100ms").also {
                if (hint != null) it.put("client_subnet", hint)
            }
        }
        // Return a complete secure DNS reply. If no candidate matched, the
        // normal resolver still handles this name. Tags isolate the lookups.
        fun choose(host: String, hints: List<String?>, networks: List<String>) {
            hints.forEachIndexed { index, hint ->
                val tag = "$host-$index"
                dnsRules.put(query("domain", listOf(host), hint, tag))
                dnsRules.put(obj("match_response" to tag, "ip_cidr" to networks, "action" to "respond"))
            }
        }
        fun regional(key: String, hosts: List<String>, hint: String, tag: String) {
            if (hosts.isEmpty()) return
            dnsRules.put(query(key, hosts, hint, tag))
            dnsRules.put(obj("match_response" to tag, "ip_accept_any" to true, "action" to "respond"))
        }
        if ("discord" in active) {
            choose("cdn.localizeapi.com", listOf(null, "77.88.8.0/24"),
                listOf("8.47.69.5/32", "8.6.112.5/32"))
        }
        if ("twitter" in active) {
            choose("abs.twimg.com", listOf("1.1.1.0/24", "208.67.222.0/24", "0.0.0.0/0"),
                listOf("199.232.0.0/16", "151.101.0.0/16"))
        }
        if ("soundcloud" in active)
            regional("domain", listOf("m.soundcloud.com"), "9.9.9.0/24", "soundcloud")
        val meta = services.filter { it.id == "facebook" || it.id == "instagram" }.flatMap { it.domains }
        regional("domain_suffix", meta, "208.67.222.0/24", "meta")
        if (used && upstream == Resolver.AUTO) servers.put(dns(alternate, Resolver.GOOGLE))
    }

    if (full == null) {
        rules.put(obj("port" to listOf(80, 443), "action" to "sniff", "timeout" to "300ms"))
        if (profile.preset == Preset.CUSTOM) profile.custom.entries.sortedByDescending { it.key.length }.forEach { (domain, mode) ->
            addSites(mode, listOf(domain), custom = true)
        }
        val groups = catalog.services.groupBy(profile::route)
        for (route in listOf(Route.VLESS, Route.WARP, Route.PROTON, Route.DPI)) {
            val services = groups[route].orEmpty()
            if (route == Route.DPI) {
                tuneSites(services)
                // The normal service domain also serves www with its original
                // certificate. Only use it for the two endpoints that stalled.
                if (services.any { it.id == "linkedin" }) {
                    rules.put(obj("type" to "logical", "mode" to "and", "rules" to listOf(
                        obj("domain" to listOf("www.linkedin.com"), "network" to "tcp",
                            "port" to 443, "protocol" to "tls"),
                        obj("ip_cidr" to listOf("104.18.41.41/32", "172.64.146.215/32")),
                    ), "action" to "route", "outbound" to "dpi", "override_address" to "linkedin.com"))
                }
                if (services.any { it.id == "telegram" && it.networks.isNotEmpty() }) {
                    rules.put(obj("domain" to listOf("telegram.org", "t.me", "core.telegram.org"),
                        "network" to "tcp", "port" to 443, "action" to "route", "outbound" to "telegram-ws"))
                }
                // Site-specific direct connections come after user overrides. In
                // particular, they never override a VLESS rule for this service.
                val exceptions = services.flatMap { it.directInDpi }
                if (exceptions.isNotEmpty())
                    rules.put(obj("domain" to exceptions, "action" to "route", "outbound" to "direct"))
                if (services.any { it.id == "youtube" }) {
                    // The player's exact DNS/TCP exceptions take priority over a regional
                    // group. Preserve local custom rules and all non-DPI routes above.
                    val caches = catalog.youtube
                    // Only the built-in profile can try a second TCP endpoint. A
                    // custom route may intentionally isolate either of the two.
                    if (profile.preset == Preset.BUILTIN && caches.tcpFallback.isNotEmpty())
                        mobile.put("youtube_tcp_fallback", JSONArray(caches.tcpFallback))
                    if (caches.regionalTcp.isNotEmpty()) {
                        dnsRules.put(obj("domain" to caches.regionalTcp, "action" to "route", "server" to "doh"))
                        addSites(Route.DPI, caches.regionalTcp, exact = true)
                    }
                    val skipped = caches.blocked + caches.probes
                    fun exclude(key: String, names: List<String>) {
                        if (names.isEmpty()) return
                        dnsRules.put(obj(key to names, "action" to "predefined", "rcode" to "NXDOMAIN"))
                        rules.put(obj(key to names, "port" to 443, "action" to "reject", "no_drop" to true))
                    }
                    exclude("domain", skipped)
                    // Explicit exclusions and probes still win. For the other
                    // numbered caches allow DNS + TCP while leaving UDP closed.
                    if (caches.tcpPatterns.isNotEmpty()) {
                        dnsRules.put(obj("domain_regex" to caches.tcpPatterns, "action" to "route", "server" to "doh"))
                        rules.put(obj("domain_regex" to caches.tcpPatterns, "network" to "tcp", "port" to 443,
                            "action" to "route", "outbound" to "dpi"))
                    }
                    exclude("domain_regex", caches.patterns)
                    if (profile.preset == Preset.BUILTIN && caches.quicPeers.isNotEmpty()) {
                        mobile.put("youtube_quic", true)
                        // A connected socket binds the entire flow to this single peer.
                        for ((host, address) in caches.quicPeers) {
                            rules.put(obj("type" to "logical", "mode" to "and", "rules" to listOf(
                                obj("domain" to listOf(host), "protocol" to "quic", "network" to "udp", "port" to 443),
                                obj("ip_cidr" to listOf("$address/32")),
                            ), "udp_connect" to true, "action" to "route", "outbound" to "dpi"))
                        }
                    }
                }
            }
            // Only the storefront needs different TCP pacing. Game downloads,
            // Steam clients and WebSocket traffic keep the normal direct route.
            val storefront = services.firstOrNull { it.id == "steam" && route == Route.DPI }
            if (storefront != null) addSites(route, listOf("store.steampowered.com"), exact = true)
            val (exact, suffix) = services.filterNot { it == storefront }.partition { it.exact }
            addSites(route, exact.flatMap { it.domains }.distinct(), exact = true)
            addSites(route, suffix.flatMap { it.domains }.distinct())
            if (route == Route.DPI) {
                val networks = services.firstOrNull { it.id == "telegram" }?.networks.orEmpty()
                if (networks.isNotEmpty()) {
                    val telegram = obj("type" to "telegram-ws", "tag" to "telegram-ws")
                    profile.telegramTunnel?.let { telegram.put("fallback", it.tag) }
                    outbounds.put(telegram)
                    rules.put(obj("ip_cidr" to networks, "port" to listOf(80, 443, 5222),
                        "network" to "tcp", "action" to "route", "outbound" to "telegram-ws"))
                }
            }
            if (route.tunnel) {
                val ranges = services.flatMap { it.networks }
                if (ranges.isNotEmpty()) {
                    rules.put(if (!profile.configured(route))
                        obj("ip_cidr" to ranges, "action" to "reject", "no_drop" to true)
                    else obj("ip_cidr" to ranges, "action" to "route", "outbound" to route.tag))
                }
            }
        }
    }

    val network = obj(
        "log" to obj("disabled" to true),
        "dns" to obj(
            "servers" to servers, "rules" to dnsRules, "strategy" to "ipv4_only",
            "final" to (full?.dns ?: "doh"),
            "reverse_mapping" to (full == null),
        ),
        "inbounds" to JSONArray().put(obj(
            "type" to "tun", "tag" to "in", "stack" to "gvisor",
            "address" to listOf("$TUN_ADDRESS/30"), "mtu" to TUN_MTU,
        )),
        "outbounds" to outbounds,
        "route" to obj(
            "auto_detect_interface" to true, "default_domain_resolver" to "doh",
            "rules" to rules, "final" to (full?.tag ?: "direct"),
        )
    )
    if (profile.usesProton()) network.put("endpoints", JSONArray().put(requireNotNull(profile.proton).endpoint()))
    return network.toString().also { require(it.toByteArray().size < 256 * 1024) }
}

// A separate short-lived engine, no TUN and no listeners. It uses the same
// DNS, TLS and VLESS implementation as the running profile.
fun probeOptions(nodes: List<Server>, resolver: Resolver): String {
    require(nodes.size in 1..ServerLibrary.MAX_AUTO)
    val outputs = JSONArray().put(obj("type" to "direct", "tag" to "direct"))
    nodes.forEachIndexed { i, server -> outputs.put(server.outbound().put("tag", "member-$i")) }
    return obj(
        "log" to obj("disabled" to true),
        "dns" to obj("servers" to listOf(obj("type" to "https", "tag" to "doh", "server" to resolver.address,
            "tls" to obj("enabled" to true, "server_name" to resolver.tlsName))),
            "strategy" to "ipv4_only", "final" to "doh"),
        "outbounds" to outputs,
        "route" to obj("auto_detect_interface" to true, "default_domain_resolver" to "doh", "final" to "direct"),
    ).toString()
}

// Short-lived WARP or nested Proton check. The original interface and other
// saved credentials are not included. Running peers are checked in-place.
fun providerOptions(warp: WarpAccount, proton: ProtonAccount?): String {
    val config = obj(
        "log" to obj("disabled" to true),
        "dns" to obj("servers" to listOf(obj("type" to "https", "tag" to "doh", "server" to "1.1.1.1",
            "tls" to obj("enabled" to true, "server_name" to "cloudflare-dns.com"))),
            "strategy" to "ipv4_only", "final" to "doh"),
        "outbounds" to listOf(obj("type" to "direct", "tag" to "direct"), warp.outbound()),
        "route" to obj("auto_detect_interface" to true, "default_domain_resolver" to "doh", "final" to "direct"),
    )
    if (proton != null) config.put("endpoints", JSONArray().put(proton.endpoint()))
    return config.toString()
}
