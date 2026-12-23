package app.ghostly.ui.screens

import app.ghostly.core.autoCandidateKind
import app.ghostly.core.exitCountryFlag
import app.ghostly.core.model.ExtraProxyKind
import app.ghostly.core.model.ExtraProxyMode
import app.ghostly.core.model.Server
import app.ghostly.core.vpn.ExtraSocksPhase
import app.ghostly.core.vpn.ExtraSocksReason
import app.ghostly.core.vpn.ExtraSocksStatus
import app.ghostly.i18n.tr

internal enum class PolicyTone { QUIET, GOOD, NOTICE, ERROR }
internal data class PolicyMessage(val text: String, val tone: PolicyTone = PolicyTone.QUIET)

/** A saved but currently unsupported policy must always remain switchable back to manual. */
internal fun canTogglePolicy(mode: ExtraProxyMode, unavailable: ExtraSocksReason?) =
    mode == ExtraProxyMode.FAILOVER || unavailable == null

internal fun policyReason(reason: ExtraSocksReason?): String = when (reason) {
    ExtraSocksReason.WINDOWS_XRAY_ONLY -> tr("Нужны Windows и ядро Xray.")
    ExtraSocksReason.SOCKS_ONLY -> tr("Выбери SOCKS5 вместо HTTP.")
    ExtraSocksReason.LOOPBACK_ONLY -> tr("Отключи доступ из локальной сети.")
    ExtraSocksReason.SELECT_SERVER -> tr("Выбери сервер в приложении")
    ExtraSocksReason.UNKNOWN_COUNTRY -> tr("Выбери сервер с известной страной выхода.")
    ExtraSocksReason.INVALID_AUTH -> tr("Проверь логин и пароль прокси.")
    ExtraSocksReason.INVALID_PORT -> tr("Укажи свободный порт от 1024 до 65535.")
    ExtraSocksReason.PORT_BUSY -> tr("Порт уже занят. Выбери другой.")
    ExtraSocksReason.UNSUPPORTED_CONFIG, null -> tr("Эта конфигурация не поддерживает смену сервера.")
}

internal fun policyStatus(
    enabled: Boolean, unavailable: ExtraSocksReason?, status: ExtraSocksStatus?,
): PolicyMessage {
    if (!enabled) return PolicyMessage(tr("Выключен"))
    if (unavailable != null) return PolicyMessage(policyReason(unavailable), PolicyTone.NOTICE)
    return when (status?.phase) {
        null, ExtraSocksPhase.WAITING -> PolicyMessage(tr("Ожидание запуска прокси"))
        ExtraSocksPhase.CHECKING -> PolicyMessage(tr("Проверяю доступность серверов…"))
        ExtraSocksPhase.ACTIVE -> status.serverName?.takeIf { it.isNotBlank() }?.let {
            PolicyMessage(tr("Сейчас через: {0}", it), PolicyTone.GOOD)
        } ?: PolicyMessage(tr("Ожидание запуска прокси"))
        ExtraSocksPhase.NO_CANDIDATES -> PolicyMessage(tr("Нет серверов этого типа в выбранной стране. Новые соединения закрыты."), PolicyTone.ERROR)
        ExtraSocksPhase.NO_HEALTHY -> PolicyMessage(tr("Ни один сервер не отвечает. Новые соединения закрыты."), PolicyTone.ERROR)
        ExtraSocksPhase.RECONNECT_REQUIRED -> PolicyMessage(tr("Переподключи VPN, чтобы применить изменения."), PolicyTone.NOTICE)
        ExtraSocksPhase.UNAVAILABLE -> PolicyMessage(policyReason(status.reason), PolicyTone.NOTICE)
    }
}

internal data class PolicyOption(val serverId: String, val country: String, val kind: ExtraProxyKind)

/** Only the anchor subscription is supplied. Mirror the core’s dialable server and duplicate filters. */
internal fun policyOptions(servers: List<Server>): List<PolicyOption> {
    val counts = servers.groupingBy { it.id }.eachCount()
    return servers.mapNotNull { s ->
        if (s.id.isBlank() || counts[s.id] != 1) return@mapNotNull null
        val country = s.exitCountryFlag() ?: return@mapNotNull null
        s.autoCandidateKind()?.let { PolicyOption(s.id, country, it) }
    }.distinctBy { it.country to it.kind }
}

internal fun ExtraProxyKind.displayLabel(): String = listOfNotNull(
    when (routeFamily) {
        "direct" -> tr("Напрямую")
        "moscow", "cascade" -> if (routeFamily == "moscow") tr("Через Москву") else tr("Каскад")
        else -> routeFamily
    }, protocol.uppercase(), network.uppercase(), security.takeUnless { it.isBlank() || it == "none" }?.uppercase(),
    flow.takeIf { it.isNotBlank() }?.let { if (it == "xtls-rprx-vision") "Vision" else it },
    if (whitelist) "LTE" else null, if (reserve) tr("Резерв") else null,
).joinToString(" · ")
