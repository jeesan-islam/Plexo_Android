package app.plexo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserAddressTest {
    @Test fun webAddressesGetAScheme() {
        assertEquals("https://example.com/a", addressFor("https://example.com/a"))
        assertEquals("http://example.com", addressFor(" http://example.com "))
        assertEquals("https://example.com/files", addressFor("example.com/files"))
    }

    @Test fun anythingElseIsASearch() {
        assertEquals("https://duckduckgo.com/?q=ubuntu+iso", addressFor("ubuntu iso"))
        assertEquals("https://duckduckgo.com/?q=ubuntu", addressFor("ubuntu"))
    }
}
