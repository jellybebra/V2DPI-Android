package app.v2dpi.mobile

enum class Health { WAIT, HTTPS, DNS, OK }

data class Probe(val millis: Int, val health: Health, val at: Long) {
    val label get() = when (health) {
        Health.OK -> "$millis мс"
        Health.HTTPS -> "Нет ответа"
        Health.DNS -> "$millis мс · нет UDP"
        Health.WAIT -> "Проверка…"
    }
    companion object {
        fun parse(text: String, now: Long): Probe {
            val millis = text.substringBefore(':').toInt()
            val health = Health.valueOf(text.substringAfter(':').uppercase())
            require(millis in 0..60000 && (millis > 0) == (health == Health.OK || health == Health.DNS))
            return Probe(millis, health, now)
        }
    }
}

data class PoolMember(val id: String, val name: String)
fun ServerLibrary.labels() = if (automatic) order.map { PoolMember(it.id, it.name) } else emptyList()

data class ServerEvent(val at: Long, val name: String, val reason: String)
data class PoolState(
    val active: String? = null,
    val checked: Long = 0,
    val results: Map<String, Probe> = emptyMap(),
    val events: List<ServerEvent> = emptyList(),
) {
    // The engine sends indices into the exact list used to start this session.
    // No URLs, destinations or request contents enter the status pipe.
    fun receive(line: String, members: List<PoolMember>, now: Long): PoolState {
        val fields = line.split(' ')
        require(fields.size == members.size + 2 && fields.first() == "POOL")
        val n = fields[1].toInt()
        require(n in -1..members.size)
        if (n == -1) {
            val changed = ServerEvent(now, "Смена сети", "Повторная проверка серверов")
            return PoolState(events = listOf(changed) + events.take(31))
        }
        val current = members.getOrNull(n - 1)
        val previous = members.indexOfFirst { it.id == active }
        val checks = members.mapIndexed { i, member -> member.id to Probe.parse(fields[i + 2], now) }.toMap()
        val failedTwice = active != null && listOf(results[active], checks[active]).all {
            it?.health == Health.HTTPS || it?.health == Health.DNS
        }
        val reason = when {
            checked != 0L && current?.id == active -> null
            current == null -> "Все серверы недоступны"
            checked == 0L && n == 1 -> "Первый по приоритету"
            checked == 0L -> "Первый доступный резерв"
            active == null -> "Связь восстановлена"
            n - 1 < previous && !failedTwice -> "Минута стабильной работы"
            else -> "Две неудачные проверки подряд"
        }
        val event = reason?.let { ServerEvent(now, current?.name ?: "Нет связи с VLESS", it) }
        return PoolState(current?.id, now, checks,
            if (event == null) events else listOf(event) + events.take(31))
    }
}
