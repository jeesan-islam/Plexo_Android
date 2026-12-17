package app.plexo.android

import android.content.Intent
import app.plexo.android.download.LinkResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Links handed to Plexo by another app: Firefox's "external download manager" chooser (an open-link
 * intent with the file's type) or the system Share sheet (text containing a link).
 */
object IncomingLinks {
    private val _link = MutableStateFlow<String?>(null)
    val link: StateFlow<String?> = _link.asStateFlow()

    fun offer(intent: Intent?) {
        linkFrom(intent)?.let { _link.value = it }
    }

    fun consume() {
        _link.value = null
    }

    fun linkFrom(intent: Intent?): String? = when (intent?.action) {
        Intent.ACTION_VIEW -> intent.dataString?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        Intent.ACTION_SEND -> LinkResolver.firstUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
        else -> null
    }
}
