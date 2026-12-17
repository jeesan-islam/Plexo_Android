package app.plexo.android.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.Closeable
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Where a download is saved: a document the user created in Android's "save as" dialog. */
object Storage {
    /** The mime type matching the file name's extension, so the system doesn't add its own (".bin"). */
    fun mimeFor(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    fun exists(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    /** Removes the file (a cancelled download's leftovers, or "Delete file"). Silent if it is already gone. */
    fun delete(context: Context, location: String) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(location)) }
    }

    /** Keeps access to the file after the app restarts, so the history can still open it. */
    fun keepAccess(context: Context, uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }
}

/** Where the engine puts a file's bytes. */
fun interface Sink {
    fun open(totalBytes: Long): OpenedSink
}

open class OpenedSink(private val channel: FileChannel, private val closeables: List<Closeable>) : Closeable {
    /** Writes all of [bytes] at [position]; a channel may take only part of it in one go. */
    open fun write(bytes: ByteBuffer, position: Long) {
        var at = position
        while (bytes.hasRemaining()) at += channel.write(bytes, at)
    }

    override fun close() {
        closeables.forEach { runCatching { it.close() } }
    }
}

/** A file the user picked, opened for writing at any position (the engine writes blocks out of order). */
class DocumentSink(private val context: Context, private val uri: Uri) : Sink {
    override fun open(totalBytes: Long): OpenedSink {
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IOException("Can't open the save location. Choose it again.")
        val out = FileOutputStream(pfd.fileDescriptor)
        // Reserve the full size up front. Not every storage provider allows it; writing still works without.
        if (totalBytes > 0) runCatching { Os.ftruncate(pfd.fileDescriptor, totalBytes) }
        return OpenedSink(out.channel, listOf(out, pfd))
    }
}
