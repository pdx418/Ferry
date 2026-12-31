package com.lsdlite.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lsdlite.receive.ReceiveHistory
import com.lsdlite.receive.ReceivedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private suspend fun openReceived(ctx: Context, file: ReceivedFile, share: Boolean) {
    val uri = Uri.parse(file.uri)
    val mime = withContext(Dispatchers.IO) {
        runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { ctx.contentResolver.getType(uri) ?: "*/*" }
        }.getOrNull()
    }
    if (mime == null) {
        Toast.makeText(ctx, "文件已移动、删除或无法访问", Toast.LENGTH_SHORT).show()
        return
    }
    val intent = if (share) {
        Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
    } else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    intent.clipData = ClipData.newRawUri(file.name, uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { ctx.startActivity(if (share) Intent.createChooser(intent, "分享文件") else intent) }
        .onFailure { Toast.makeText(ctx, "没有可用的应用", Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun ReceiveHistorySheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Ferry.colors
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ReceiveHistory.load(ctx) } }
    val files by ReceiveHistory.items.collectAsState()
    val date = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    var clear by remember { mutableStateOf(false) }
    FerrySheet(onDismiss) {
        SheetHeader("接收历史", "最多保留 ${ReceiveHistory.limit(ctx)} 条 · 清空记录会保留文件", onDismiss) {
            if (files.isNotEmpty()) PillButton("清空", { clear = true }, style = PillStyle.Neutral)
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (files.isEmpty()) item { Text("还没有收到文件", color = c.text2, modifier = Modifier.padding(18.dp)) }
            items(files, key = { it.uri }) { file ->
                FerryCard {
                    Text(file.name, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    if (file.reused) Tag("内容已校验 · 秒传", c.onAccentSoft, c.accentSoft)
                    Text("${file.from} · ${file.channel} · ${humanSize(file.size)} · ${date.format(Date(file.time))}",
                        fontSize = 12.sp, color = c.text2)
                    Text(if (file.imported) "迁移记录 · 原位置　${file.folder}" else "位置　${file.folder}",
                        fontSize = 13.sp, color = c.text2)
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!file.imported) {
                            PillButton("打开", { scope.launch { openReceived(ctx, file, false) } })
                            PillButton("分享", { scope.launch { openReceived(ctx, file, true) } })
                        }
                        PillButton("移除记录", { ReceiveHistory.remove(ctx, file) }, style = PillStyle.Neutral)
                    }
                }
            }
        }
    }
    if (clear) AlertDialog(
        onDismissRequest = { clear = false }, containerColor = c.surface,
        title = { Text("清空接收历史？") }, text = { Text("已保存的文件会保留。") },
        confirmButton = { TextButton({ ReceiveHistory.remove(ctx); clear = false }) { Text("清空") } },
        dismissButton = { TextButton({ clear = false }) { Text("取消") } },
    )
}
