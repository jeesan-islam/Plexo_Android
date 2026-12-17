package app.plexo.android.download

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class ItemState { QUEUED, PREPARING, RUNNING, PAUSED, DONE, FAILED }

data class DownloadItem(
    val id: String,
    val url: String,
    val name: String,
    /** The file the user chose in the "save as" dialog, as a content:// address. */
    val path: String?,
    val state: ItemState,
    val progress: Progress = Progress(),
    val error: String? = null,
    val finishedAt: Long = 0,
    /** Cookies, user agent and referer from the in-app browser. Kept in memory only, never saved to history. */
    val headers: Map<String, String> = emptyMap(),
) {
    val active: Boolean get() = state == ItemState.QUEUED || state == ItemState.PREPARING || state == ItemState.RUNNING
}

/** Remembers where the last download was saved, so the next "save as" dialog opens there. */
object SaveSettings {
    fun lastLocation(context: Context): Uri? =
        prefs(context).getString("lastLocation", null)?.let { Uri.parse(it) }

    fun setLastLocation(context: Context, uri: Uri) {
        prefs(context).edit().putString("lastLocation", uri.toString()).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("save_settings", Context.MODE_PRIVATE)
}

/** How many downloads run at once; the rest wait in the queue. */
object QueueSettings {
    private var prefs: SharedPreferences? = null
    private val _maxConcurrent = MutableStateFlow(2)
    val maxConcurrent: StateFlow<Int> = _maxConcurrent.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("queue_settings", Context.MODE_PRIVATE)
        prefs = p
        _maxConcurrent.value = p.getInt("maxConcurrent", 2).coerceIn(1, 3)
    }

    @Synchronized
    fun setMaxConcurrent(value: Int) {
        _maxConcurrent.value = value.coerceIn(1, 3)
        prefs?.edit()?.putInt("maxConcurrent", _maxConcurrent.value)?.apply()
    }
}

/** Finished downloads, kept across app restarts. Unfinished ones are not kept (closing the app stops them). */
object HistoryStore {
    fun encode(items: List<DownloadItem>): String = JSONArray().also { array ->
        items.filter { it.state == ItemState.DONE }.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id).put("url", it.url).put("name", it.name).put("path", it.path ?: "")
                    .put("size", it.progress.totalBytes).put("at", it.finishedAt),
            )
        }
    }.toString()

    fun decode(json: String?): List<DownloadItem> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val size = o.optLong("size")
                DownloadItem(
                    id = o.getString("id"), url = o.optString("url"), name = o.getString("name"),
                    path = o.optString("path").ifBlank { null }, state = ItemState.DONE,
                    progress = Progress(totalBytes = size, downloadedBytes = size, state = Progress.State.DONE),
                    finishedAt = o.optLong("at"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("history", Context.MODE_PRIVATE)

    /** Files deleted outside the app are still listed here; DownloadManager checks for them in the background. */
    fun load(context: Context): List<DownloadItem> = decode(prefs(context).getString("items", null))
        .filter { it.path?.startsWith("content:") == true }

    fun save(context: Context, items: List<DownloadItem>) {
        prefs(context).edit().putString("items", encode(items)).apply()
    }
}
