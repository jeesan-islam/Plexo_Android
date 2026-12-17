package app.plexo.android.download

import app.plexo.android.download.Probe.applyHeaders
import app.plexo.android.network.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class RouteProgress(
    val id: String,
    val label: String,
    val bytes: Long,
    val bytesPerSec: Long,
    val streams: Int,
)

data class Progress(
    val totalBytes: Long = 0,
    val downloadedBytes: Long = 0,
    val bytesPerSec: Long = 0,
    val routes: List<RouteProgress> = emptyList(),
    val state: State = State.IDLE,
    val error: String? = null,
) {
    enum class State { IDLE, RUNNING, PAUSED, DONE, FAILED }
}

class DownloadFailed(message: String) : IOException(message)

/** The user switched this network off mid-request. */
class NetworkSwitchedOff : IOException("Network switched off")

/** The server refuses more connections for now (429 or 503). */
class ServerBusy(code: Int) : IOException("The server is busy ($code)")

/** Speed over a sliding window, so the number on screen doesn't jump with every tick. */
class RateMeter(private val windowMs: Long = 3000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun record(nowMs: Long, total: Long): Long {
        samples.addLast(nowMs to total)
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) samples.removeFirst()
        val (t0, b0) = samples.first()
        val dt = nowMs - t0
        return if (dt <= 0) 0 else ((total - b0) * 1000 / dt).coerceAtLeast(0)
    }
}

/** Streams block a thread while they read, so they get their own threads and can't starve the rest of the app. */
private val STREAMS = Dispatchers.IO.limitedParallelism(96)

/**
 * Splits one file into blocks and lets every stream on every enabled route pull the next block
 * from a shared queue, so a faster network naturally takes more of the file (see README, "How it works").
 *
 * Each route starts with [streamsPerRoute] streams and adds more every few seconds while its speed
 * is still rising (concurrency.ts on desktop). Once no block is waiting, an idle stream on another
 * route races the last blocks of a slower one and the first to finish wins (scheduler.ts, "hedge").
 *
 * v1 limit: progress is kept in memory only (pause/resume works within a session).
 */
