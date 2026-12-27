package app.v2dpi.mobile

enum class TelegramResult(val label: String) {
    TRYING("Подключение…"), REPLY("Получен ответ"),
    FAILED("Ошибка подключения"), CLOSED("Закрыто без ответа")
}

data class TelegramEvent(
    val id: Long, val at: Long, val route: Route, val reason: String, val result: TelegramResult,
) {
    companion object {
        fun recent(events: List<TelegramEvent>): List<TelegramEvent> = events.distinctBy {
            // Parallel sockets often complete in one burst. Keep different
            // outcomes and causes visible even if the timestamps match.
            listOf(it.at / 1000, it.route, it.reason, it.result)
        }

        fun receive(previous: List<TelegramEvent>, line: String, now: Long): List<TelegramEvent> {
            val fields = line.split(' ')
            if (fields.size != 5 || fields[0] != "TELEGRAM") return previous
            val id = fields[1].toLongOrNull()?.takeIf { it > 0 } ?: return previous
            val route = when (fields[2]) {
                "warp" -> Route.WARP
                "vless" -> Route.VLESS
                else -> return previous
            }
            val reason = when (fields[3]) {
                "timeout" -> "Нет прямого ответа за 0,8 с"
                "refused" -> "Сбой прямого подключения"
                "media_timeout" -> "Файлы · Нет прямого ответа за 0,8 с"
                "media_closed" -> if (route == Route.WARP) "Файлы · WebSocket закрылся дважды" else return previous
                "media_retries" -> if (route == Route.WARP) "Файлы · Два обрыва после ответа" else return previous
                "media_active" -> if (route == Route.WARP) "Файлы · Недавняя загрузка через WARP" else return previous
                "media_short_replies" -> if (route == Route.WARP) "Файлы · Пауза 3 с после коротких ответов" else return previous
                "media_stalled" -> if (route == Route.WARP) "Файлы · Загрузка прервалась на 3 с" else return previous
                "media_silent" -> if (route == Route.WARP) "Файлы · WebSocket не ответил за 3 с" else return previous
                "media_refused" -> "Файлы · Сбой прямого подключения"
                else -> return previous
            }
            val result = TelegramResult.entries.find { it.name.equals(fields[4], ignoreCase = true) } ?: return previous
            // A reply updates its own attempt even if another socket opened
            // first. Keep only the current VPN session in memory.
            val index = previous.indexOfFirst { it.id == id }
            if (index >= 0) return previous.mapIndexed { i, event ->
                if (i == index && event.route == route && event.reason == reason &&
                    event.result == TelegramResult.TRYING) event.copy(result = result) else event
            }
            if (result != TelegramResult.TRYING && previous.size >= 8) return previous
            return listOf(TelegramEvent(id, now, route, reason, result)) + previous.take(7)
        }
    }
}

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
