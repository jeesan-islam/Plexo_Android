package app.plexo.android.download

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Port of src/main/download/plan.ts (HTTP part). */
object Planner {
    private const val MIB = 1024L * 1024L
    const val DEFAULT_MAX_BLOCK_BYTES = 8 * MIB
    const val MIN_BLOCK_BYTES = MIB

    /** Same as desktop: start at 8 per network and grow while the network keeps speeding up. */
    const val START_STREAMS_PER_NETWORK = 8
    const val MAX_STREAMS_PER_NETWORK = 32
    private const val BLOCKS_PER_STREAM = 2

    fun blockSize(totalBytes: Long, networkCount: Int, maxBlockBytes: Long = DEFAULT_MAX_BLOCK_BYTES): Long {
        val networks = max(1, networkCount)
        val targetBlocks = networks.toLong() * MAX_STREAMS_PER_NETWORK * BLOCKS_PER_STREAM
        val raw = ceil(totalBytes.toDouble() / targetBlocks).toLong()
        return raw.coerceIn(min(MIN_BLOCK_BYTES, maxBlockBytes), maxBlockBytes)
    }

    /** Blocks of [blockSize] bytes covering [0, totalBytes). Unknown size (<= 0) is one open block. */
    fun planBlocks(totalBytes: Long, blockSize: Long): List<Block> {
        if (totalBytes <= 0) return listOf(Block(0, 0, -1))
        val count = ceil(totalBytes.toDouble() / blockSize).toInt()
        return List(count) { i ->
            val start = i * blockSize
            Block(i, start, min(start + blockSize, totalBytes) - 1)
        }
    }

    /** Streams to start on one network, never more than the blocks it could take. */
    fun startingStreams(waitingBlocks: Int, networkCount: Int, requested: Int = START_STREAMS_PER_NETWORK): Int {
        val perNetwork = ceil(waitingBlocks.toDouble() / max(1, networkCount)).toInt()
        return max(1, min(requested.coerceIn(1, MAX_STREAMS_PER_NETWORK), perNetwork))
    }
}

enum class BlockStatus { PENDING, DOWNLOADING, DONE }

/** [end] is inclusive; -1 means "to the end of an unknown-length file". */
class Block(val index: Int, val start: Long, val end: Long) {
    @Volatile var status: BlockStatus = BlockStatus.PENDING
    /** The frontier: bytes from the block's first one that are in. Only ever grows. */
    val downloaded = AtomicLong(0)
    @Volatile var failures: Int = 0
    @Volatile var lastError: String? = null
    /** Requests in flight on this block (the primary plus at most one racing hedge). */
    var attempts: Int = 0
    /** Id of the route fetching it first; a hedge goes on another route. */
    @Volatile var holderRouteId: String? = null
    var hedged: Boolean = false

    /** Moves the frontier forward to [reached] bytes in; never back. */
    fun reach(reached: Long) {
        while (true) {
            val current = downloaded.get()
            if (reached <= current || downloaded.compareAndSet(current, reached)) return
        }
    }

    val length: Long get() = if (end < 0) -1 else end - start + 1
}
