package app.plexo.android.download

import app.plexo.android.network.Route
import app.plexo.android.network.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Runs the real engine against a local web server and checks the file it writes. */
class DownloadEngineTest {
    private val server = MockWebServer()
    private val files = mutableListOf<File>()
    private val writes = AtomicInteger()

    @Before fun start() = server.start()

    @After fun stop() {
        runCatching { server.shutdown() }
        files.forEach { it.delete() }
    }

    private fun content(size: Int) = Random(7).nextBytes(size)

    private fun route(transport: Transport) = Route(transport.name, transport) {
        OkHttpClient.Builder().connectionPool(ConnectionPool(32, 1, TimeUnit.MINUTES)).readTimeout(20, TimeUnit.SECONDS).build()
    }

    private val bothRoutes = listOf(route(Transport.WIFI), route(Transport.CELLULAR))

    private fun newFile() = File.createTempFile("plexo", ".bin").also { files += it }

    private fun sinkTo(file: File) = Sink {
        val raf = RandomAccessFile(file, "rw")
        object : OpenedSink(raf.channel, listOf(raf)) {
            override fun write(bytes: ByteBuffer, position: Long) {
                writes.incrementAndGet()
                super.write(bytes, position)
            }
        }
    }

    private fun slice(data: ByteArray, request: RecordedRequest): MockResponse {
        val (from, to) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map { it.toInt() }
        return MockResponse().setResponseCode(206)
            .setHeader("Content-Range", "bytes $from-$to/${data.size}")
            .setBody(Buffer().write(data, from, to - from + 1))
    }

    private fun serve(answer: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
    }

    private fun engine(size: Long, file: File, splittable: Boolean = true) = DownloadEngine(
        ProbeResult(server.url("/file").toString(), size, splittable, "file", null), sinkTo(file), routes = { bothRoutes },
    )

    @Test fun fileIsExactOverTwoNetworks() = runBlocking {
        val data = content(96 * 1024 * 1024 + 123)
        serve { slice(data, it) }
        val file = newFile()
        val engine = engine(data.size.toLong(), file)
        val began = System.nanoTime()
        withTimeout(60_000) { engine.run() }
        println("BENCH ${data.size / 1_048_576} MB in ${(System.nanoTime() - began) / 1_000_000} ms, ${writes.get()} writes")
        assertArrayEquals(data, file.readBytes())
        assertEquals(Progress.State.DONE, engine.progress.value.state)
        assertEquals(data.size.toLong(), engine.progress.value.downloadedBytes)
    }

    @Test fun unknownSizeIsFetchedInOneRequest() = runBlocking {
        val data = content(3 * 1024 * 1024 + 5)
        serve { MockResponse().setChunkedBody(Buffer().write(data), 10_000) }
        val file = newFile()
        withTimeout(30_000) { engine(0, file, splittable = false).run() }
        assertArrayEquals(data, file.readBytes())
    }

    /** A server without range support sends the file from the start each time; resuming must not shift it. */
    @Test fun resumeWithoutRangeSupportStartsOver() = runBlocking {
        val data = content(6 * 1024 * 1024)
        serve { MockResponse().setBody(Buffer().write(data)).throttleBody(256 * 1024, 50, TimeUnit.MILLISECONDS) }
        val file = newFile()
        val engine = engine(data.size.toLong(), file, splittable = false)
        val job = launch(Dispatchers.Default) { engine.run() }
        delay(500)
        job.cancelAndJoin()
        assertTrue(engine.progress.value.downloadedBytes in 1 until data.size)
        withTimeout(30_000) { engine.run() }
        assertArrayEquals(data, file.readBytes())
    }

    /** Wi-Fi drops mid-download and comes back as a new connection. */
    @Test fun losingANetworkMidwayIsHarmless() = runBlocking {
        val data = content(32 * 1024 * 1024)
        serve { slice(data, it).throttleBody(256 * 1024, 100, TimeUnit.MILLISECONDS) }
        val file = newFile()
        val available = java.util.concurrent.atomic.AtomicReference(bothRoutes)
        val engine = DownloadEngine(
            ProbeResult(server.url("/file").toString(), data.size.toLong(), true, "file", null), sinkTo(file),
            routes = { available.get() },
        )
        val job = async(Dispatchers.Default) { engine.run() }
        delay(400)
        available.set(emptyList())
        delay(1200)
        val stuckAt = engine.progress.value.downloadedBytes
        assertTrue("finished too early to test", stuckAt < data.size)
        available.set(listOf(route(Transport.WIFI), bothRoutes[1]))
        withTimeout(60_000) { job.await() }
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun pauseThenResumeKeepsWhatWasFetched() = runBlocking {
        val data = content(24 * 1024 * 1024)
        serve { slice(data, it).throttleBody(256 * 1024, 100, TimeUnit.MILLISECONDS) }
        val file = newFile()
        val engine = engine(data.size.toLong(), file)
        val job = launch(Dispatchers.Default) { engine.run() }
        delay(300)
        job.cancelAndJoin()
        assertEquals(Progress.State.PAUSED, engine.progress.value.state)
        val kept = engine.progress.value.downloadedBytes
        assertTrue("kept $kept", kept in 1 until data.size)

        serve { slice(data, it) }
        val servedBefore = server.requestCount
        withTimeout(30_000) { engine.run() }
        assertTrue(server.requestCount > servedBefore)
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun pauseIsQuickWhenTheServerGoesSilent() = runBlocking {
        serve { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val engine = engine(16L * 1024 * 1024, newFile())
        val job = launch(Dispatchers.Default) { engine.run() }
        delay(500)
        val began = System.nanoTime()
        job.cancelAndJoin()
        val tookMs = (System.nanoTime() - began) / 1_000_000
        println("BENCH pause took $tookMs ms")
        assertTrue("pause took $tookMs ms", tookMs < 2000)
    }

    @Test fun aServerThatLimitsConnectionsStillWorks() = runBlocking {
        val data = content(16 * 1024 * 1024)
        val busy = AtomicInteger()
        serve { request ->
            // Two at a time; everything above that is refused, as file hosts do.
            if (busy.incrementAndGet() > 2) {
                busy.decrementAndGet()
                MockResponse().setResponseCode(503)
            } else {
                Thread.sleep(150)
                busy.decrementAndGet()
                slice(data, request)
            }
        }
        val file = newFile()
        withTimeout(60_000) { engine(data.size.toLong(), file).run() }
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun severalDownloadsShareTheNetworks() = runBlocking {
        val data = content(24 * 1024 * 1024)
        serve { slice(data, it).throttleBody(512 * 1024, 100, TimeUnit.MILLISECONDS) }
        val targets = List(3) { newFile() }
        val engines = targets.map { engine(data.size.toLong(), it) }
        withTimeout(60_000) { engines.map { async(Dispatchers.Default) { it.run() } }.awaitAll() }
        targets.forEach { assertArrayEquals(data, it.readBytes()) }
        engines.forEach { engine ->
            engine.progress.value.routes.forEach { assertTrue("${it.streams} streams", it.streams >= 0) }
        }
        bothRoutes.forEach { assertEquals(0, it.downloads.get()) }
    }
}
