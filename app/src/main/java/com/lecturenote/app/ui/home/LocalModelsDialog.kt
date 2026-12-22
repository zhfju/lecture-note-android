package com.lecturenote.app.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lecturenote.app.local.LocalModelId
import com.lecturenote.app.local.ModelManager
import com.lecturenote.app.local.ModelStatus
import com.lecturenote.app.ui.theme.Palette
import java.util.Locale

@Composable
fun LocalModelsDialog(
    modelManager: ModelManager,
    onDismiss: () -> Unit
) {
    val statuses by modelManager.statuses.collectAsState()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.SurfaceElevated,
        title = { Text("離線模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                LocalModelId.entries.forEach { modelId ->
                    val status = statuses[modelId] ?: ModelStatus.NotDownloaded
                    ModelRow(
                        modelId = modelId,
                        status = status,
                        onDownload = { modelManager.startDownload(modelId) },
                        onCancel = { modelManager.cancelDownload(modelId) },
                        onDelete = { modelManager.deleteModel(modelId) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("關閉", color = Palette.TextPrimary)
            }
        }
    )
}

@Composable
private fun ModelRow(
    modelId: LocalModelId,
    status: ModelStatus,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = modelId.displayName,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = modelId.subtitle,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            when (status) {
                is ModelStatus.NotDownloaded -> {
                    TextButton(onClick = onDownload) {
                        Text(
                            text = "下載 ${formatSize(modelId.approxSizeBytes)}",
                            color = Palette.Accent
                        )
                    }
                }
                is ModelStatus.Downloading -> {
                    TextButton(onClick = onCancel) {
                        Text("取消", color = Palette.TextMuted)
                    }
                }
                is ModelStatus.Ready -> {
                    TextButton(onClick = onDelete) {
                        Text("刪除", color = Palette.TextMuted)
                    }
                }
                is ModelStatus.Error -> {
                    TextButton(onClick = onDownload) {
                        Text("重試", color = Palette.Accent)
                    }
                }
            }
        }

        when (status) {
            is ModelStatus.Downloading -> {
                Spacer(modifier = Modifier.height(6.dp))
                if (status.extracting) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Palette.Accent,
                        trackColor = Palette.Background
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("解壓中...", style = MaterialTheme.typography.bodySmall)
                } else {
                    LinearProgressIndicator(
                        progress = { status.progress },
                        modifier = Modifier.fillMaxWidth(),
                        color = Palette.Accent,
                        trackColor = Palette.Background
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val pct = (status.progress * 100f).toInt()
                    Text(
                        text = "${formatSize(status.downloadedBytes)} / ${formatSize(status.totalBytes)} ($pct%)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            is ModelStatus.Ready -> {
                Text("已就緒", style = MaterialTheme.typography.bodySmall.copy(color = Palette.Accent))
            }
            is ModelStatus.Error -> {
                Text(
                    text = status.message,
                    style = MaterialTheme.typography.bodySmall.copy(color = Palette.RecordDot),
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            is ModelStatus.NotDownloaded -> Unit
        }
    }
}

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f MB", mb)
    }
}
