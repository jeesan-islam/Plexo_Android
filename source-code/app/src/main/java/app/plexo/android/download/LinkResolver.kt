package app.plexo.android.download

import java.net.URI
import java.net.URLEncoder

data class ResolvedLink(val url: String, val fromDrive: Boolean)

class UnsupportedLinkException(message: String) : Exception(message)

/**
 * Turns a Google Drive share link into a direct-download URL. `confirm=t` skips the "can't scan
 * this file for viruses" page Drive shows for big files, which would otherwise be saved as the file.
 */
object LinkResolver {
    private val fileId = Regex("""/file/d/([A-Za-z0-9_-]+)""")
    private val idParam = Regex("""(?:^|[?&])id=([A-Za-z0-9_-]+)""")
    private val resourceKeyParam = Regex("""(?:^|[?&])resourcekey=([A-Za-z0-9_-]+)""")

    /** The first http(s) link inside shared text such as "Title https://example.com/a.zip", without trailing punctuation. */
    fun firstUrl(text: String?): String? =
        text?.let { Regex("""https?://[^\s<>"']+""").find(it)?.value?.trimEnd('.', ',', ')', ';', '!', '?') }

    fun resolve(input: String): ResolvedLink {
        val link = input.trim()
        val uri = runCatching { URI(link) }.getOrNull() ?: return ResolvedLink(link, false)
        val host = uri.host?.lowercase() ?: return ResolvedLink(link, false)
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery.orEmpty()

        when (host) {
            "drive.google.com" -> {
                if (path.startsWith("/drive/folders") || path.startsWith("/folders")) {
                    throw UnsupportedLinkException("This is a Google Drive folder. Open a single file and share that.")
                }
                val id = fileId.find(path)?.groupValues?.get(1) ?: idParam.find(query)?.groupValues?.get(1)
                    ?: return ResolvedLink(link, false)
                return ResolvedLink(direct(id, resourceKeyParam.find(query)?.groupValues?.get(1)), true)
            }
            "docs.google.com" -> {
                if (path.startsWith("/uc")) {
                    val id = idParam.find(query)?.groupValues?.get(1) ?: return ResolvedLink(link, false)
                    return ResolvedLink(direct(id, resourceKeyParam.find(query)?.groupValues?.get(1)), true)
                }
                if (Regex("""^/(document|spreadsheets|presentation|forms)/""").containsMatchIn(path)) {
                    throw UnsupportedLinkException("This is a Google document, not a file Plexo can download.")
                }
            }
        }
        return ResolvedLink(link, false)
    }

    private fun direct(id: String, resourceKey: String?): String {
        val base = "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
        return if (resourceKey == null) base else "$base&resourcekey=${URLEncoder.encode(resourceKey, "UTF-8")}"
    }
}
