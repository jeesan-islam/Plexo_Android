package app.plexo.android

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Date
import kotlin.concurrent.thread

/** Keeps what went wrong last time, so the user can copy it from the app. Nothing is sent anywhere. */
object CrashLog {
    private const val FILE = "last_crash.txt"
    private const val MAX_CHARS = 8000

    private val _report = MutableStateFlow<String?>(null)
    /** What went wrong before this start, once it has been read. */
    val report: StateFlow<String?> = _report

    private fun file(context: Context) = File(context.filesDir, FILE)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, "Crash on thread ${thread.name}", error)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Never throws: it runs while things are already going wrong. */
    fun record(context: Context, what: String, error: Throwable) {
        runCatching { append(context, "$what\n${error.stackTraceToString()}") }
    }

    private fun append(context: Context, text: String) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val entry = "${Date()}  Plexo $version  Android ${Build.VERSION.RELEASE}  ${Build.MANUFACTURER} ${Build.MODEL}\n$text\n"
        val old = file(context).takeIf { it.exists() }?.readText().orEmpty()
        file(context).writeText((old + scrub(entry).take(MAX_CHARS)).takeLast(MAX_CHARS * 2))
    }

    /** Addresses keep their host and path only; anything after `?` or `#` (tokens) and cookies are removed. */
    fun scrub(text: String): String = text
        .replace(Regex("""(https?://[^\s?#]+)[?#]\S*"""), "$1?…")
        .replace(Regex("""(?i)(cookie|authorization):.*"""), "$1: …")

    /**
     * Adds Android's own record of how the app died (Android 11+). This catches native crashes and
     * system kills that the handler above never sees. Call once per process start.
     */
    private fun collectExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val prefs = context.getSharedPreferences("crash_log", Context.MODE_PRIVATE)
            val seen = prefs.getLong("seen", 0)
            val manager = context.getSystemService(ActivityManager::class.java)
            val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 5).filter { it.timestamp > seen }
            val newest = exits.maxOfOrNull { it.timestamp } ?: return
            prefs.edit().putLong("seen", newest).apply()
            exits.filter(::isFailure).forEach {
                append(context, "Android says the app ended: reason ${it.reason}, status ${it.status}, ${it.description} at ${Date(it.timestamp)}")
            }
        }
    }

    private fun isFailure(exit: ApplicationExitInfo): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        return when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> true
            // Killed while in use or downloading; a cached app being reclaimed is normal.
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_OTHER -> exit.importance <= RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
            else -> false
        }
    }

    /** Reads last time's report off the main thread, so it doesn't slow the app's start. */
    fun loadInBackground(context: Context) = thread(name = "crash-log") {
        collectExitReasons(context)
        _report.value = runCatching { file(context).takeIf { it.exists() }?.readText() }.getOrNull()
    }

    fun clear(context: Context) {
        _report.value = null
        file(context).delete()
    }
}

class PlexoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        CrashLog.loadInBackground(this)
    }
}
