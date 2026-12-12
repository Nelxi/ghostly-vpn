package app.ghostly.core.sub

import app.ghostly.i18n.tr

/**
 * Turns a subscription download failure into a short Russian reason for the user. Platform
 * exceptions (UnknownHost, timeouts, TLS) arrive in English and name Java classes; they are
 * matched by class name and message text, since common code can't see the JVM/Darwin types.
 */
object FetchErrors {

    private val httpStatus = Regex("""^HTTP (\d{3})(?::\s*(.*))?$""")

    private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(5)

    /** Summarize only after every route failed. Do not retain response bodies or platform messages. */
    internal fun combine(errors: List<Throwable>): SubscriptionException {
        val codes = mutableSetOf<Int>()
        val other = mutableSetOf<String>()
        for (failure in errors) {
            val error = causes(failure).filterIsInstance<SubscriptionException>().firstOrNull()
            if (error != null) {
                val code = httpStatus.matchEntire(error.message.orEmpty().trim())?.groupValues?.get(1)?.toInt()
                if (code != null) {
                    codes += code
                    continue
                }
                // A local, explicit refusal is authoritative, not an empty mirror response.
                if (error.definitive) return error
                other += tr("В подписке нет поддерживаемых серверов").replaceFirstChar { it.lowercase() }
            } else {
                other += describe(failure)
            }
        }
        val ordered = codes.sortedWith(compareBy<Int> { it !in 400..499 }.thenBy { it })
        val reasons = ordered.mapNotNull { http("HTTP $it") } + other.sorted()
        val summary = reasons.distinct().joinToString("; ")
        return SubscriptionException(
            ordered.firstOrNull()?.let { "HTTP $it" } ?: summary,
            definitive = ordered.any { it in 400..499 },
            summary = summary,
        )
    }

    fun describe(e: Throwable): String {
        val chain = causes(e).toList()
        chain.filterIsInstance<SubscriptionException>().firstNotNullOfOrNull { it.summary }?.let { return it }
        val text = chain.joinToString(" ") { "${it::class.simpleName} ${it.message.orEmpty()}" }.lowercase()
        (chain.firstOrNull { it is SubscriptionException } as? SubscriptionException)?.message?.let { msg ->
            http(msg)?.let { return it }
            if (msg.any { it in 'а'..'я' || it in 'А'..'Я' }) return msg.replaceFirstChar { it.lowercase() }
        }
        return when {
            "offline" in text || "network is unreachable" in text || "not connected to the internet" in text ->
                tr("нет подключения к интернету")
            "unknownhost" in text || "unable to resolve host" in text || "no address associated" in text ||
                "hostname could not be found" in text || "nodename nor servname" in text ->
                tr("не удаётся найти сервер подписки. Проверь интернет; если адрес блокируют, обнови с включённым VPN")
            "timeout" in text || "timed out" in text ->
                tr("сервер подписки не ответил вовремя, попробуй ещё раз")
            "ssl" in text || "certificate" in text || "certpath" in text || "trust anchor" in text || "handshake" in text ->
                tr("не удалось установить защищённое соединение с сервером подписки")
            "refused" in text || "connectexception" in text || "failed to connect" in text || "connection reset" in text ||
                "could not connect" in text || "unreachable" in text ->
                tr("сервер подписки недоступен, попробуй позже")
            else -> tr("не удалось загрузить подписку")
        }
    }

    /** Legacy standalone errors may contain a hint. Aggregated failures only pass the status. */
    private fun http(msg: String): String? {
        val m = httpStatus.matchEntire(msg.trim()) ?: return null
        val code = m.groupValues[1].toInt()
        val reason = when (code) {
            401, 403 -> tr("доступ к подписке закрыт: она могла закончиться или превышен лимит устройств")
            404, 410 -> tr("подписка не найдена: ссылка устарела или подписку удалили")
            429 -> tr("слишком много запросов к серверу подписки, попробуй позже")
            in 500..599 -> tr("сервер подписки временно не работает (ошибка {0})", code)
            else -> tr("сервер подписки ответил ошибкой {0}", code)
        }
        val hint = m.groupValues[2].trim().takeIf { it.isNotEmpty() && it.lowercase().trimEnd('.') !in STATUS_PHRASES }
        return if (hint != null) tr("{0}. Сообщение провайдера: {1}", reason, hint) else reason
    }

    /** Bodies that only repeat the status line add nothing to the reason above. */
    private val STATUS_PHRASES = setOf(
        "not found", "forbidden", "unauthorized", "gone", "too many requests", "internal server error",
        "bad gateway", "service unavailable", "gateway timeout", "error", "404 not found", "403 forbidden",
        "502 bad gateway", "503 service unavailable", "504 gateway timeout", "500 internal server error",
    )
}
