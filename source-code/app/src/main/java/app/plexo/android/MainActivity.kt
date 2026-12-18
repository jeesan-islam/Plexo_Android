package app.plexo.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.plexo.android.download.DownloadManager
import app.plexo.android.download.LinkResolver
import app.plexo.android.download.Probe
import app.plexo.android.download.SaveSettings
import app.plexo.android.download.Storage
import app.plexo.android.adblock.AdBlocker
import app.plexo.android.network.NetworkSettings
import app.plexo.android.service.DownloadService
import app.plexo.android.ui.AddLinkSheet
import app.plexo.android.ui.DownloadsScreen
import app.plexo.android.ui.PlexoTheme
import app.plexo.android.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        NetworkSettings.init(this)
        DownloadManager.init(this)
        if (savedInstanceState == null) IncomingLinks.offer(intent) // not again after a rotation
        ThemeSettings.init(this)
        AdBlocker.init(this)
        setContent {
            val mode by ThemeSettings.mode.collectAsStateWithLifecycle()
            val dark = when (mode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                // Status and navigation bar icons must contrast with the app's theme, not the phone's.
                val bars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            val pureBlack by ThemeSettings.pureBlack.collectAsStateWithLifecycle()
            PlexoTheme(dark, pureBlack) { Screen() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        IncomingLinks.offer(intent)
    }
}

@Composable
private fun Screen() {
    val context = LocalContext.current
    var url by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    /** The link (and browser headers) waiting for the user to pick where to save it. */
    // Saveable: Android may rebuild the screen while the folder picker is open.
    var pendingLink by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingHeaders by rememberSaveable { mutableStateOf(HashMap<String, String>()) }
    val crash by CrashLog.report.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val client by remember { lazy { OkHttpClient() } }

    val saveAs = rememberLauncherForActivityResult(SaveAs { SaveSettings.lastLocation(context) }) { uri ->
        val link = pendingLink
        val headers = pendingHeaders
        pendingLink = null
        pendingHeaders = HashMap()
        if (uri != null && link != null) {
            Storage.keepAccess(context, uri)
            SaveSettings.setLastLocation(context, uri)
            DownloadService.add(context, link, uri.toString(), Storage.displayName(context, uri) ?: "download", headers)
            url = ""
            tab = 0 // show the new download
        }
    }

    fun requestSave(link: String, name: String, headers: Map<String, String>) {
        pendingLink = link
        pendingHeaders = HashMap(headers)
        saveAs.launch(name)
    }

    // Downloads the in-app browser catches go straight to the "save as" dialog.
    val browser = rememberBrowser { caught -> requestSave(caught.url, caught.name, caught.headers) }

    /** Asks the server for the file's name first, so the "save as" dialog opens with it filled in. */
    fun startAdd(link: String = url.trim()) {
        message = null
        checking = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val resolved = LinkResolver.resolve(link)
                    Probe.run(client, resolved.url, resolved.fromDrive)
                }
            }
            checking = false
            result.onSuccess { probe ->
                adding = false
                if (probe.isWebPage) {
                    // An ordinary web page, not a file: show it in the browser, which catches any download on it.
                    browser.open(link)
                    tab = 1
                } else {
                    DownloadManager.rememberCheck(link, probe)
                    requestSave(link, probe.fileName, emptyMap())
                }
            }.onFailure { message = it.message ?: "Couldn't check that link" }
        }
    }

    // A link sent by Firefox or the Share sheet goes straight to the "save as" dialog.
    val incoming by IncomingLinks.link.collectAsStateWithLifecycle()
    LaunchedEffect(incoming) {
        incoming?.let {
            IncomingLinks.consume()
            tab = 0
            url = it
            adding = true // shows that the link is being checked, or why it failed
            startAdd(it)
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0, onClick = { tab = 0 }, label = { Text("Downloads") },
                    icon = { Icon(ImageVector.vectorResource(R.drawable.ic_download), null) },
                )
                NavigationBarItem(
                    selected = tab == 1, onClick = { tab = 1 }, label = { Text("Browser") },
                    icon = { Icon(ImageVector.vectorResource(R.drawable.ic_globe), null) },
                )
                NavigationBarItem(
                    selected = tab == 2, onClick = { tab = 2 }, label = { Text("Settings") },
                    icon = { Icon(Icons.Filled.Settings, null) },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            crash?.let { report ->
                CrashCard(report) { CrashLog.clear(context) }
            }
            when (tab) {
                1 -> BrowserScreen(browser, active = true)
                2 -> SettingsScreen()
                else -> DownloadsScreen(onAdd = { message = null; adding = true })
            }
        }
    }

    if (adding) {
        AddLinkSheet(
            url = url, onUrl = { url = it; message = null }, checking = checking, message = message,
            onAdd = { startAdd() }, onDismiss = { adding = false },
        )
    }
}

/** Shown after something went wrong, so the report can be copied and sent to the developer. */
@Composable
private fun CrashCard(report: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth().padding(8.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Plexo ran into a problem", style = MaterialTheme.typography.titleSmall)
            Text(report.takeLast(1500), style = MaterialTheme.typography.bodySmall, maxLines = 6)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Plexo crash report", report))
                    Toast.makeText(context, "Report copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy") }
                OutlinedButton(onClick = onDismiss) { Text("Dismiss") }
            }
        }
    }
}

/** The system "save as" dialog, opened at the folder used last and with the file's own type. */
private class SaveAs(private val lastLocation: () -> Uri?) : ActivityResultContracts.CreateDocument("*/*") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).setType(Storage.mimeFor(input)).also { intent ->
            lastLocation()?.let { intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        }
}
