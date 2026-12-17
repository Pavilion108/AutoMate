package com.automate.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.automate.engine.TaskRunner
import com.automate.engine.VariableStore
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
    private val statusBridge: StatusBridge,
    private val variableStore: VariableStore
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
            var heardSpeech = false
            var silentChunks = 0
            while (recording.get() && System.currentTimeMillis() - startedAt < maxRecordMs) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        pcm.add(chunk[i])
                        val norm = chunk[i] / 32768.0
                        sumSq += norm * norm
                    }
                    val rms = kotlin.math.sqrt(sumSq / read)
                    if (rms > 0.015) {
                        heardSpeech = true
                        silentChunks = 0
                    } else if (heardSpeech && rms < 0.008) {
                        silentChunks++
                        // Auto-stop after 1.2s of silence once user has finished speaking
                        if (silentChunks >= 6) {
                            recording.set(false)
                            break
                        }
                    }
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

                suspend fun respond(answer: String) {
                    _state.value = _state.value.copy(
                        stage = VoiceStage.IDLE,
                        response = answer,
                        log = (_state.value.log + "You: $transcript\nAutoMate: $answer").takeLast(20)
                    )
                    speaker.speak(answer)
                    refreshModelState()
                }

                if (lower.contains("work from home") || lower.contains("working from home") || lower == "wfh") {
                    statusBridge.workFromHome()
                    respond("Working from home recorded.")
                    return@launch
                } else if (lower.contains("going to office") || lower.contains("going to work") || lower == "office" || lower == "arm") {
                    statusBridge.armForToday()
                    respond("Office mode armed.")
                    return@launch
                } else if (lower.contains("stay home") || lower.contains("staying home") || lower.contains("not going") || lower == "disarm" || lower == "off") {
                    statusBridge.disarmForToday("Voice command")
                    respond("Disarmed for today.")
                    return@launch
                } else if (lower.contains("time in") || lower.contains("clock in") || lower.contains("punch in") || lower.contains("check in")) {
                    statusBridge.timeIn()
                    respond("Marking time in now.")
                    return@launch
                } else if (lower.contains("time out") || lower.contains("clock out") || lower.contains("punch out") || lower.contains("check out") || lower.contains("leaving")) {
                    statusBridge.timeOut(force = true)
                    respond("Recording time out now. Have a good evening!")
                    return@launch
                } else if (lower.contains("timesheet") || lower.contains("time sheet")) {
                    statusBridge.fillTimesheet()
                    respond("Starting timesheet automation in the background.")
                    return@launch
                } else if (lower.contains("metro") || lower.contains("ticket")) {
                    val tripType = if (lower.contains("return") || lower.contains("round")) "Return" else "Single"
                    statusBridge.startMetroTicketFlow(tripType)
                    respond("Booking $tripType Mumbai Metro ticket via cloud browser.")
                    return@launch
                } else if (lower.contains("status") || lower.contains("how many hours") || lower.contains("hours") || lower.contains("attendance") || lower.contains("when")) {
                    val isTimedIn = variableStore.isTimedInToday()
                    val epochMs = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull()
                    if (isTimedIn && epochMs != null) {
                        val shiftMs = TaskRunner.getShiftDurationMs()
                        val shiftLabel = TaskRunner.getShiftLabel()
                        val now = System.currentTimeMillis()
                        val elapsedMs = maxOf(0L, now - epochMs)
                        val elapsedHours = elapsedMs / 3600_000L
                        val elapsedMins = (elapsedMs % 3600_000L) / 60_000L
                        val targetTime = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US).format(java.util.Date(epochMs + shiftMs))
                        respond("Timed in. ${elapsedHours}h ${elapsedMins}m worked. Out at $targetTime.")
                    } else if (isTimedIn) {
                        respond("Timed in today.")
                    } else {
                        val armed = variableStore.isArmed()
                        if (armed) {
                            respond("Not timed in. Armed for office.")
                        } else {
                            respond("Not timed in.")
                        }
                    }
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
