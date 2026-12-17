package com.photohub.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.photohub.app.PhotoHubApp
import com.photohub.app.data.AppLog
import com.photohub.app.data.api.LogSummary
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/**
 * 「エラーの記録」: what the family's phones reported to the Synology in the last week —
 * stops (grouped by where they happened), errors, and how long things take (slowest first).
 * The copy button puts it all in one text to send to whoever looks after the app.
 */
@Composable
fun LogScreen() {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as PhotoHubApp
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf<LogSummary?>(null) }
    var msg by remember { mutableStateOf<String?>("読み込み中…") }
    var open by remember { mutableStateOf<String?>(null) }   // the item whose every occurrence is shown
    open?.let { w -> LogDetailDialog(w) { open = null } }
    LaunchedEffect(refresh) {
        val api = app.net.api()
        if (api == null) { msg = "Synologyにつながると表示されます"; return@LaunchedEffect }
        try { AppLog.upload(api, com.photohub.app.data.deviceName(app)) } catch (_: Exception) {}   // this phone's latest first
        try { data = api.logSummary(7); msg = null }
        catch (e: retrofit2.HttpException) { msg = if (e.code() == 404) "Synology側が古い版です。新しい版になると表示されます" else "読めませんでした（HTTP ${e.code()}）" }
        catch (e: Exception) { msg = "読めませんでした（${e.message}）" }
    }
    val d = data
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        Text("アプリが止まったり、処理に失敗したり、時間がかかったりした記録です。下は、この1週間に家族のスマホがSynologyに送った記録です（Synologyの中だけに14日間残ります）。" +
            "止まった・失敗した・時間がかかった処理を、多い順・遅い順に並べています。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = d != null, onClick = {
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PhotoHub エラーの記録", asText(d!!)))
                msg = "コピーしました。そのまま貼り付けて送れます"
            }) { Text("まとめてコピー") }
            OutlinedButton({ msg = "読み込み中…"; refresh++ }) { Text("更新") }
        }
        // after fixing something: count again from now (the records stay 14 days on the Synology)
        val admin by androidx.compose.runtime.produceState(false) { value = try { app.net.api()?.me()?.admin == true } catch (_: Exception) { false } }
        var askReset by remember { mutableStateOf(false) }
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(d?.since?.takeIf { it > 0 }?.let { "${when_(it)} から数えています" } ?: "この1週間の記録です",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (admin) androidx.compose.material3.TextButton({ askReset = true }) { Text("ここから数え直す") }
            if (admin) androidx.compose.material3.TextButton({
                com.photohub.app.data.LogExportWorker.runNow(ctx)
                msg = "Googleドライブに「PhotoHub-エラーの記録.txt」として書き出します（新しいエラーがあった日は自動でも書き出し、週に1回 Claude が読んで直します）"
            }) { Text("ドライブへ") }
        }
        // when the daily export last reached Drive, last found nothing new, or why the last try did not
        if (admin) {
            val ex = remember(refresh, msg) { com.photohub.app.data.LogExportState(ctx) }
            Text("ドライブへの書き出し（新しいエラーがあった日だけ1日1回）：" +
                (if (ex.okAt > 0) "最後 ${when_(ex.okAt)}" else "まだ書き出していません") +
                (if (ex.quietAt > ex.okAt) "\n${when_(ex.quietAt)} に確認：新しいエラーはありませんでした" else "") +
                (ex.why?.let { "\n前回の試し ${when_(ex.tryAt)}：$it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (ex.why != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp))
        }
        if (askReset) androidx.compose.material3.AlertDialog(onDismissRequest = { askReset = false },
            title = { Text("ここから数え直しますか？") },
            text = { Text("今までの止まった・失敗した・時間がかかった記録を一覧から外し、これから起きた分だけを数えます。家族全員のスマホの分です。" +
                "記録そのものは Synology に14日間残ります。") },
            confirmButton = { androidx.compose.material3.TextButton({
                askReset = false
                scope.launch {
                    msg = try { app.net.api()!!.logReset(); refresh++; "ここから数え直します" }
                          catch (e: retrofit2.HttpException) { if (e.code() == 404) "Synology側が古い版です" else "できませんでした（HTTP ${e.code()}）" }
                          catch (e: Exception) { "できませんでした（${e.message}）" }
                }
            }) { Text("数え直す") } },
            dismissButton = { androidx.compose.material3.TextButton({ askReset = false }) { Text("やめる") } })
        msg?.let { Text(it, Modifier.padding(16.dp, 8.dp)) }

        // this phone's last stop, straight from the phone (also when the Synology cannot be reached)
        var local by remember { mutableStateOf(com.photohub.app.CrashLog.read(ctx)) }
        local?.let { t ->
            SectionTitle("このスマホで前回うまく動かなかったこと")
            Group {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(t.lineSequence().first(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(t.lines().drop(1).take(6).joinToString("\n"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({
                            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("PhotoHub", t))
                            msg = "コピーしました"
                        }) { Text("コピー") }
                        OutlinedButton({ com.photohub.app.CrashLog.clear(ctx); local = null }) { Text("確認したので消す") }
                    }
                }
            }
        }
        if (d == null) return@Column

        SectionTitle("スマホごと")
        Group {
            if (d.devices.isEmpty()) Text("まだ記録がありません", Modifier.padding(16.dp))
            d.devices.forEach { v ->
                Line(v.device, "v${v.version ?: "?"}・最後 ${when_(v.last)}・停止 ${v.stops} 回・失敗 ${v.errors} 回")
            }
        }
        SectionTitle("止まった（${d.stops.sumOf { it.count }} 回）")
        Group {
            if (d.stops.isEmpty()) Text("ありません", Modifier.padding(16.dp))
            d.stops.forEach { g -> Line("${g.count} 回・${when_(g.last)}・v${g.version ?: "?"}", g.what) { open = g.what } }
        }
        SectionTitle("うまくいかなかった処理")
        Group {
            if (d.errors.isEmpty()) Text("ありません", Modifier.padding(16.dp))
            d.errors.forEach { g -> Line(g.what, "${g.count} 回・最後 ${when_(g.last)}" +
                g.sample.lines().firstOrNull()?.takeIf { it.isNotBlank() }?.let { "\n${it.take(120)}" }.orEmpty()) { open = g.what } }
        }
        SectionTitle("かかった時間（遅い順）")
        Group {
            if (d.timing.isEmpty()) Text("まだ記録がありません", Modifier.padding(16.dp))
            d.timing.forEach { t ->
                Line(t.name, "ふつう ${sec(t.median)}・遅いとき ${sec(t.p95)}・最大 ${sec(t.max)}（${t.count} 回）")
            }
        }
    }
}

@Composable
private fun Line(title: String, sub: String, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onClick != null) androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Default.ChevronRight, "くわしく",
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One item of the record: every time it happened, which phone, which version, and the whole message. */
@Composable
private fun LogDetailDialog(what: String, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val app = ctx.applicationContext as com.photohub.app.PhotoHubApp
    var items by remember { mutableStateOf<List<com.photohub.app.data.api.LogDetail>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(what) {
        items = try { app.net.api()?.logDetail(what)?.items ?: emptyList() } catch (e: retrofit2.HttpException) {
            err = if (e.code() == 404) "Synology側が古い版です（新しい版に入れ替わると見られます）" else "読み込めませんでした（HTTP ${e.code()}）"; emptyList()
        } catch (e: Exception) { err = "Synologyにつながりません"; emptyList() }
    }
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss,
        title = { Text(what, style = MaterialTheme.typography.titleMedium) },
        text = {
            val list = items
            when {
                list == null -> Text("読み込み中…")
                err != null -> Text(err!!)
                list.isEmpty() -> Text("記録がありません")
                else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    items(list.size) { i ->
                        val it = list[i]
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text("${when_(it.at)}・${it.device}・v${it.version ?: "?"}", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary)
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(it.msg.ifBlank { "（くわしい内容は記録されていません）" }, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (i < list.size - 1) androidx.compose.material3.HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onDismiss) { Text("閉じる") } },
        dismissButton = {
            if (!items.isNullOrEmpty()) androidx.compose.material3.TextButton({
                val text = "PhotoHub エラーの記録：$what\n\n" + items!!.joinToString("\n\n") { "${when_(it.at)}・${it.device}・v${it.version ?: "?"}\n${it.msg}" }
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PhotoHub", text))
                android.widget.Toast.makeText(ctx, "コピーしました", android.widget.Toast.LENGTH_SHORT).show()
            }) { Text("コピー") }
        })
}

private fun sec(ms: Long) = if (ms < 1000) "$ms ms" else "%.1f 秒".format(ms / 1000.0)

private fun when_(ms: Long): String = if (ms <= 0) "?" else
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).let { "%d/%d %d:%02d".format(it.monthValue, it.dayOfMonth, it.hour, it.minute) }

fun asText(d: LogSummary): String = buildString {
    append("PhotoHub エラーの記録（${d.days}日間）\n\n[スマホ]\n")
    d.devices.forEach { append("- ${it.device} v${it.version} 停止${it.stops} 失敗${it.errors} 最後${when_(it.last)}\n") }
    append("\n[止まった]\n")
    d.stops.forEach { append("- ${it.count}回 v${it.version} ${it.what}\n${it.sample.lines().take(12).joinToString("\n") { l -> "    $l" }}\n") }
    if (d.since > 0) append("（${when_(d.since)} から数えています）\n")
    append("\n[失敗]\n")
    // with what it said last time (the reason: HTTP code, quota, time-out ...)
    d.errors.forEach { append("- ${it.count}回 ${it.what}" + it.sample.lines().firstOrNull()?.takeIf { s -> s.isNotBlank() }?.let { s -> "\n    ${s.take(160)}" }.orEmpty() + "\n") }
    append("\n[時間]\n")
    d.timing.forEach { append("- ${it.name}: 中央${it.median}ms p95 ${it.p95}ms 最大${it.max}ms (${it.count}回)\n") }
}
