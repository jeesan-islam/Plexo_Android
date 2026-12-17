package app.plexo.android.network

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TransportSetting(
    val enabled: Boolean = true,
    /** Bytes per second for the whole network (all its streams together); 0 = unlimited. */
    val limitBytesPerSec: Long = 0,
)

/** Per-network on/off and speed limit. Saved on the phone; read live by running downloads. */
object NetworkSettings {
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(Transport.entries.associateWith { TransportSetting() })
    val state: StateFlow<Map<Transport, TransportSetting>> = _state.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("network_settings", Context.MODE_PRIVATE)
        prefs = p
        _state.value = Transport.entries.associateWith {
            TransportSetting(p.getBoolean("${it.name}.enabled", true), p.getLong("${it.name}.limit", 0))
        }
    }

    fun get(transport: Transport): TransportSetting = _state.value[transport] ?: TransportSetting()

    @Synchronized
    fun setEnabled(transport: Transport, enabled: Boolean) {
        update(transport) { it.copy(enabled = enabled) }
        prefs?.edit()?.putBoolean("${transport.name}.enabled", enabled)?.apply()
    }

    @Synchronized
    fun setLimit(transport: Transport, bytesPerSec: Long) {
        update(transport) { it.copy(limitBytesPerSec = bytesPerSec) }
        prefs?.edit()?.putLong("${transport.name}.limit", bytesPerSec)?.apply()
    }

    private fun update(transport: Transport, change: (TransportSetting) -> TransportSetting) {
        _state.value = _state.value + (transport to change(get(transport)))
    }
}

/**
 * Shares one speed limit between all of a network's streams: each read reserves a slot on a common
 * timeline, and the caller waits until its slot starts.
 */
class Throttle {
    private var nextFreeNanos = 0L

    /** Milliseconds the caller should wait before using [bytes] more, at [limitBytesPerSec]. */
    @Synchronized
    fun reserve(bytes: Int, limitBytesPerSec: Long, nowNanos: Long = System.nanoTime()): Long {
        if (limitBytesPerSec <= 0) return 0
        val start = maxOf(nowNanos, nextFreeNanos)
        nextFreeNanos = start + bytes * 1_000_000_000L / limitBytesPerSec
        return (start - nowNanos) / 1_000_000
    }
}
