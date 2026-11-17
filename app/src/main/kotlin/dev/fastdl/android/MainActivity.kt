package dev.fastdl.android

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.fastdl.engine.Status

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        if (savedInstanceState == null) take(intent) // not again after a rotation
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Screen(onAdd = ::addLink)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** A link shared to FastDL, or opened with it. */
    private fun take(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        Regex("""https?://\S+""").find(text)?.value?.let(::addLink)
            ?: Toast.makeText(this, "No web link found in what was shared", Toast.LENGTH_LONG).show()
    }

    private fun addLink(url: String) {
        if (!Downloads.add(url)) Toast.makeText(this, "That isn't a web link (http:// or https://)", Toast.LENGTH_LONG).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Screen(onAdd: (String) -> Unit) {
    val rows by Downloads.rows.collectAsState()
    var link by remember { mutableStateOf("") }
    Scaffold(topBar = { TopAppBar(title = { Text("FastDL") }) }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 16.dp).fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = link, onValueChange = { link = it }, singleLine = true,
                    label = { Text("Paste a download link") }, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = { onAdd(link); link = "" }, enabled = link.isNotBlank()) { Text("Add") }
            }
            Spacer(Modifier.height(12.dp))
            if (rows.isEmpty()) {
                Text(
                    "No downloads yet. Paste a link above, or share one to FastDL from your browser.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(rows, key = { it.id }) { DownloadCard(it) }
            }
        }
    }
}

@Composable
private fun DownloadCard(row: DownloadRow) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(row.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            val size = row.size
            if (row.status == Status.DOWNLOADING || row.status == Status.PAUSED) {
                if (size != null && size > 0) {
                    LinearProgressIndicator(progress = { row.done.toFloat() / size }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(6.dp))
            }
            val amount = if (size != null) "${human(row.done)} of ${human(size)}" else human(row.done)
            val line = when (row.status) {
                Status.QUEUED -> "Waiting"
                Status.DOWNLOADING -> "$amount  ·  ${human(row.speed)}/s"
                Status.PAUSED -> "Paused  ·  $amount"
                Status.DONE -> row.savedTo?.let { "Saved to $it" } ?: "Saving to Downloads..."
                Status.ERROR -> "Error: ${row.error}"
            }
            Text(
                line, style = MaterialTheme.typography.bodySmall,
                color = if (row.status == Status.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                when (row.status) {
                    Status.DOWNLOADING -> TextButton(onClick = { Downloads.pause(row.id) }) { Text("Pause") }
                    Status.PAUSED, Status.ERROR -> TextButton(onClick = { Downloads.resume(row.id) }) { Text("Resume") }
                    else -> {}
                }
                TextButton(onClick = { Downloads.remove(row.id) }) { Text("Remove") }
            }
        }
    }
}
