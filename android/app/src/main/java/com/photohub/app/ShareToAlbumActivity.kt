package com.photohub.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.photohub.app.data.ShareUpload
import com.photohub.app.ui.PhotoHubTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「共有」 from LINE and other apps → PhotoHub: the photos are sent to the Synology and put in an album (a new
 * one, named here, or one that exists). The files are copied first (the other app's permission ends when this
 * screen closes); a worker sends them, also after the screen is gone.
 */
class ShareToAlbumActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            else -> emptyList()
        }
        val app = application as PhotoHubApp
        if (uris.isEmpty()) { finish(); return }
        if (!kotlinx.coroutines.runBlocking { app.prefs.current() }.configured) {
            Toast.makeText(this, "先に PhotoHub でログインしてください", Toast.LENGTH_LONG).show()
            finish(); return
        }
        // where it came from: 「LINE 12/1」 as the name it suggests
        val from = referrer?.host?.let { pkg ->
            when {
                pkg.contains("naver.line") -> "LINE"
                else -> try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { null }
            }
        }
        val suggested = listOfNotNull(from, SimpleDateFormat("M/d", Locale.JAPAN).format(Date())).joinToString(" ")
        setContent {
            PhotoHubTheme {
                val albums by app.lists.albums.collectAsState()
                var name by remember { mutableStateOf(suggested) }
                var shared by remember { mutableStateOf(false) }
                var busy by remember { mutableStateOf(false) }
                fun go(albumId: Long?) {
                    busy = true
                    lifecycleScope.launch {
                        val n = withContext(Dispatchers.IO) { ShareUpload.enqueue(app, uris, albumId, name.trim(), shared) { u -> nameOf(u) } }
                        Toast.makeText(this@ShareToAlbumActivity,
                            if (n == 0) "写真を読み込めませんでした" else "$n 枚をスマホに保存しました（マイフォトに出ます）。Synology に送ったあとアルバムに入ります。進み具合は 設定 →「同期設定」で見られます",
                            Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
                AlertDialog(onDismissRequest = { finish() },
                    title = { Text("${uris.size} 枚を PhotoHub のアルバムへ") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(name, { name = it }, label = { Text("新しいアルバムの名前") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth())
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(shared, { shared = it })
                                Text("家族で共有するアルバムにする", style = MaterialTheme.typography.bodySmall)
                            }
                            // newest albums first
                            val list = albums.orEmpty().filter { it.origin !in setOf("digest", "trip", "person", "place", "growth",
                                "favorite", "event", "daily", "kind", "folder") }.sortedByDescending { it.id }
                            if (list.isNotEmpty()) Text("または、今あるアルバムに追加", style = MaterialTheme.typography.labelLarge)
                            LazyColumn(Modifier.heightIn(max = 240.dp)) {
                                items(list, key = { it.id }) { a ->
                                    Text(a.name + if (a.shared) "（家族）" else "", modifier = Modifier.fillMaxWidth()
                                        .clickable(enabled = !busy) { go(a.id) }.padding(vertical = 10.dp))
                                }
                            }
                        }
                    },
                    confirmButton = { TextButton(enabled = name.isNotBlank() && !busy, onClick = { go(null) }) { Text("新しいアルバムを作る") } },
                    dismissButton = { TextButton({ finish() }) { Text("やめる") } })
            }
        }
    }

    private fun nameOf(u: Uri): String? = try {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) { null }
}
