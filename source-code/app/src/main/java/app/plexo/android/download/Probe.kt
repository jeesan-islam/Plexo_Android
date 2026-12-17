package app.plexo.android.download

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder

data class ProbeResult(
    val finalUrl: String,
    /** 0 when the server didn't say. */
    val totalBytes: Long,
    val splittable: Boolean,
    val fileName: String,
    val etag: String?,
    val contentType: String? = null,
) {
    /** The link is an ordinary web page, not a file. */
    val isWebPage: Boolean get() = contentType?.startsWith("text/html", ignoreCase = true) == true
}

/** Port of probe.ts for plain HTTP(S): a small ranged GET tells us size, range support and name. */
object Probe {
    private const val PROBE_RANGE_END = 1023 // not 0 or 1: some hosts answer those with the whole file (#101)

    /** [rejectHtml]: the link should be a file, so a web page back means it isn't reachable (Drive login/quota page). */
    fun run(client: OkHttpClient, url: String, rejectHtml: Boolean = false, headers: Map<String, String> = emptyMap()): ProbeResult {
        val request = Request.Builder().url(url).applyHeaders(headers).header("Range", "bytes=0-$PROBE_RANGE_END").build()
        client.newCall(request).execute().use { resp ->
            if (rejectHtml && resp.header("Content-Type")?.startsWith("text/html", ignoreCase = true) == true) {
                throw IOException("Google Drive returned a web page. Make sure the file is shared as 'Anyone with the link'.")
            }
            // OkHttp follows redirects itself (up to 20); resp.request.url is where we ended up.
            val finalUrl = resp.request.url.toString()
            val etag = resp.header("ETag")
            val type = resp.header("Content-Type")
            val name = fileName(resp.header("Content-Disposition"), finalUrl)
            return when (resp.code) {
                206 -> {
                    val total = parseTotal(resp.header("Content-Range"))
                    ProbeResult(finalUrl, total ?: 0, total != null, name, etag, type)
                }
                200 -> ProbeResult(finalUrl, resp.header("Content-Length")?.toLongOrNull() ?: 0, false, name, etag, type)
                else -> throw IOException("Server answered ${resp.code}")
            }
        }
    }

    /** Browser-supplied headers (cookies, user agent, referer) so downloads that need a login still work. */
    fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder {
        headers.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) header(name, value) }
        return this
    }

    /** `Content-Range: bytes 0-1023/12345` -> 12345; null for `*` or a malformed value. */
    fun parseTotal(header: String?): Long? {
        val match = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE).find(header ?: return null)
            ?: return null
        return match.groupValues[3].toLongOrNull()
    }

    fun fileName(contentDisposition: String?, url: String): String {
        contentDisposition?.let { cd ->
            Regex("""filename\*=UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let {
                return sanitize(URLDecoder.decode(it.groupValues[1], "UTF-8"))
            }
            Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(cd)?.let {
                return sanitize(it.groupValues[1])
            }
        }
        val path = url.substringBefore('?').substringAfterLast('/')
        return sanitize(URLDecoder.decode(path, "UTF-8")).ifBlank { "download" }
    }

    private fun sanitize(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("""[\u0000-\u001f<>:"|?*]"""), "_").trim()
}
