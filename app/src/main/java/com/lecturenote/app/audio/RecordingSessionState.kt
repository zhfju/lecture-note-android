package com.lecturenote.app.audio

import com.lecturenote.app.gemini.LiveConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RecordingUiSnapshot(
    val recordingId: String? = null,
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val elapsedMs: Long = 0L,
    val interimText: String = "",
    val translationEnabled: Boolean = false,
    val connectionState: LiveConnectionState = LiveConnectionState.IDLE,
    val statusHint: String? = null,
    val recentlyRevisedIds: Set<Long> = emptySet()
)

/**
 * Process-wide reactive bridge between RecordingService and Compose UI.
 */
object RecordingSessionHub {
    private val _state = MutableStateFlow(RecordingUiSnapshot())
    val state: StateFlow<RecordingUiSnapshot> = _state.asStateFlow()

    fun update(transform: (RecordingUiSnapshot) -> RecordingUiSnapshot) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = RecordingUiSnapshot()
    }
}
