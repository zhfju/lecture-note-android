package com.lecturenote.app.ui.record

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.audio.RecordingService
import com.lecturenote.app.audio.RecordingSessionHub
import com.lecturenote.app.export.ExportFormatter
import com.lecturenote.app.gemini.LiveConnectionState
import com.lecturenote.app.ui.components.SyncedTranscriptWorkspace
import com.lecturenote.app.ui.theme.Palette

/**
 * Ultra-minimalist recording screen:
 * - No KeepScreenOn flag (per user preference; foreground service keeps recording alive with screen off)
 * - No redundant buttons, labels, badges, borders, switches, or waveforms
 * - Left edge snap drawer (0 or 1/3): live interim transcript
 * - Center pane: finalized full sentences (auto-return to latest after 3s idle)
 * - Right edge snap drawer (0 or 1/3): opening/closing directly controls translation on/off,
 *   row-synced vertically with the center pane with no independent scroll
 */
@Composable
fun RecordingScreen(
    app: LectureNoteApp,
    onBack: () -> Unit,
    onFinished: (String?) -> Unit
) {
    val context = LocalContext.current
    val snapshot by RecordingSessionHub.state.collectAsState()
    val recordingId = snapshot.recordingId

    val segmentsFlow = androidx.compose.runtime.remember(recordingId) {
        if (recordingId != null) {
            app.database.lectureDao().observeSegments(recordingId)
        } else {
            kotlinx.coroutines.flow.flowOf<List<com.lecturenote.app.data.SegmentEntity>>(emptyList())
        }
    }
    val segments by segmentsFlow.collectAsState(initial = emptyList())

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Full-bleed 3-zone synchronized workspace
        SyncedTranscriptWorkspace(
            segments = segments,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 56.dp),
            showLeftDrawer = true,
            interimText = snapshot.interimText,
            rightOpen = snapshot.translationEnabled,
            onRightOpenChange = { open ->
                RecordingService.setTranslationEnabled(context, open)
            },
            autoFollowBottom = true,
            recentlyRevisedIds = snapshot.recentlyRevisedIds
        )

        // Minimal top chrome: back icon + subtle dot & timer (status hint only on issue)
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

            Spacer(modifier = Modifier.weight(1f))

            val dotColor = when {
                snapshot.isPaused -> Palette.TextMuted
                snapshot.connectionState == LiveConnectionState.OFFLINE -> Color(0xFFF59E0B)
                else -> Palette.RecordDot
            }
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = ExportFormatter.formatDuration(snapshot.elapsedMs),
                style = MaterialTheme.typography.titleMedium.copy(color = Palette.TextPrimary)
            )

            // Quiet inline issue notice only when offline, missing key, or error
            val issueText = when (snapshot.connectionState) {
                LiveConnectionState.OFFLINE -> "離線"
                LiveConnectionState.NO_KEY -> "無 Key"
                LiveConnectionState.RECONNECTING -> "重連中"
                LiveConnectionState.ERROR -> snapshot.statusHint ?: "錯誤"
                else -> null
            }
            if (issueText != null) {
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = issueText,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Spacer(modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(48.dp))
        }

        // Minimal bottom controls: pause/resume icon + stop purple circle (no labels, no waveform)
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 26.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (snapshot.isPaused) {
                        RecordingService.resume(context)
                    } else {
                        RecordingService.pause(context)
                    }
                },
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Palette.SurfaceElevated)
            ) {
                Icon(
                    imageVector = if (snapshot.isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = null,
                    tint = Palette.TextPrimary,
                    modifier = Modifier.size(26.dp)
                )
            }

            IconButton(
                onClick = {
                    val finishedId = snapshot.recordingId
                    RecordingService.stop(context)
                    onFinished(finishedId)
                },
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Palette.Accent)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Stop,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}
