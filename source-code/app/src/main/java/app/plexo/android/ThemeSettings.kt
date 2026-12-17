package app.plexo.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Which colours the app uses: follow the phone, or always light, or always dark. */
enum class ThemeMode(val label: String) { SYSTEM("Automatic"), LIGHT("Light"), DARK("Dark") }

object ThemeSettings {
    private lateinit var prefs: SharedPreferences
    private val _mode = MutableStateFlow(ThemeMode.SYSTEM)
    val mode: StateFlow<ThemeMode> = _mode
    private val _pureBlack = MutableStateFlow(false)
    /** Black instead of navy when the app is dark: saves power on OLED screens. */
    val pureBlack: StateFlow<Boolean> = _pureBlack

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences("theme_settings", Context.MODE_PRIVATE)
        _mode.value = parse(prefs.getString("mode", null))
        _pureBlack.value = prefs.getBoolean("pure_black", false)
    }

    fun set(mode: ThemeMode) {
        _mode.value = mode
        prefs.edit().putString("mode", mode.name).apply()
    }

    fun setPureBlack(on: Boolean) {
        _pureBlack.value = on
        prefs.edit().putBoolean("pure_black", on).apply()
    }

    /** An unknown or missing value means "Automatic". */
    fun parse(value: String?): ThemeMode = ThemeMode.values().firstOrNull { it.name == value } ?: ThemeMode.SYSTEM
}
