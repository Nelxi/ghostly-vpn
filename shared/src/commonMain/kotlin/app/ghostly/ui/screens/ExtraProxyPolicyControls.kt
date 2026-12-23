package app.ghostly.ui.screens

import app.ghostly.ui.components.insetPlate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.model.ExtraProxyMode
import app.ghostly.core.vpn.ExtraSocksReason
import app.ghostly.core.vpn.ExtraSocksStatus
import app.ghostly.i18n.tr
import app.ghostly.ui.components.FlagIcon
import app.ghostly.ui.components.GhostSwitch
import app.ghostly.ui.components.Icon
import app.ghostly.ui.components.hoverSound
import app.ghostly.ui.countryName
import app.ghostly.ui.theme.Ghost

@Composable
internal fun ExtraProxyPolicyControls(
    proxy: ExtraProxy, unavailable: ExtraSocksReason?, status: ExtraSocksStatus?, options: List<PolicyOption>,
    onMode: (ExtraProxyMode) -> Unit, onCountry: (String) -> Unit, onKind: (String) -> Unit,
) {
    val c = Ghost.colors
    val auto = proxy.mode == ExtraProxyMode.FAILOVER
    val canToggle = canTogglePolicy(proxy.mode, unavailable)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).hoverSound()
            .toggleable(value = auto, enabled = canToggle, role = Role.Switch) {
                onMode(if (it) ExtraProxyMode.FAILOVER else ExtraProxyMode.MANUAL)
            }.heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(tr("Менять при отказе"), style = MaterialTheme.typography.titleSmall, color = if (canToggle) c.ink else c.ink3)
            Text(
                if (!auto && unavailable != null) policyReason(unavailable)
                else tr("Пока сервер отвечает, он остаётся выбранным. Страна, тип и порт не меняются."),
                style = MaterialTheme.typography.bodySmall, color = c.ink3,
            )
        }
        Spacer(Modifier.width(10.dp))
        GhostSwitch(auto)
    }
    if (!auto) return

    val countries = remember(options, proxy.autoKind) {
        options.filter { it.kind == proxy.autoKind }.map { it.country }.distinct()
    }
    val kinds = remember(options, proxy.autoCountry) { options.filter { it.country == proxy.autoCountry } }
    Column(
        Modifier.fillMaxWidth().insetPlate(RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        PolicyPicker(tr("Страна выхода"), proxy.autoCountry?.let(::countryName), countries, proxy.autoCountry,
            label = { countryName(it) }, flag = { it }, onPick = onCountry)
        PolicyPicker(tr("Тип подключения"), proxy.autoKind?.displayLabel(), kinds,
            kinds.firstOrNull { it.kind == proxy.autoKind }, label = { it.kind.displayLabel() }, onPick = { onKind(it.serverId) })
        val message = policyStatus(proxy.enabled, unavailable, status)
        val color = when (message.tone) {
            PolicyTone.QUIET -> c.ink3
            PolicyTone.GOOD -> c.ok
            PolicyTone.NOTICE -> c.warn
            PolicyTone.ERROR -> c.bad
        }
        Text(message.text, style = MaterialTheme.typography.bodySmall, color = color, modifier = Modifier.padding(vertical = 6.dp))
    }
}

@Composable
private fun <T> PolicyPicker(
    title: String, value: String?, options: List<T>, selected: T?, label: (T) -> String,
    flag: ((T) -> String)? = null, onPick: (T) -> Unit,
) {
    val c = Ghost.colors
    var open by remember { mutableStateOf(false) }
    val enabled = options.any { it != selected }
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .clickable(enabled = enabled, role = Role.DropdownList) { open = true }
                .semantics(mergeDescendants = true) {}.heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelSmall, color = c.ink3)
                Text(value ?: "—", style = MaterialTheme.typography.bodyMedium, color = c.ink)
            }
            if (enabled) Icon(Icons.Rounded.ExpandMore, null, tint = c.ink3, modifier = Modifier.size(18.dp))
        }
        if (open && enabled) DropdownMenu(true, { open = false }, modifier = Modifier.heightIn(max = 360.dp)) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(label(option)) },
                    leadingIcon = if (flag == null) null else ({ FlagIcon(flag(option), 14.dp) }),
                    trailingIcon = if (option != selected) null else ({ Icon(Icons.Rounded.CheckCircle, null, tint = c.accent) }),
                    onClick = { open = false; if (option != selected) onPick(option) },
                )
            }
        }
    }
}
