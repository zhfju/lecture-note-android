package com.lecturenote.app.ui.playback

import android.media.MediaPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.export.ExportFormatter
import com.lecturenote.app.export.ExportKind
import com.lecturenote.app.export.rememberExportAction
import com.lecturenote.app.ui.components.SyncedTranscriptWorkspace
import com.lecturenote.app.ui.home.RenameDialog
import com.lecturenote.app.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Reuses the exact same minimalist tablet layout for saved recordings:
 * - No left live drawer
 * - Center transcript (tap any sentence to seek audio playback)
 * - Right translation drawer with synchronized vertical alignment & two-state snap
 */
@Composable
fun PlaybackScreen(
    app: LectureNoteApp,
    recordingId: String,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val recording by app.database.lectureDao().observeRecording(recordingId).collectAsState(initial = null)
    val segments by app.database.lectureDao().observeSegments(recordingId).collectAsState(initial = emptyList())

    val hasAnyTranslation = remember(segments) {
        segments.any { !it.translation.isNullOrBlank() }
    }
    var rightOpen by remember(recordingId) { mutableStateOf(hasAnyTranslation) }
    var initializedDrawer by remember(recordingId) { mutableStateOf(false) }
    LaunchedEffect(hasAnyTranslation) {
        if (!initializedDrawer && hasAnyTranslation) {
            rightOpen = true
            initializedDrawer = true
        }
    }

    var menuOpen by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }

    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    val audioPath = recording?.audioPath
    DisposableEffect(audioPath) {
        var player: MediaPlayer? = null
        if (!audioPath.isNullOrBlank() && File(audioPath).exists()) {
            player = runCatching {
                MediaPlayer().apply {
                    setDataSource(audioPath)
                    prepare()
                    setOnCompletionListener {
                        isPlaying = false
                        currentPosMs = duration.toLong()
                    }
                }
            }.getOrNull()
            mediaPlayer = player
            durationMs = (player?.duration?.toLong() ?: recording?.durationMs ?: 0L).coerceAtLeast(0L)
        }
        onDispose {
            player?.runCatching { release() }
            if (mediaPlayer === player) mediaPlayer = null
        }
    }

    LaunchedEffect(isPlaying, mediaPlayer) {
        while (isPlaying && mediaPlayer != null) {
            currentPosMs = runCatching { mediaPlayer?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
            delay(150L)
        }
    }

    val activeSegmentIndex = remember(currentPosMs, segments, isPlaying) {
        if (segments.isEmpty()) null
        else segments.firstOrNull { currentPosMs in it.startMs..it.endMs }?.segmentIndex
            ?: segments.lastOrNull { it.startMs <= currentPosMs }?.segmentIndex
    }

    val startExport = rememberExportAction(app)

    val triggerExport: (ExportKind) -> Unit = { kind ->
        val rec = recording
        if (rec != null) {
            startExport(rec, kind)
        }
    }

    val seekTo: (Long) -> Unit = { targetMs ->
        val player = mediaPlayer
        if (player != null) {
            val clamped = targetMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
            runCatching {
                player.seekTo(clamped.toInt())
                currentPosMs = clamped
                if (!player.isPlaying) {
                    player.start()
                    isPlaying = true
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        SyncedTranscriptWorkspace(
            segments = segments,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 56.dp, bottom = 76.dp),
            showLeftDrawer = false,
            rightOpen = rightOpen,
            onRightOpenChange = { rightOpen = it },
            autoFollowBottom = false,
            activeSegmentIndex = activeSegmentIndex,
            onSegmentClick = { seg -> seekTo(seg.startMs) }
        )

        // Minimal top bar: back, editable title, export overflow
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = null,
                    tint = Palette.TextMuted
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = recording?.title.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .clickable(enabled = recording != null) { showRename = true }
            )
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = null,
                        tint = Palette.TextMuted
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = Palette.SurfaceElevated
                ) {
                    DropdownMenuItem(
                        text = { Text("導出錄音 .m4a") },
                        onClick = {
                            menuOpen = false
                            triggerExport(ExportKind.AUDIO)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("導出逐字稿 .srt") },
                        onClick = {
                            menuOpen = false
                            triggerExport(ExportKind.TRANSCRIPT_SRT)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("導出翻譯稿 .md") },
                        onClick = {
                            menuOpen = false
                            triggerExport(ExportKind.TRANSLATION_MD)
                        }
                    )
                }
            }
        }

        // Minimal bottom audio bar
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Palette.Background)
                .padding(horizontal = 24.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                IconButton(
                    onClick = {
                        val player = mediaPlayer ?: return@IconButton
                        if (isPlaying) {
                            player.pause()
                            isPlaying = false
                        } else {
                            if (durationMs > 0 && currentPosMs >= durationMs - 200L) {
                                player.seekTo(0)
                            }
                            player.start()
                            isPlaying = true
                        }
                    },
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Palette.Accent)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(modifier = Modifier.width(16.dp))
                Slider(
                    value = if (durationMs > 0) (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                    onValueChange = { fraction ->
                        currentPosMs = (fraction * durationMs).toLong()
                    },
                    onValueChangeFinished = {
                        mediaPlayer?.runCatching { seekTo(currentPosMs.toInt()) }
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Palette.Accent,
                        activeTrackColor = Palette.Accent,
                        inactiveTrackColor = Palette.SurfaceElevated
                    ),
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "${ExportFormatter.formatDuration(currentPosMs)} / ${ExportFormatter.formatDuration(durationMs)}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }

    if (showRename && recording != null) {
        RenameDialog(
            initialTitle = recording!!.title,
            onDismiss = { showRename = false },
            onConfirm = { newTitle ->
                scope.launch {
                    app.database.lectureDao().updateTitle(recordingId, newTitle)
                }
                showRename = false
            }
        )
    }
}