class DownloadEngine(
    private val probe: ProbeResult,
    private val sink: Sink,
    private val routes: () -> List<Route>,
    /** Sent with every request (cookies, user agent, referer from the in-app browser). */
    private val headers: Map<String, String> = emptyMap(),
    private val streamsPerRoute: Int = Planner.START_STREAMS_PER_NETWORK,
) {
    /** This download's own use of one route; several downloads may share the route itself. */
    private class Lane(val route: Route, val bytes: AtomicLong) {
        /** Written only under the engine's queue lock. */
        @Volatile var streams = 0
        @Volatile var bytesPerSec = 0L
        /** Lowered when the server refuses connections. */
        @Volatile var limit = Planner.MAX_STREAMS_PER_NETWORK
        @Volatile var startAfterMs = 0L
        val meter = RateMeter()
        var lastGrowMs = 0L
        var lastGrowRate: Double? = null

        /** Streams this download may have here: a fair part when other downloads use the route too. */
        val allowed: Int
            get() = minOf(limit, Planner.MAX_STREAMS_PER_NETWORK / route.downloads.get().coerceAtLeast(1)).coerceAtLeast(1)
    }

    /** One running stream's place in the counts. Given back exactly once. */
    private inner class Seat(val lane: Lane) {
        private var released = false

        init {
            synchronized(queueLock) { lane.streams++; live++ }
        }

        fun release() = releaseIf { true }

        fun releaseIf(condition: () -> Boolean): Boolean = synchronized(queueLock) {
            if (released || !condition()) return@synchronized false
            released = true
            lane.streams--
            live--
            true
        }
    }

    private val _progress = MutableStateFlow(Progress(totalBytes = probe.totalBytes))
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val blocks: List<Block>
    private val queueLock = Any()
    private val maxFailuresPerBlock = 8
    private val lanes = HashMap<String, Lane>()
    private var live = 0
    /** Requests in flight, so a blocked one can be cut off instead of waited for. */
    private val calls = ConcurrentHashMap<Call, Route>()

    init {
        val usable = routes().count { it.enabled }.coerceAtLeast(1)
        blocks = if (probe.splittable && probe.totalBytes > 0) {
            Planner.planBlocks(probe.totalBytes, Planner.blockSize(probe.totalBytes, usable))
        } else {
            Planner.planBlocks(probe.totalBytes, probe.totalBytes.coerceAtLeast(1)) // one request
        }
    }

    /** Runs until done, failed or cancelled. Calling it again after cancel resumes from the frontier. */
    suspend fun run() = withContext(Dispatchers.IO) {
        synchronized(queueLock) {
            blocks.filter { it.status == BlockStatus.DOWNLOADING }.forEach {
                it.status = BlockStatus.PENDING
                it.attempts = 0
                it.holderRouteId = null
                it.hedged = false
            }
            blocks.forEach { it.failures = 0 } // a retry gets a fresh chance
            lanes.values.forEach { it.route.downloads.incrementAndGet() }
        }
        try {
            sink.open(probe.totalBytes).use { out -> download(out) }
        } finally {
            synchronized(queueLock) { lanes.values.forEach { it.route.downloads.decrementAndGet() } }
        }
    }

    private suspend fun download(out: OpenedSink) {
        publish(Progress.State.RUNNING, null)
        try {
            coroutineScope {
                val active = routes().filter { it.enabled }
                if (active.isEmpty()) throw DownloadFailed("No network is available and switched on")

                // A read blocks its thread and doesn't notice a pause; cutting the request off ends it at once.
                val cutOff = launch(Dispatchers.Default) {
                    try {
                        awaitCancellation()
                    } finally {
                        calls.keys.forEach { it.cancel() }
                    }
                }
                fun spawn(lane: Lane) {
                    val seat = Seat(lane)
                    launch(STREAMS) { worker(seat, out) }.invokeOnCompletion { seat.release() }
                }

                val perRoute = startingStreams(active.size)
                active.map { lane(it) }.forEach { lane -> repeat(minOf(perRoute, lane.allowed)) { spawn(lane) } }
                val tick = launch(Dispatchers.Default) { ticker() }
                val grow = launch(Dispatchers.Default) { adapt(::spawn) }

                // With every stream gone (all networks switched off or lost), wait for one to
                // come back; adapt() restarts streams on it. Give up after a long silence.
                var idleSince = 0L
                while (unfinished()) {
                    if (synchronized(queueLock) { live } > 0) idleSince = 0L
                    else {
                        val now = System.currentTimeMillis()
                        if (idleSince == 0L) idleSince = now
                        if (now - idleSince > NO_NETWORK_GIVE_UP_MS) {
                            throw DownloadFailed("No network was available for ${NO_NETWORK_GIVE_UP_MS / 60_000} minutes")
                        }
                    }
                    delay(100)
                }
                tick.cancel()
                grow.cancel()
                cutOff.cancel() // also ends streams that lost a race for the last blocks
            }
            if (blocks.all { it.status == BlockStatus.DONE }) publish(Progress.State.DONE, null)
            else throw DownloadFailed("Download stopped before every block finished")
        } catch (e: CancellationException) {
            publish(Progress.State.PAUSED, null)
            throw e
        } catch (e: Exception) {
            publish(Progress.State.FAILED, e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    /** The lane for [route]. A network that went away and came back is a new route; its byte count carries on. */
    private fun lane(route: Route): Lane = synchronized(queueLock) {
        val known = lanes[route.id]
        if (known != null && known.route === route) return@synchronized known
        known?.route?.downloads?.decrementAndGet()
        route.downloads.incrementAndGet()
        Lane(route, known?.bytes ?: AtomicLong(0)).also { lanes[route.id] = it }
    }

    /** Switched on and still connected. */
    private fun usable(route: Route): Boolean = route.enabled && routes().any { it === route }

    private fun startingStreams(networks: Int): Int =
        if (probe.splittable) Planner.startingStreams(waiting(), networks, streamsPerRoute) else 1

    private fun waiting(): Int = synchronized(queueLock) { blocks.count { it.status == BlockStatus.PENDING } }

    private fun unfinished(): Boolean = synchronized(queueLock) { blocks.any { it.status != BlockStatus.DONE } }

    private fun failedBlock(): Block? = synchronized(queueLock) { blocks.firstOrNull { it.failures > maxFailuresPerBlock } }

    /** Next waiting block, claimed for [route]. */
    private fun take(route: Route): Block? = synchronized(queueLock) {
        blocks.firstOrNull { it.status == BlockStatus.PENDING }?.also {
            it.status = BlockStatus.DOWNLOADING
            it.attempts++
            it.holderRouteId = route.id
            it.hedged = false
        }
    }

    /**
     * Once nothing is waiting: the in-flight block with the most left that another route holds, if
     * this lane's streams are clearly faster than that one's. A block is raced at most once.
     */
    private fun takeHedge(lane: Lane): Block? = synchronized(queueLock) {
        // Without range support a second request could only start the whole file again.
        if (!probe.splittable || blocks.any { it.status == BlockStatus.PENDING }) return@synchronized null
        val mine = perStreamSpeed(lane)
        var best: Block? = null
        var most = HEDGE_MIN_REMAINING_BYTES
        for (block in blocks) {
            if (block.status != BlockStatus.DOWNLOADING || block.hedged || block.attempts != 1 || block.end < 0) continue
            val holder = lanes[block.holderRouteId] ?: continue
            if (holder.route.id == lane.route.id) continue
            val remaining = block.length - block.downloaded.get()
            if (remaining <= most) continue
            if (mine < perStreamSpeed(holder) * HEDGE_SPEED_FACTOR) continue
            best = block
            most = remaining
        }
        best?.also {
            it.hedged = true
            it.attempts++
        }
    }

    private fun perStreamSpeed(lane: Lane): Double = lane.bytesPerSec.toDouble() / lane.streams.coerceAtLeast(1)

    /**
     * An attempt ended. The block is done if all of it is in ([complete] says so for a file of unknown
     * length); otherwise it goes back to the queue unless another attempt still holds it.
     */
    private fun attemptEnded(block: Block, failed: Boolean, complete: Boolean = false) = synchronized(queueLock) {
        block.attempts = (block.attempts - 1).coerceAtLeast(0)
        if (block.status == BlockStatus.DONE) return@synchronized
        val all = if (block.end < 0) complete else block.downloaded.get() >= block.length
        if (all) {
            block.status = BlockStatus.DONE
        } else if (block.attempts == 0) {
            block.status = BlockStatus.PENDING
            if (failed) block.failures++
        }
    }

    private suspend fun worker(seat: Seat, out: OpenedSink) {
        val lane = seat.lane
        val route = lane.route
        val buffer = ByteArray(BUFFER_BYTES)
        while (currentCoroutineContext().isActive && unfinished()) {
            failedBlock()?.let { throw DownloadFailed("Part of the file kept failing: ${it.lastError ?: "unknown error"}") }
            if (!usable(route)) return
            // Another download started on this network: hand over part of the streams.
            if (seat.releaseIf { lane.streams > lane.allowed }) return
            val block = take(route) ?: takeHedge(lane)
            if (block == null) {
                delay(250) // everything is in flight; wait in case one gets handed back
                continue
            }
            val before = block.downloaded.get()
            try {
                val complete = fetch(lane, block, out, buffer)
                attemptEnded(block, failed = false, complete = complete)
            } catch (e: CancellationException) {
                attemptEnded(block, failed = false)
                throw e
            } catch (e: IOException) {
                // Paused, finished elsewhere, or the network went away: not the block's fault.
                if (!currentCoroutineContext().isActive || !usable(route) || block.status == BlockStatus.DONE) {
                    attemptEnded(block, failed = false)
                    continue
                }
                block.lastError = e.message ?: e.javaClass.simpleName
                // Too many connections for this server: carry on with fewer, as long as one is left.
                if (e is ServerBusy && seat.releaseIf { live > 1 }) {
                    lane.limit = lane.streams.coerceAtLeast(1)
                    lane.startAfterMs = System.currentTimeMillis() + GROW_INTERVAL_MS
                    attemptEnded(block, failed = false)
                    return
                }
                // Only failures in a row count: a block that moves forward will get there.
                if (probe.splittable && block.downloaded.get() > before) block.failures = 0
                attemptEnded(block, failed = true)
                delay(500L * block.failures.coerceIn(1, 6))
            }
        }
    }

    /**
     * Fetches the rest of [block] from its frontier. Returns false if it stepped aside because
     * another attempt finished or got ahead of it.
     */
    private suspend fun fetch(lane: Lane, block: Block, out: OpenedSink, buffer: ByteArray): Boolean {
        val route = lane.route
        val whole = !probe.splittable
        if (whole) block.downloaded.set(0) // the server can only send the file from the start
        val from = block.start + block.downloaded.get()
        val builder = Request.Builder().url(probe.finalUrl).applyHeaders(headers)
        if (!whole) builder.header("Range", "bytes=$from-${block.end}")
        val call = route.client.newCall(builder.build())
        calls[call] = route
        try {
            currentCoroutineContext().ensureActive() // a pause just before the line above missed this call
            call.execute().use { resp ->
                val expected = if (whole) 200 else 206
                if (resp.code == 429 || resp.code == 503) throw ServerBusy(resp.code)
                if (resp.code != expected) throw IOException("Unexpected status ${resp.code}")
                if (probe.etag != null && resp.header("ETag") != null && resp.header("ETag") != probe.etag) {
                    throw DownloadFailed("The file on the server changed during the download")
                }
                val input = (resp.body ?: throw IOException("Empty body")).byteStream()
                var position = from
                var filled = 0
                var lastWrite = System.nanoTime()

                // The network hands over about 8 KB at a time; collecting it first saves most of the disk writes.
                fun flush() {
                    val size = filled
                    if (size == 0) return
                    filled = 0
                    out.write(ByteBuffer.wrap(buffer, 0, size), position)
                    position += size
                    block.reach(position - block.start)
                    lastWrite = System.nanoTime()
                }

                try {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (!usable(route)) throw NetworkSwitchedOff()
                        // Another attempt finished or is further along: its bytes are the ones that count.
                        val reached = position + filled - block.start
                        if (block.status == BlockStatus.DONE || (block.end >= 0 && block.downloaded.get() > reached + STEP_ASIDE_BYTES)) {
                            filled = 0
                            return false
                        }
                        val left = if (block.end >= 0) block.length - reached else Long.MAX_VALUE
                        if (left <= 0) break
                        // Under a speed limit, read small pieces so the waits stay short.
                        val speedLimit = route.limitBytesPerSec
                        val room = (buffer.size - filled).toLong()
                        val piece = if (speedLimit > 0) minOf((speedLimit / 10).coerceAtLeast(4096L), room) else room
                        val n = input.read(buffer, filled, minOf(piece, left).toInt())
                        if (n < 0) break
                        filled += n
                        lane.bytes.addAndGet(n.toLong())
                        if (filled == buffer.size || System.nanoTime() - lastWrite > WRITE_AT_LEAST_EVERY_NANOS) flush()
                        if (speedLimit > 0) {
                            val wait = route.throttle.reserve(n, speedLimit)
                            if (wait > 0) delay(wait)
                        }
                    }
                } finally {
                    flush() // keeps what was fetched when paused or cut off
                }
                if (block.end >= 0 && position != block.end + 1) throw IOException("Connection ended early")
                return true
            }
        } finally {
            calls.remove(call)
        }
    }

    /** Starts streams on networks that appear, and adds more every few seconds while a network's speed keeps rising. */
    private suspend fun adapt(spawn: (Lane) -> Unit) {
        synchronized(queueLock) { lanes.values.toList() }.forEach {
            it.lastGrowMs = System.currentTimeMillis()
            it.lastGrowRate = null
        }
        while (currentCoroutineContext().isActive) {
            delay(500)
            val now = System.currentTimeMillis()
            for (route in routes().filter { it.enabled }) {
                val lane = lane(route)
                val have = lane.streams
                val blocksLeft = waiting()
                if (blocksLeft == 0) continue
                if (have == 0) {
                    if (now < lane.startAfterMs) continue
                    lane.lastGrowMs = now
                    lane.lastGrowRate = null
                    repeat(minOf(startingStreams(1), lane.allowed)) { spawn(lane) }
                } else if (probe.splittable && now - lane.lastGrowMs >= GROW_INTERVAL_MS) {
                    val rate = lane.bytesPerSec.toDouble()
                    val before = lane.lastGrowRate
                    val room = lane.allowed - have
                    if (room > 0 && (before == null || rate >= before * 1.1)) {
                        repeat(minOf(have, room, blocksLeft)) { spawn(lane) }
                    }
                    lane.lastGrowMs = now
                    lane.lastGrowRate = rate
                }
            }
        }
    }

    private suspend fun ticker() {
        val totalMeter = RateMeter()
        while (true) {
            delay(500)
            val now = System.currentTimeMillis()
            // A request on a network that was switched off may be blocked in a read; end it.
            calls.forEach { (call, route) -> if (!usable(route)) call.cancel() }
            val downloaded = downloadedBytes()
            val perRoute = synchronized(queueLock) { routes().mapNotNull { lanes[it.id] } }.map { lane ->
                lane.bytesPerSec = lane.meter.record(now, lane.bytes.get())
                RouteProgress(lane.route.id, lane.route.label, lane.bytes.get(), lane.bytesPerSec, lane.streams)
            }
            _progress.value = _progress.value.copy(
                downloadedBytes = downloaded,
                bytesPerSec = totalMeter.record(now, downloaded),
                routes = perRoute,
            )
        }
    }

    private fun downloadedBytes(): Long = blocks.sumOf { it.downloaded.get() }

    private fun publish(state: Progress.State, error: String?) {
        _progress.value = _progress.value.copy(
            state = state,
            error = error,
            downloadedBytes = downloadedBytes(),
            bytesPerSec = if (state == Progress.State.RUNNING) _progress.value.bytesPerSec else 0,
        )
    }

    private companion object {
        const val BUFFER_BYTES = 128 * 1024
        /** On a slow connection, don't hold bytes back longer than this. */
        const val WRITE_AT_LEAST_EVERY_NANOS = 250_000_000L
        const val GROW_INTERVAL_MS = 3000L
        const val NO_NETWORK_GIVE_UP_MS = 5 * 60_000L
        /** A block is only raced if at least this much of it is left. */
        const val HEDGE_MIN_REMAINING_BYTES = 256L * 1024
        /** The racing route's per-stream speed must beat the holder's by this factor. */
        const val HEDGE_SPEED_FACTOR = 1.5
        /** An attempt gives up its block once another is this far ahead of it. */
        const val STEP_ASIDE_BYTES = 256L * 1024
    }
}
