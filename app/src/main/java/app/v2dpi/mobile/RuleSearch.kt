package app.v2dpi.mobile

internal data class RuleMatch(
    val title: String,
    val route: Route,
    val serviceId: String? = null,
    val matchedDomain: String? = null,
)

internal class RuleSearch(catalog: Catalog, profile: Profile, query: String) {
    val all = buildList {
        val term = query.trim().lowercase()
        val host = domain(term) ?: term
        if (profile.preset == Preset.CUSTOM) {
            for ((name, route) in profile.custom) {
                if (host in name) add(RuleMatch(name, route))
            }
        }
        for (service in catalog.services) {
            val match = if (host.isEmpty()) null else service.domains.firstOrNull { host in it }
            if (match != null || service.title.contains(term, ignoreCase = true)) {
                add(RuleMatch(service.title, profile.route(service), service.id, match))
            }
        }
    }
    val pending = all.filterNot { profile.configured(it.route) }
}
