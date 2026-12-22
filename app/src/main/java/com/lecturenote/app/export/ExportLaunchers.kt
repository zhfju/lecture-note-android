package com.lecturenote.app.export

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.data.RecordingEntity
import kotlinx.coroutines.launch

/**
 * Registers separate SAF CreateDocument launchers per MIME type so Android keeps `.m4a`, `.srt`,
 * and `.md` extensions cleanly when saving to Downloads / Drive / local storage.
 */
@Composable
fun rememberExportAction(app: LectureNoteApp): (RecordingEntity, ExportKind) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingTarget by remember { mutableStateOf<RecordingEntity?>(null) }

    val handleResult: (ExportKind, Uri?) -> Unit = { kind, uri ->
        val rec = pendingTarget
        pendingTarget = null
        if (uri != null && rec != null) {
            scope.launch {
                val result = when (kind) {
                    ExportKind.AUDIO -> ExportFormatter.writeAudioToUri(context, rec.audioPath, uri)
                    ExportKind.TRANSCRIPT_SRT -> {
                        val segs = app.database.lectureDao().getSegments(rec.id)
                        ExportFormatter.writeTextToUri(context, ExportFormatter.buildSrt(segs), uri)
                    }
                    ExportKind.TRANSLATION_MD -> {
                        val segs = app.database.lectureDao().getSegments(rec.id)
                        ExportFormatter.writeTextToUri(
                            context,
                            ExportFormatter.buildTranslationMarkdown(rec.title, segs),
                            uri
                        )
                    }
                }
                val msg = if (result.isSuccess) "已導出" else (result.exceptionOrNull()?.message ?: "導出失敗")
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val audioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("audio/mp4")
    ) { uri -> handleResult(ExportKind.AUDIO, uri) }

    val srtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri -> handleResult(ExportKind.TRANSCRIPT_SRT, uri) }

    val mdLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri -> handleResult(ExportKind.TRANSLATION_MD, uri) }

    return remember(audioLauncher, srtLauncher, mdLauncher) {
        { rec, kind ->
            pendingTarget = rec
            val filename = "${ExportFormatter.safeBaseName(rec.title)}.${kind.extension}"
            when (kind) {
                ExportKind.AUDIO -> audioLauncher.launch(filename)
                ExportKind.TRANSCRIPT_SRT -> srtLauncher.launch(filename)
                ExportKind.TRANSLATION_MD -> mdLauncher.launch(filename)
            }
        }
    }
}
