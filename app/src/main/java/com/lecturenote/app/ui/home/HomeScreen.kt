package com.lecturenote.app.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.data.AppPreferences
import com.lecturenote.app.data.RecordingEntity
import com.lecturenote.app.export.ExportFormatter
import com.lecturenote.app.export.ExportKind
import com.lecturenote.app.export.rememberExportAction
import com.lecturenote.app.ui.theme.Palette
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun HomeScreen(
    app: LectureNoteApp,
    onStartRecording: () -> Unit,
    onOpenRecording: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val recordings by app.database.lectureDao().observeRecordings().collectAsState(initial = emptyList())
    val apiKey by app.preferences.apiKey.collectAsState()
    val textModel by app.preferences.textModel.collectAsState()

    var showSettings by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RecordingEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<RecordingEntity?>(null) }
    val startExport = rememberExportAction(app)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Minimal top bar: app mark + single settings gear
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "記",
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = { showSettings = true }) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "設定",
                        tint = if (apiKey.isBlank()) Palette.Accent else Palette.TextMuted
                    )
                }
            }

            if (recordings.isNotEmpty()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 260.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 24.dp,
                        end = 24.dp,
                        top = 8.dp,
                        bottom = 128.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(recordings, key = { it.id }) { rec ->
                        RecordingRowItem(
                            recording = rec,
                            onClick = { onOpenRecording(rec.id) },
                            onRename = { renameTarget = rec },
                            onExport = { kind -> startExport(rec, kind) },
                            onDelete = { deleteTarget = rec }
                        )
                    }
                }
            }
        }

        // Single centered circular record button
        FloatingActionButton(
            onClick = onStartRecording,
            shape = CircleShape,
            containerColor = Palette.Accent,
            contentColor = Color.White,
            elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 28.dp)
                .size(72.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = "開始錄音",
                modifier = Modifier.size(30.dp)
            )
        }
    }

    if (showSettings) {
        SettingsDialog(
            initialKey = apiKey,
            initialModel = textModel,
            onDismiss = { showSettings = false },
            onSave = { newKey, newModel ->
                app.preferences.setApiKey(newKey)
                app.preferences.setTextModel(newModel)
                showSettings = false
            }
        )
    }

    renameTarget?.let { target ->
        RenameDialog(
            initialTitle = target.title,
            onDismiss = { renameTarget = null },
            onConfirm = { newTitle ->
                scope.launch {
                    app.database.lectureDao().updateTitle(target.id, newTitle)
                }
                renameTarget = null
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = Palette.SurfaceElevated,
            title = { Text(target.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = { Text("確定刪除此筆錄音與文稿？", style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            File(target.audioPath).parentFile?.deleteRecursively()
                            app.database.lectureDao().deleteRecording(target.id)
                        }
                        deleteTarget = null
                    }
                ) {
                    Text("刪除", color = Palette.RecordDot)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("取消", color = Palette.TextMuted)
                }
            }
        )
    }
}

@Composable
private fun RecordingRowItem(
    recording: RecordingEntity,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onExport: (ExportKind) -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.DrawerSurface)
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 6.dp, top = 16.dp, bottom = 14.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = recording.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = null,
                        tint = Palette.TextMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = Palette.SurfaceElevated
                ) {
                    DropdownMenuItem(
                        text = { Text("重新命名") },
                        onClick = {
                            menuOpen = false
                            onRename()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("導出錄音 .m4a") },
                        onClick = {
                            menuOpen = false
                            onExport(ExportKind.AUDIO)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("導出逐字稿 .srt") },
                        onClick = {
                            menuOpen = false
                            onExport(ExportKind.TRANSCRIPT_SRT)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("導出翻譯稿 .md") },
                        onClick = {
                            menuOpen = false
                            onExport(ExportKind.TRANSLATION_MD)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("刪除", color = Palette.RecordDot) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        }
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = ExportFormatter.formatDuration(recording.durationMs),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun SettingsDialog(
    initialKey: String,
    initialModel: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var keyDraft by remember { mutableStateOf(initialKey) }
    var modelDraft by remember { mutableStateOf(initialModel) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.SurfaceElevated,
        title = { Text("Gemini API") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    singleLine = true,
                    placeholder = { Text("API Key", color = Palette.TextMuted) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Column {
                    ModelOptionRow(
                        label = AppPreferences.DEFAULT_TEXT_MODEL,
                        selected = modelDraft == AppPreferences.DEFAULT_TEXT_MODEL,
                        onSelect = { modelDraft = AppPreferences.DEFAULT_TEXT_MODEL }
                    )
                    ModelOptionRow(
                        label = AppPreferences.LITE_TEXT_MODEL,
                        selected = modelDraft == AppPreferences.LITE_TEXT_MODEL,
                        onSelect = { modelDraft = AppPreferences.LITE_TEXT_MODEL }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(keyDraft, modelDraft) }) {
                Text("儲存", color = Palette.Accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = Palette.TextMuted)
            }
        }
    )
}

@Composable
private fun ModelOptionRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(text = label, style = MaterialTheme.typography.bodySmall.copy(color = Palette.TextPrimary))
    }
}

@Composable
fun RenameDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var draft by remember { mutableStateOf(initialTitle) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.SurfaceElevated,
        title = { Text("重新命名") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                }
            ) {
                Text("確定", color = Palette.Accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = Palette.TextMuted)
            }
        }
    )
}
