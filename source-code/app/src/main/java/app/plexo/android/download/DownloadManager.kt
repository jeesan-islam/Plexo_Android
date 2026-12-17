package app.plexo.android.download

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import app.plexo.android.CrashLog
import app.plexo.android.network.Route
import app.plexo.android.service.DownloadHub
import app.plexo.android.service.ResultNotifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * The queue and the list. Up to [QueueSettings.maxConcurrent] downloads run at once; the rest wait.
 * It lives for the whole process; the foreground service only keeps the process alive and holds the
 * network requests while something is active.
 */
object DownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private class Live {
        var job: kotlinx.coroutines.Job? = null
        var engine: DownloadEngine? = null
    }

    private val live = HashMap<String, Live>()
    private val lock = Any()
    private var appContext: Context? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext
        }
        QueueSettings.init(context)
        _items.value = HistoryStore.load(context)
        val leftovers = unfinished() // read now, so a download added from here on is never among them
        scope.launch(Dispatchers.IO) {
            deleteLeftovers(leftovers)
            dropMissing(context.applicationContext)
        }
    }

    /** Takes entries off the history whose file was deleted outside the app. */
    private fun dropMissing(context: Context) {
        val missing = _items.value
            .filter { it.state == ItemState.DONE && (it.path == null || !Storage.exists(context, Uri.parse(it.path))) }
            .map { it.id }.toSet()
        if (missing.isEmpty()) return
        _items.update { list -> list.filterNot { it.id in missing } }
        saveHistory()
    }

    private class CheckedLink(val url: String, val probe: ProbeResult, val atMs: Long)

    @Volatile private var checked: CheckedLink? = null

    /** The link was just checked to get its name; starting it soon after needn't ask the server again. */
    fun rememberCheck(url: String, probe: ProbeResult) {
        checked = CheckedLink(url.trim(), probe, SystemClock.elapsedRealtime())
    }

    private fun recentCheck(url: String): ProbeResult? {
        val last = checked?.takeIf { it.url == url } ?: return null
        checked = null
        return last.probe.takeIf { SystemClock.elapsedRealtime() - last.atMs < CHECK_VALID_MS }
    }

    private const val CHECK_VALID_MS = 2 * 60_000L

    /** Files still marked unfinished belong to a run that died; they are broken, so they are removed. */
    private fun deleteLeftovers(leftovers: Set<String>) {
        leftovers.forEach { location ->
            val item = _items.value.firstOrNull { it.path == location }
            if (item == null) discard(location)
            else if (item.state == ItemState.DONE) markUnfinished(location, false)
        }
    }

    private fun prefs() = appContext?.getSharedPreferences("unfinished_files", Context.MODE_PRIVATE)

    private fun unfinished(): Set<String> = prefs()?.getStringSet("locations", emptySet()).orEmpty().toSet()

    private fun markUnfinished(location: String, unfinished: Boolean) {
        synchronized(lock) {
            val next = if (unfinished) unfinished() + location else unfinished() - location
            prefs()?.edit()?.putStringSet("locations", next)?.commit() // must survive a crash right after
        }
    }

    /** [location] is the document the user picked in the "save as" dialog, [name] its file name. */
    fun add(url: String, location: String, name: String, headers: Map<String, String> = emptyMap()): String {
        val id = UUID.randomUUID().toString()
        markUnfinished(location, true)
        _items.update { it + DownloadItem(id, url.trim(), name, location, ItemState.QUEUED, headers = headers) }
        pump()
        return id
    }

    fun pause(id: String) {
        synchronized(lock) {
            when (find(id)?.state) {
                ItemState.QUEUED -> setState(id, ItemState.PAUSED)
                ItemState.PREPARING, ItemState.RUNNING -> live[id]?.job?.cancel() // run() then marks it PAUSED
                else -> {}
            }
        }
    }

    /** Resume a paused download, or retry a failed one. */
    fun resume(id: String) {
        synchronized(lock) {
            val item = find(id) ?: return
            if (item.state == ItemState.PAUSED || item.state == ItemState.FAILED) {
                update(id) { it.copy(state = ItemState.QUEUED, error = null) }
            }
        }
        pump()
    }

    /** Stop a download and throw away what was fetched. */
    fun cancel(id: String) {
        val item = find(id) ?: return
        if (item.state == ItemState.DONE) return remove(id)
        synchronized(lock) {
            live.remove(id)?.job?.cancel()
            _items.update { list -> list.filterNot { it.id == id } }
        }
        discard(item.path)
        pump()
    }

    /** Take a finished or failed entry off the list; a finished file stays on the phone. */
    fun remove(id: String) {
        val item = find(id) ?: return
        if (item.active || item.state == ItemState.PAUSED) return cancel(id)
        synchronized(lock) { live.remove(id); _items.update { list -> list.filterNot { it.id == id } } }
        if (item.state == ItemState.FAILED) discard(item.path)
        saveHistory()
    }

    fun deleteFile(id: String) {
        discard(find(id)?.path)
        remove(id)
    }

    /** Deletes the (partial or finished) file at [location]. */
    private fun discard(location: String?) {
        val context = appContext ?: return
        if (location != null) {
            Storage.delete(context, location)
            markUnfinished(location, false)
        }
    }

    fun clearFinished() {
        _items.value.filter { it.state == ItemState.DONE || it.state == ItemState.FAILED }.forEach { remove(it.id) }
    }

    /** The app was swiped away: stop everything unfinished and remove its partial files. */
    fun dropUnfinished() {
        val dropped = synchronized(lock) {
            val unfinished = _items.value.filter { it.state != ItemState.DONE }
            unfinished.forEach { live.remove(it.id)?.job?.cancel() }
            _items.update { list -> list.filter { it.state == ItemState.DONE } }
            unfinished
        }
        dropped.forEach { discard(it.path) }
    }

    private fun find(id: String): DownloadItem? = _items.value.firstOrNull { it.id == id }

    private fun update(id: String, change: (DownloadItem) -> DownloadItem) {
        _items.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private fun setState(id: String, state: ItemState) = update(id) { it.copy(state = state) }

    /** Starts queued downloads while there is room. */
    private fun pump() {
        synchronized(lock) {
            var running = _items.value.count { it.state == ItemState.PREPARING || it.state == ItemState.RUNNING }
            for (item in _items.value.filter { it.state == ItemState.QUEUED }) {
                if (running >= QueueSettings.maxConcurrent.value) break
                running++
                setState(item.id, ItemState.PREPARING)
                val entry = live.getOrPut(item.id) { Live() }
                entry.job = scope.launch { run(item.id, entry) }
            }
        }
    }

    private suspend fun run(id: String, entry: Live) {
        var engine: DownloadEngine? = entry.engine
        try {
            val routes = awaitRoutes() // also on resume: the service, and its networks, may have just restarted
            if (engine == null) engine = prepare(id, routes).also { entry.engine = it }
            update(id) { it.copy(state = ItemState.RUNNING, error = null) }
            coroutineScope {
                val mirror = engine.progress.onEach { p -> update(id) { it.copy(progress = p) } }.launchIn(this)
                try {
                    engine.run()
                } finally {
                    mirror.cancel()
                }
            }
            update(id) {
                it.copy(state = ItemState.DONE, progress = engine.progress.value, finishedAt = System.currentTimeMillis())
            }
            saveHistory()
            find(id)?.path?.let { markUnfinished(it, false) }
            notifyResult { ResultNotifications.done(it, find(id) ?: return@notifyResult) }
        } catch (e: CancellationException) {
            update(id) { if (it.state == ItemState.DONE) it else it.copy(state = ItemState.PAUSED, progress = engine?.progress?.value ?: it.progress) }
            throw e
        } catch (e: Throwable) {
            // Network errors are ordinary; anything else is a bug worth reporting.
            if (e !is IOException) appContext?.let { CrashLog.record(it, "Download failed unexpectedly", e) }
            update(id) {
                it.copy(state = ItemState.FAILED, error = e.message ?: e.javaClass.simpleName, progress = engine?.progress?.value ?: it.progress)
            }
            notifyResult { ResultNotifications.failed(it, find(id) ?: return@notifyResult) }
        } finally {
            synchronized(lock) { live[id]?.job = null }
            pump()
        }
    }

    private suspend fun awaitRoutes(): List<Route> =
        withTimeoutOrNull(10_000) { DownloadHub.networks.routes.first { list -> list.any { it.enabled } } }
            ?: throw IOException("No network is available and switched on")

    private suspend fun prepare(id: String, routes: List<Route>): DownloadEngine {
        val item = find(id) ?: throw IOException("Download was removed")
        val context = appContext ?: throw IOException("Not initialised")
        val resolved = LinkResolver.resolve(item.url)
        val known = if (item.headers.isEmpty()) recentCheck(item.url) else null
        val probe = known ?: withContext(Dispatchers.IO) {
            Probe.run(routes.first { it.enabled }.client, resolved.url, resolved.fromDrive, item.headers)
        }
        val location = item.path ?: throw IOException("No save location was chosen")
        update(id) { it.copy(progress = Progress(totalBytes = probe.totalBytes)) }
        return DownloadEngine(
            probe, DocumentSink(context, Uri.parse(location)),
            routes = { DownloadHub.networks.routes.value }, headers = item.headers,
        )
    }

    /** Skipped if the item was removed meanwhile (cancelled): nobody wants "failed" for something they cancelled. */
    private fun notifyResult(post: (Context) -> Unit) {
        appContext?.let { runCatching { post(it) } }
    }

    private fun saveHistory() {
        appContext?.let { HistoryStore.save(it, _items.value) }
    }
}
