package app.plexo.android.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    @Test fun blockSizeStaysWithinBounds() {
        assertEquals(Planner.MIN_BLOCK_BYTES, Planner.blockSize(10L * 1024, 2))
        assertEquals(Planner.DEFAULT_MAX_BLOCK_BYTES, Planner.blockSize(100L * 1024 * 1024 * 1024, 2))
    }

    @Test fun blocksCoverTheFileExactly() {
        val total = 20L * 1024 * 1024 + 123
        val blocks = Planner.planBlocks(total, 8L * 1024 * 1024)
        assertEquals(3, blocks.size)
        assertEquals(0L, blocks.first().start)
        assertEquals(total - 1, blocks.last().end)
        blocks.zipWithNext().forEach { (a, b) -> assertEquals(a.end + 1, b.start) }
        assertEquals(total, blocks.sumOf { it.length })
    }

    @Test fun unknownSizeIsOneOpenBlock() {
        val blocks = Planner.planBlocks(0, 1)
        assertEquals(1, blocks.size)
        assertEquals(-1L, blocks[0].end)
    }

    @Test fun startingStreamsNeverExceedWaitingBlocks() {
        assertEquals(1, Planner.startingStreams(1, 2))
        assertEquals(8, Planner.startingStreams(100, 2))
        assertEquals(3, Planner.startingStreams(6, 2))
        assertEquals(1, Planner.startingStreams(0, 2))
    }

    @Test fun frontierOnlyMovesForward() {
        val block = Block(0, 0, 999)
        block.reach(500)
        block.reach(300)
        assertEquals(500L, block.downloaded.get())
        block.reach(1000)
        assertEquals(1000L, block.downloaded.get())
    }

    @Test fun rateMeterAveragesOverItsWindow() {
        val meter = RateMeter(windowMs = 3000)
        meter.record(0, 0)
        assertEquals(1000L, meter.record(1000, 1000))
        assertEquals(1000L, meter.record(3000, 3000))
        // Old samples fall out of the window, so a stall shows up as a falling rate.
        assertEquals(0L, meter.record(10_000, 3000))
    }

    @Test fun parsesContentRange() {
        assertEquals(12345L, Probe.parseTotal("bytes 0-1023/12345"))
        assertNull(Probe.parseTotal("bytes 0-1023/*"))
        assertNull(Probe.parseTotal("garbage"))
        assertNull(Probe.parseTotal(null))
    }

    @Test fun fileNameFromHeaderOrUrl() {
        assertEquals("a b.zip", Probe.fileName("attachment; filename=\"a b.zip\"", "https://x/y"))
        assertEquals("file.iso", Probe.fileName(null, "https://x/dir/file.iso?token=1"))
        assertTrue(Probe.fileName("attachment; filename=\"../../evil.sh\"", "https://x").let { '/' !in it })
    }
}
