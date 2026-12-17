package app.plexo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeSettingsTest {
    @Test fun savedValuesComeBack() {
        ThemeMode.values().forEach { assertEquals(it, ThemeSettings.parse(it.name)) }
    }

    @Test fun unknownOrMissingMeansAutomatic() {
        assertEquals(ThemeMode.SYSTEM, ThemeSettings.parse(null))
        assertEquals(ThemeMode.SYSTEM, ThemeSettings.parse("PURPLE"))
    }
}
