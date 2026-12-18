package app.plexo.android.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.plexo.android.ThemeMode
import app.plexo.android.ThemeSettings
import app.plexo.android.adblock.AdBlockSettings
import app.plexo.android.adblock.AdBlocker
import androidx.compose.material3.TextButton
import app.plexo.android.download.QueueSettings
import app.plexo.android.network.NetworkSettings
import app.plexo.android.network.Transport
import app.plexo.android.network.TransportSetting

private val LIMIT_CHOICES = listOf(0L to "No limit", 1L to "1 MB/s", 2L to "2 MB/s", 5L to "5 MB/s", 10L to "10 MB/s", 20L to "20 MB/s")

@Composable
fun SettingsScreen() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        NetworkSettingsSection()
        AdBlockSection()
        QueueSection()
        ThemeSection()
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** One row per network: on/off and a speed limit. Changes apply to a running download at once. */
@Composable
private fun NetworkSettingsSection() {
    val settings by NetworkSettings.state.collectAsStateWithLifecycle()
    SettingsCard("Networks") {
        Text("Turn on Wi-Fi and mobile data together to combine them.", style = MaterialTheme.typography.bodySmall)
        Transport.entries.forEach { transport ->
            val setting = settings[transport] ?: TransportSetting()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(transport.label, Modifier.weight(1f))
                Switch(checked = setting.enabled, onCheckedChange = { NetworkSettings.setEnabled(transport, it) })
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LIMIT_CHOICES.forEach { (mbPerSec, label) ->
                    FilterChip(
                        selected = setting.limitBytesPerSec == mbPerSec * 1_048_576L,
                        onClick = { NetworkSettings.setLimit(transport, mbPerSec * 1_048_576L) },
                        label = { Text(label) },
                        enabled = setting.enabled,
                    )
                }
            }
        }
    }
}

/** How many downloads run at once. */
@Composable
private fun QueueSection() {
    val max by QueueSettings.maxConcurrent.collectAsStateWithLifecycle()
    SettingsCard("Downloads at once") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (1..3).forEach { n ->
                FilterChip(selected = max == n, onClick = { QueueSettings.setMaxConcurrent(n) }, label = { Text("$n") })
            }
        }
    }
}

/** Light, dark, or follow the phone. */
@Composable
private fun ThemeSection() {
    val current by ThemeSettings.mode.collectAsStateWithLifecycle()
    val pureBlack by ThemeSettings.pureBlack.collectAsStateWithLifecycle()
    SettingsCard("Theme") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ThemeMode.values().forEach { m ->
                FilterChip(selected = current == m, onClick = { ThemeSettings.set(m) }, label = { Text(m.label) })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Pure black (OLED)")
                Text("Used when the app is dark.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = pureBlack, onCheckedChange = ThemeSettings::setPureBlack, enabled = current != ThemeMode.LIGHT)
        }
    }
}

/** Turns the browser's ad blocker on or off, and says where its filter lists come from. */
@Composable
private fun AdBlockSection() {
    val enabled by AdBlockSettings.enabled.collectAsStateWithLifecycle()
    val status by AdBlocker.status.collectAsStateWithLifecycle()
    SettingsCard("Ad blocker") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Block ads and trackers in the browser")
                Text("If a site doesn't work, turn it off for that site from the browser's Ads button.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = AdBlockSettings::setEnabled)
        }
        Text(status, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { AdBlocker.updateNow() }, enabled = enabled) { Text("Update lists now") }
        Text(
            "Filter lists, downloaded from their publishers: " +
                AdBlocker.LISTS.joinToString("; ") { "${it.name} (${it.license})" } + ".",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
