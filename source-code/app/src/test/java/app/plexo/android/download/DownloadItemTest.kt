package app.plexo.android.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadItemTest {
    @Test fun historyKeepsOnlyFinishedDownloads() {
        val done = DownloadItem(
            "1", "https://x/a.zip", "a.zip", "content://docs/a.zip", ItemState.DONE,
            Progress(totalBytes = 500), finishedAt = 42,
        )
        val running = DownloadItem("2", "https://x/b", "b", null, ItemState.RUNNING)
        val back = HistoryStore.decode(HistoryStore.encode(listOf(done, running)))
        assertEquals(1, back.size)
        assertEquals("a.zip", back[0].name)
        assertEquals("content://docs/a.zip", back[0].path)
        assertEquals(500L, back[0].progress.totalBytes)
        assertEquals(42L, back[0].finishedAt)
        assertEquals(ItemState.DONE, back[0].state)
    }

    @Test fun brokenHistoryIsIgnored() {
        assertTrue(HistoryStore.decode("not json").isEmpty())
        assertTrue(HistoryStore.decode(null).isEmpty())
    }
}
