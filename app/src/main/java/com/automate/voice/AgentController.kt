package com.automate.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class VoiceStage { IDLE, LISTENING, TRANSCRIBING, THINKING, ERROR }

data class VoiceUiState(
    val stage: VoiceStage = VoiceStage.IDLE,
    val transcript: String = "",
    val response: String = "",
    val error: String? = null,
    val log: List<String> = emptyList(),
    val sttReady: Boolean = false,
    val llmReady: Boolean = false
)

/**
 * The voice loop from the local voice-agent guide:
 * microphone → local STT → local LLM → tools → response.
 * P2 exposes the loop with on-screen text; P3 adds spoken replies.
 */
@Singleton
class AgentController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val stt: SpeechToText,
    private val llm: LocalLlm,
    private val downloader: ModelDownloader,
    private val speaker: BriefingSpeaker,
    private val statusBridge: StatusBridge
) {
    private val tag = "AgentController"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private var recordThread: Thread? = null
    private val recording = AtomicBoolean(false)
    private var maxRecordMs = 12_000L

    // Spoken replies go through the app-wide speaker, which owns the male voice and
    // is shared with the morning briefing.

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshModelState() {
        _state.value = _state.value.copy(
            sttReady = downloader.catalog.find { it.id == "stt_whisper_tiny_en" }?.let { downloader.isPresent(it) } == true,
            llmReady = downloader.catalog.find { it.id == "llm_functiongemma_mobile" }?.let { downloader.isPresent(it) } == true
        )
    }

    fun startListening() {
        if (recording.get()) return
        if (!hasMicPermission()) {
            _state.value = _state.value.copy(stage = VoiceStage.ERROR, error = "Microphone permission not granted")
            return
        }
        val sttReady = downloader.catalog.first { it.id == "stt_whisper_tiny_en" }.let { downloader.isPresent(it) }
        val llmReady = downloader.catalog.first { it.id == "llm_functiongemma_mobile" }.let { downloader.isPresent(it) }
        if (!sttReady || !llmReady) {
            _state.value = _state.value.copy(
                stage = VoiceStage.ERROR,
                error = "Download the speech and language models first"
            )
            return
        }

        _state.value = _state.value.copy(stage = VoiceStage.LISTENING, transcript = "", response = "", error = null)
        recording.set(true)
        recordThread = Thread {
            val samples = recordUntilStopped()
            if (samples != null && samples.isNotEmpty()) {
                process(samples)
            } else if (recording.get() == false && _state.value.stage == VoiceStage.LISTENING) {
                _state.value = _state.value.copy(stage = VoiceStage.IDLE)
            }
        }.also { it.start() }
    }

    fun stopListening() {
        recording.set(false)
    }

    private fun recordUntilStopped(): FloatArray? {
        val rate = 16_000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(rate, channel, encoding)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate, channel, encoding,
                maxOf(minBuf, rate * 2)
            )
        } catch (t: Throwable) {
            Log.e(tag, "AudioRecord init failed", t)
            _state.value = _state.value.copy(stage = VoiceStage.ERROR, error = "Mic unavailable: ${t.message}")
            return null
        }
        return try {
            recorder.startRecording()
            val chunk = ShortArray(3200) // 200ms
            val pcm = ArrayList<Short>()
            val startedAt = System.currentTimeMillis()
            while (recording.get() && System.currentTimeMillis() - startedAt < maxRecordMs) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) {
                    for (i in 0 until read) pcm.add(chunk[i])
                }
            }
            recorder.stop()
            FloatArray(pcm.size) { pcm[it] / 32768f }
        } catch (t: Throwable) {
            Log.e(tag, "Recording failed", t)
            _state.value = _state.value.copy(stage = VoiceStage.ERROR, error = "Recording failed: ${t.message}")
            null
        } finally {
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun process(samples: FloatArray) {
        scope.launch {
            try {
                _state.value = _state.value.copy(stage = VoiceStage.TRANSCRIBING, transcript = "…")
                val sttDir = downloader.modelDir(ModelKind.STT)
                val transcript = withContext(Dispatchers.Default) {
                    stt.transcribe(samples, sttDir)
                }
                if (transcript.isBlank()) {
                    _state.value = _state.value.copy(
                        stage = VoiceStage.IDLE,
                        transcript = "",
                        error = "Did not catch that — try again"
                    )
                    return@launch
                }

                val lower = transcript.lowercase(java.util.Locale.ROOT).trim()
                if (lower.contains("work from home") || lower.contains("working from home") || lower == "wfh") {
                    statusBridge.workFromHome()
                    val answer = "Working from home recorded."
                    _state.value = _state.value.copy(
                        stage = VoiceStage.IDLE,
                        response = answer,
                        log = (_state.value.log + "You: $transcript\nAutoMate: $answer").takeLast(20)
                    )
                    refreshModelState()
                    return@launch
                } else if (lower.contains("going to office") || lower.contains("going to work") || lower == "office") {
                    statusBridge.armForToday()
                    val answer = "Office mode armed."
                    _state.value = _state.value.copy(
                        stage = VoiceStage.IDLE,
                        response = answer,
                        log = (_state.value.log + "You: $transcript\nAutoMate: $answer").takeLast(20)
                    )
                    refreshModelState()
                    return@launch
                } else if (lower.contains("stay home") || lower.contains("staying home") || lower.contains("not going") || lower == "off") {
                    statusBridge.disarmForToday("Staying home")
                    val answer = "Disarmed for today."
                    _state.value = _state.value.copy(
                        stage = VoiceStage.IDLE,
                        response = answer,
                        log = (_state.value.log + "You: $transcript\nAutoMate: $answer").takeLast(20)
                    )
                    refreshModelState()
                    return@launch
                }

                _state.value = _state.value.copy(stage = VoiceStage.THINKING, transcript = transcript, response = "")
                val llmFile = downloader.fileFor(downloader.catalog.first { it.id == "llm_functiongemma_mobile" })
                withContext(Dispatchers.Default) { llm.ensureLoaded(llmFile) }

                val sb = StringBuilder()
                val answer = suspendCancellableCoroutine<String> { cont ->
                    llm.send(
                        transcript,
                        { piece ->
                            sb.append(piece)
                            _state.value = _state.value.copy(response = sb.toString())
                        },
                        {
                            if (cont.isActive) cont.resume(sb.toString().ifBlank { "Done." })
                        },
                        { t ->
                            if (cont.isActive) cont.resumeWithException(t)
                        }
                    )
                }
                _state.value = _state.value.copy(
                    stage = VoiceStage.IDLE,
                    response = answer,
                    log = (_state.value.log + "You: $transcript\nAutoMate: $answer").takeLast(20)
                )
                // P3: actually speak the reply instead of only showing it.
                speaker.speak(answer)
                refreshModelState()
            } catch (t: Throwable) {
                Log.e(tag, "Voice pipeline failed", t)
                _state.value = _state.value.copy(
                    stage = VoiceStage.ERROR,
                    error = t.message ?: "Voice pipeline failed"
                )
            }
        }
    }

    fun reset() {
        _state.value = VoiceUiState().let {
            it.copy(sttReady = _state.value.sttReady, llmReady = _state.value.llmReady)
        }
    }
}
