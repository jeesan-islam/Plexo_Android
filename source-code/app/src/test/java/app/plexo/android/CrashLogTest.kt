package app.plexo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashLogTest {
    @Test fun tokensAndCookiesAreRemoved() {
        assertEquals("failed for https://host.com/file.zip?… here", CrashLog.scrub("failed for https://host.com/file.zip?token=abc&x=1 here"))
        assertEquals("Cookie: …", CrashLog.scrub("Cookie: session=abc; id=2"))
    }

    @Test fun plainTextIsUntouched() {
        val text = "java.io.IOException at https://host.com/a"
        assertEquals(text, CrashLog.scrub(text))
    }
}
