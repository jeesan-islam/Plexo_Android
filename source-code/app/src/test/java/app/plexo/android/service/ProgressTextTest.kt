package app.plexo.android.service

import app.plexo.android.download.DownloadItem
import app.plexo.android.download.ItemState
import app.plexo.android.download.Progress
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

class ProgressTextTest {
    @Before fun dotAsDecimalSeparator() = Locale.setDefault(Locale.US)

    private fun item(name: String, bytesPerSec: Long) = DownloadItem(
        "id", "https://host/file", name, null, ItemState.RUNNING, Progress(bytesPerSec = bytesPerSec),
    )

    @Test fun oneDownload() {
        assertEquals("a.zip  ·  42%  ·  3.5 MB/s", progressText(listOf(item("a.zip", 3_670_016)), 42))
    }

    @Test fun percentSignInTheNameIsPlainText() {
        assertEquals("100% done %s.zip  ·  0%  ·  0.0 MB/s", progressText(listOf(item("100% done %s.zip", 0)), 0))
    }

    @Test fun severalDownloadsAddTheirSpeeds() {
        val two = listOf(item("a", 1_048_576), item("b", 1_048_576))
        assertEquals("2 downloads  ·  7%  ·  2.0 MB/s", progressText(two, 7))
    }
}
