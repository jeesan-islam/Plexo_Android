package app.plexo.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.plexo.android.R
import app.plexo.android.download.DownloadItem
import app.plexo.android.download.DownloadManager
import app.plexo.android.download.ItemState
import app.plexo.android.download.Storage
import app.plexo.android.service.DownloadService
import java.text.DateFormat
import java.util.Date

@Composable
fun DownloadsScreen(onAdd: () -> Unit) {
    // Collected here and not higher up: it changes twice a second while downloading.
    val downloads by DownloadManager.items.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 96.dp), // clear of the + button
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Plexo", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                    if (downloads.any { it.state == ItemState.DONE || it.state == ItemState.FAILED }) {
                        TextButton(onClick = { DownloadManager.clearFinished() }) { Text("Clear finished") }
                    }
                }
            }
            if (downloads.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(top = 96.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            ImageVector.vectorResource(R.drawable.ic_download), null,
                            Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary,
                        )
                        Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Tap + to paste a link, or use the Browser.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(downloads.reversed(), key = { it.id }) { DownloadCard(it) }
        }
        FloatingActionButton(
            onClick = onAdd,
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) { Icon(Icons.Filled.Add, "Add download") }
    }
}

/** The bottom sheet for pasting a link. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddLinkSheet(
    url: String,
    onUrl: (String) -> Unit,
    checking: Boolean,
    message: String?,
    onAdd: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Add download", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(
                value = url, onValueChange = onUrl, label = { Text("Download link") },
                supportingText = { Text("Google Drive share links work") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = onAdd,
                enabled = url.trim().startsWith("http") && !checking,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (checking) "Checking the link…" else "Download") }
        }
    }
}

/** A drawing that says what kind of file it is, from the name's extension. */
private fun iconFor(name: String): Int {
    val type = Storage.mimeFor(name)
    val extension = name.substringAfterLast('.', "").lowercase()
    return when {
        type.startsWith("video/") -> R.drawable.ic_file_video
        type.startsWith("audio/") -> R.drawable.ic_file_audio
        type.startsWith("image/") -> R.drawable.ic_file_image
        extension in setOf("zip", "rar", "7z", "tar", "gz", "xz", "iso") -> R.drawable.ic_file_archive
        extension == "apk" -> R.drawable.ic_file_app
        else -> R.drawable.ic_file
    }
}

@Composable
private fun Action(icon: ImageVector, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, description) }
}

@Composable
private fun DownloadCard(item: DownloadItem) {
    val context = LocalContext.current
    val p = item.progress
    var confirmDelete by remember { mutableStateOf(false) }
    val icon = remember(item.name) { iconFor(item.name) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(44.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(ImageVector.vectorResource(icon), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(statusLine(item), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (item.state == ItemState.RUNNING || item.state == ItemState.PAUSED || item.state == ItemState.PREPARING) {
                if (p.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { p.downloadedBytes.toFloat() / p.totalBytes }, modifier = Modifier.fillMaxWidth(),
                    )
                } else if (item.state != ItemState.PAUSED) {
                    LinearProgressIndicator(Modifier.fillMaxWidth()) // size unknown
                }
            }
            if (item.state == ItemState.RUNNING) {
                p.routes.forEach {
                    Text(
                        "${it.label}  ·  ${mb(it.bytesPerSec)} MB/s  ·  ${mb(it.bytes)} MB  ·  ${it.streams} streams",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            item.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when (item.state) {
                    ItemState.QUEUED, ItemState.PREPARING, ItemState.RUNNING -> {
                        Action(ImageVector.vectorResource(R.drawable.ic_pause), "Pause") { DownloadManager.pause(item.id) }
                        Action(Icons.Filled.Close, "Cancel") { DownloadManager.cancel(item.id) }
                    }
                    ItemState.PAUSED -> {
                        Action(Icons.Filled.PlayArrow, "Resume") { DownloadService.resume(context, item.id) }
                        Action(Icons.Filled.Close, "Cancel") { DownloadManager.cancel(item.id) }
                    }
                    ItemState.FAILED -> {
                        Action(Icons.Filled.Refresh, "Retry") { DownloadService.resume(context, item.id) }
                        Action(Icons.Filled.Close, "Remove") { DownloadManager.remove(item.id) }
                    }
                    ItemState.DONE -> {
                        Action(ImageVector.vectorResource(R.drawable.ic_open), "Open") { openFile(context, item.path, item.name) }
                        Action(Icons.Filled.Delete, "Delete file") { confirmDelete = true }
                        Action(Icons.Filled.Close, "Remove from list") { DownloadManager.remove(item.id) }
                    }
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete file?") },
            text = { Text("${item.name} will be removed from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    DownloadManager.deleteFile(item.id)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Keep") } },
        )
    }
}

private fun statusLine(item: DownloadItem): String {
    val p = item.progress
    val percent = if (p.totalBytes > 0) "${p.downloadedBytes * 100 / p.totalBytes}%  ·  " else ""
    val amount = if (p.totalBytes > 0) "${mb(p.downloadedBytes)} / ${mb(p.totalBytes)} MB" else "${mb(p.downloadedBytes)} MB"
    return when (item.state) {
        ItemState.QUEUED -> "Waiting in the queue"
        ItemState.PREPARING -> "Checking the link…"
        ItemState.RUNNING -> "$percent$amount  ·  ${mb(p.bytesPerSec)} MB/s"
        ItemState.PAUSED -> "Paused  ·  $percent$amount"
        ItemState.FAILED -> "Failed"
        ItemState.DONE -> "${mb(p.totalBytes)} MB  ·  " +
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.finishedAt))
    }
}

private fun openFile(context: Context, location: String?, name: String) {
    val uri = location?.let { Uri.parse(it) }
    if (uri == null || !Storage.exists(context, uri)) {
        Toast.makeText(context, "The file is no longer there", Toast.LENGTH_SHORT).show()
        return
    }
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, Storage.mimeFor(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}

private fun mb(bytes: Long): String = "%.1f".format(bytes / 1_048_576.0)
