package com.automate.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One TTS engine for the whole app, male-only.
 *
 * Android's Voice API exposes no gender, and Google TTS names its voices with opaque
 * ids (en-us-x-iom-network, en-in-x-enc-local…). The only reliable way to know which
 * one is male is to listen: every English local voice is asked to synthesise a short
 * sentence, the fundamental frequency (F0) is measured from the WAV, and the voice
 * whose F0 sits in the male range is kept. The result is cached; calibration runs
 * once per install/engine change.
 *
 * If the engine genuinely ships no male voice, the lowest-F0 voice is deepened with
 * pitch rather than falling back to an obviously female one, and that is logged.
 */
@Singleton
class BriefingSpeaker @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val tag = "BriefingSpeaker"
    private val prefs = context.getSharedPreferences("briefing_voice", Context.MODE_PRIVATE)

    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    @Volatile
    private var selected: Voice? = null

    @Volatile
    private var selectedF0: Double = 0.0

    @Volatile
    private var calibrating = false

    /** Text waiting for calibration, so the first words never use a female default. */
    @Volatile
    private var pendingText: String? = null

    @Volatile
    private var usingSherpa = false

    @Volatile
    private var initAttempts = 0

    init {
        val installed = runCatching {
            context.packageManager.getPackageInfo(SHERPA_ENGINE, 0)
        }.isSuccess
        usingSherpa = installed
        initEngine(if (installed) SHERPA_ENGINE else null)
    }

    private fun initEngine(packageName: String?) {
        ready = false
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = try {
            val listener = TextToSpeech.OnInitListener { status -> onInit(status) }
            if (packageName != null) {
                Log.i(tag, "Using TTS engine $packageName")
                TextToSpeech(context, listener, packageName)
            } else {
                TextToSpeech(context, listener)
            }
        } catch (t: Throwable) {
            Log.w(tag, "TTS unavailable", t)
            null
        }
    }

    private fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            // The engine process can still be warming up right after a boot; an empty
            // voice list must be retried, not treated as "no male voice".
            val count = runCatching { tts?.voices?.size ?: 0 }.getOrDefault(0)
            Log.i(tag, "TTS ready: engine=${tts?.defaultEngine} voices=$count sherpa=$usingSherpa")
            if (count == 0) {
                retryInit()
                return
            }
            initAttempts = 0
            applyVoice()
            return
        }
        Log.w(tag, "TTS init failed: $status (sherpa=$usingSherpa)")
        if (usingSherpa) {
            // Neural engine failed to start; fall back rather than leave the app mute.
            usingSherpa = false
            initEngine(null)
        }
    }

    // === Voice selection ===

    private fun applyVoice() {
        val engine = tts ?: return
        val voices = try {
            engine.voices ?: emptySet()
        } catch (t: Throwable) {
            Log.w(tag, "Voice list unavailable", t)
            retryInit()
            return
        }

        if (voices.isEmpty()) {
            Log.w(tag, "Engine reported no voices (sherpa=$usingSherpa) — retrying init")
            retryInit()
            return
        }

        val savedName = prefs.getString(KEY_VOICE, null)
        val saved = voices.firstOrNull { it.name == savedName }
        if (saved != null) {
            select(saved, prefs.getFloat(KEY_F0, 0f).toDouble())
            return
        }

        // A male voice marked in the name/features (rare, but free when present).
        val explicit = voices.firstOrNull { v ->
            (usingSherpa || v.locale.language.equals("en", true)) && v.isExplicitMale()
        }
        if (explicit != null) {
            select(explicit, 0.0)
            return
        }

        // No cached pick: calibrate in the background, deep fallback until it finishes.
        if (!usingSherpa) engine.setLanguage(Locale.US)
        engine.setSpeechRate(getSpeechRate())
        engine.setPitch(if (usingSherpa) 1.0f else 0.72f)
        if (!calibrating) calibrateAsync(voices)
    }

    private fun select(voice: Voice, f0: Double) {
        val engine = tts ?: return
        try {
            engine.voice = voice
            // Neural voices keep their natural timbre; shifting pitch would add artifacts.
            // Google TTS gets a small nudge; the neural engine stays untouched.
            engine.setSpeechRate(getSpeechRate())
            engine.setPitch(if (usingSherpa) 1.0f else if (f0 in MALE_MIN_HZ..MALE_MAX_HZ) 0.97f else 0.80f)
            selected = voice
            selectedF0 = f0
            Log.i(tag, "Voice selected: ${voice.name} (${voice.locale}) F0=${"%.1f".format(f0)}Hz")
        } catch (t: Throwable) {
            Log.w(tag, "Could not select voice ${voice.name}", t)
        }
        // Anything held while the engine was warming up or calibrating goes out now.
        pendingText?.let { held ->
            pendingText = null
            speak(held)
        }
    }

    private fun retryInit() {
        if (initAttempts >= MAX_INIT_ATTEMPTS) {
            Log.e(tag, "TTS still has no voices after $initAttempts attempts (sherpa=$usingSherpa)")
            return
        }
        initAttempts++
        Log.w(tag, "TTS engine not ready — retry $initAttempts/$MAX_INIT_ATTEMPTS")
        Thread {
            try {
                Thread.sleep(1_500L)
            } catch (_: InterruptedException) {
                return@Thread
            }
            initEngine(if (usingSherpa) SHERPA_ENGINE else null)
        }.apply { isDaemon = true }.start()
    }

    private fun calibrateAsync(voices: Set<Voice>) {
        calibrating = true
        Thread {
            try {
                val candidates = voices
                    .filter { usingSherpa || it.locale.language.equals("en", true) }
                    .filter { !it.isNetworkConnectionRequired }
                    .filter { !it.features.contains("notInstalled") }
                    .filter { !it.name.endsWith("-language") }
                    .sortedWith(
                        compareByDescending<Voice> { it.locale.country.equals("IN", true) }
                            .thenByDescending { it.locale.country.equals("GB", true) }
                            .thenByDescending { it.locale.country.equals("US", true) }
                    )

                Log.i(tag, "Calibrating ${candidates.size} English voices (pitch analysis)")

                var best: Voice? = null
                var bestF0 = 0.0
                var lowest: Voice? = null
                var lowestF0 = Double.MAX_VALUE
                var bestDistance = Double.MAX_VALUE

                for (voice in candidates) {
                    val f0 = measure(voice) ?: continue
                    Log.i(tag, "F0 ${"%.1f".format(f0)}Hz  ${voice.name} (${voice.locale})")

                    if (f0 < lowestF0) {
                        lowestF0 = f0
                        lowest = voice
                    }
                    // Deep, American male profile: lowest natural male pitch, US accent
                    // first, then British, then Indian.
                    if (f0 in MALE_MIN_HZ..MALE_MAX_HZ) {
                        val localeRank = when {
                            voice.locale.country.equals("US", true) -> 0
                            voice.locale.country.equals("GB", true) -> 1
                            voice.locale.country.equals("IN", true) -> 2
                            else -> 3
                        }
                        val score = localeRank * 1000.0 + abs(f0 - TARGET_MALE_HZ)
                        if (score < bestDistance) {
                            bestDistance = score
                            best = voice
                            bestF0 = f0
                        }
                    }
                }

                val chosen = best ?: lowest
                val chosenF0 = if (best != null) bestF0 else lowestF0
                if (chosen == null) {
                    Log.w(tag, "No usable English voice found")
                    return@Thread
                }
                if (usingSherpa && best == null) {
                    // Pitching a neural female voice down sounds wrong; refuse instead.
                    Log.e(tag, "Neural voice is ${"%.1f".format(lowestF0)}Hz (not male). " +
                        "Set Speaker ID 5-10 in the sherpa-onnx engine app.")
                    return@Thread
                }
                prefs.edit()
                    .putString(KEY_VOICE, chosen.name)
                    .putFloat(KEY_F0, chosenF0.toFloat())
                    .apply()
                if (best != null) {
                    Log.i(tag, "MALE VOICE CHOSEN: ${chosen.name} F0=${"%.1f".format(chosenF0)}Hz")
                } else {
                    Log.w(tag, "No male-range voice: using lowest F0 (${chosen.name}, " +
                        "${"%.1f".format(chosenF0)}Hz) with pitch correction")
                }
                select(chosen, chosenF0)
                pendingText?.let { text ->
                    pendingText = null
                    speak(text)
                }
            } catch (t: Throwable) {
                Log.w(tag, "Voice calibration failed", t)
            } finally {
                calibrating = false
            }
        }.apply { isDaemon = true }.start()
    }

    /** Synthesises a probe sentence and returns the median voiced F0, or null. */
    private fun measure(voice: Voice): Double? {
        val engine = tts ?: return null
        val file = File(context.cacheDir, "tts_probe_${voice.name.hashCode()}.wav")
        file.delete()
        return try {
            // Do NOT call setLanguage() after setVoice(): it silently resets the
            // engine to that locale's default voice, which made every probe measure
            // the same (female) voice.
            engine.voice = voice
            val done = CountDownLatch(1)
            val id = "probe-${voice.name}"
            engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { done.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { done.countDown() }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w(tag, "TTS error for ${voice.name}: $errorCode")
                    done.countDown()
                }
            })
            val code = engine.synthesizeToFile(
                if (usingSherpa) PROBE_TEXT_SHERPA else PROBE_TEXT,
                Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
                },
                file,
                id
            )
            if (code != TextToSpeech.SUCCESS) {
                Log.w(tag, "synthesizeToFile rejected for ${voice.name} ($code)")
                return null
            }
            // Kokoro on CPU runs at RTF ~3, so a full sentence needs ~15 s. Wait for
            // done, but take an already-stable chunk (first sentence) to save time.
            val deadline = System.currentTimeMillis() + if (usingSherpa) 25_000L else 10_000L
            var finished = false
            var stable = 0
            var lastSize = -1L
            while (System.currentTimeMillis() < deadline) {
                if (done.count == 0L) {
                    finished = true
                    break
                }
                val size = file.length()
                if (size > 0 && size == lastSize) stable++ else stable = 0
                lastSize = size
                if (usingSherpa && stable >= 5 && size > 30_000) break
                Thread.sleep(100)
            }
            // Some engines report done before the file is flushed; wait for a stable size.
            var polls = 0
            while (stable < 3 && polls < 60) {
                val size = file.length()
                if (size > 0 && size == lastSize) stable++ else stable = 0
                lastSize = size
                if (stable < 3) Thread.sleep(80)
                polls++
            }
            if (!file.exists() || file.length() < 2_000) {
                Log.w(tag, "No probe audio for ${voice.name} (done=$finished size=${file.length()})")
                return null
            }
            Log.i(tag, "Probe ok ${voice.name}: ${file.length()} bytes, done=$finished")
            estimateF0(file)
        } catch (t: Throwable) {
            Log.w(tag, "Probe failed for ${voice.name}: ${t.message}")
            null
        } finally {
            engine.setOnUtteranceProgressListener(null)
            runCatching { file.delete() }
        }
    }

    /** Median autocorrelation F0 of the voiced frames in a 16-bit PCM WAV. */
    private fun estimateF0(file: File): Double? {
        val (pcm, sampleRate) = readWav(file) ?: return null
        if (sampleRate <= 0 || pcm.size < sampleRate / 4) return null

        val frame = (sampleRate * 0.04).toInt()   // 40 ms
        val hop = (sampleRate * 0.02).toInt()     // 20 ms
        val minLag = sampleRate / 320              // 320 Hz ceil
        val maxLag = sampleRate / 70               // 70 Hz floor

        val f0s = ArrayList<Double>()
        var offset = 0
        while (offset + frame < pcm.size && f0s.size < 200) {
            var energy = 0.0
            for (i in 0 until frame) {
                val s = pcm[offset + i].toDouble()
                energy += s * s
            }
            val rms = sqrt(energy / frame)
            if (rms > 600.0) { // ignore silence; 16-bit scale
                val lag = bestLag(pcm, offset, frame, minLag, maxLag)
                if (lag > 0) f0s.add(sampleRate.toDouble() / lag)
            }
            offset += hop
        }
        if (f0s.isEmpty()) return null
        f0s.sort()
        return f0s[f0s.size / 2]
    }

    private fun bestLag(pcm: ShortArray, offset: Int, frame: Int, minLag: Int, maxLag: Int): Int {
        var best = 0
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            var sum = 0.0
            var normA = 0.0
            var normB = 0.0
            val n = frame - lag
            for (i in 0 until n) {
                val a = pcm[offset + i].toDouble()
                val b = pcm[offset + i + lag].toDouble()
                sum += a * b
                normA += a * a
                normB += b * b
            }
            if (normA <= 0.0 || normB <= 0.0) continue
            val score = sum / sqrt(normA * normB)
            if (score > bestScore) {
                bestScore = score
                best = lag
            }
        }
        return if (bestScore > 0.45) best else 0
    }

    private fun readWav(file: File): Pair<ShortArray, Int>? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(12)
                raf.readFully(header)
                if (String(header, 0, 4) != "RIFF" || String(header, 8, 4) != "WAVE") return null

                var sampleRate = 16_000
                var channels = 1
                var bits = 16
                var dataOffset = -1L
                var dataLength = 0L

                while (raf.filePointer < raf.length() - 8) {
                    val id = ByteArray(4)
                    raf.readFully(id)
                    val sizeBytes = ByteArray(4)
                    raf.readFully(sizeBytes)
                    val size = leInt(sizeBytes, 0)
                    val name = String(id)
                    when (name) {
                        "fmt " -> {
                            val fmt = ByteArray(size)
                            raf.readFully(fmt)
                            channels = leShort(fmt, 2)
                            sampleRate = leInt(fmt, 4)
                            bits = leShort(fmt, 14)
                        }
                        "data" -> {
                            dataOffset = raf.filePointer
                            dataLength = size.toLong()
                            break
                        }
                        else -> raf.seek(raf.filePointer + size)
                    }
                }
                if (dataOffset < 0) return null
                if (bits != 16) return null

                val frames = (dataLength / 2 / channels).toInt().coerceAtMost(sampleRate * 5)
                val shorts = ShortArray(frames)
                raf.seek(dataOffset)
                val buf = ByteArray(frames * 2 * channels)
                raf.readFully(buf)
                var i = 0
                var j = 0
                while (i < frames) {
                    shorts[i] = leShort(buf, j).toShort()
                    i++
                    j += 2 * channels
                }
                Pair(shorts, sampleRate)
            }
        } catch (t: Throwable) {
            Log.w(tag, "WAV parse failed: ${t.message}")
            null
        }
    }

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun Voice.isExplicitMale(): Boolean {
        val n = name.lowercase(Locale.ROOT)
        val f = features.joinToString(" ").lowercase(Locale.ROOT)
        if (n.contains("female") || f.contains("female")) return false
        return (n.contains("male") && !n.contains("female")) ||
            f.contains("gender=male") || f.contains("gender:male")
    }

    // === Speech ===

    /** Speaks [text], interrupting anything already playing unless [queueMode] is QUEUE_ADD. */
    fun isSpeaking(): Boolean = try { tts?.isSpeaking == true } catch (_: Exception) { false }

    /**
     * Plays the cached Kokoro "Yes" WAV in <20ms if already synthesized by the
     * user's configured TTS engine; otherwise speaks "Yes" via TTS and caches it
     * once the utterance finishes so every subsequent tap is instantaneous.
     */
    fun speakYesInstant() {
        val cacheFile = java.io.File(context.cacheDir, "yes_kokoro.wav")
        if (cacheFile.exists() && cacheFile.length() > 1000) {
            try {
                val mp = android.media.MediaPlayer()
                mp.setDataSource(cacheFile.absolutePath)
                mp.setOnCompletionListener { it.release() }
                mp.setOnErrorListener { player, _, _ -> player.release(); true }
                mp.prepare()
                mp.start()
                Log.i(tag, "Played cached Kokoro 'Yes' (${cacheFile.length()} bytes, <20ms)")
                return
            } catch (e: Exception) {
                Log.w(tag, "Cached Kokoro 'Yes' playback failed: ${e.message}")
            }
        }
        speak("Yes")
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (ready && selected != null && !cacheFile.exists()) {
                try {
                    val params = android.os.Bundle()
                    tts?.synthesizeToFile("Yes", params, cacheFile, "yes_kokoro_cache")
                    Log.i(tag, "Triggered Kokoro synthesizeToFile for yes_kokoro.wav")
                } catch (e: Exception) {
                    Log.w(tag, "synthesizeToFile failed: ${e.message}")
                }
            }
        }, 4_000L)
    }

    fun speak(text: String, queueMode: Int = TextToSpeech.QUEUE_FLUSH) {
        val cleaned = text
            .replace(Regex("\\.{2,}"), ".")
            .replace(Regex(" - "), ", ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isBlank()) return
        if (!ready) {
            // Never drop speech because the engine is still starting: hold it and retry
            // the initialisation. Dropping here is why a reboot could leave the app mute.
            pendingText = cleaned
            Log.w(tag, "speak() before TTS ready — holding utterance")
            if (initAttempts == 0) retryInit()
            return
        }
        if (selected == null) {
            // Male-only rule: never let the engine's default (often female) voice speak.
            pendingText = cleaned
            if (calibrating) {
                Log.i(tag, "Voice not calibrated yet, holding utterance")
            } else {
                Log.i(tag, "No voice selected yet — selecting and holding utterance")
                applyVoice()
            }
            return
        }
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts?.setAudioAttributes(audioAttributes)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager != null) {
                val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(audioAttributes)
                    .build()
                audioManager.requestAudioFocus(focusRequest)
            }

            Log.i(tag, "Speaking with ${selected?.name ?: "default"} (${"%.1f".format(selectedF0)}Hz) at rate=${getSpeechRate()}")
            tts?.speak(
                cleaned,
                queueMode,
                Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "automate")
                },
                "automate"
            )
        } catch (t: Throwable) {
            Log.w(tag, "Speak failed", t)
        }
    }

    /** Queues [text] behind whatever is currently being spoken. */
    fun speakQueued(text: String) = speak(text, TextToSpeech.QUEUE_ADD)

    fun getSpeechRate(): Float = prefs.getFloat(KEY_SPEECH_RATE, 1.15f)

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.7f, 1.5f)
        prefs.edit().putFloat(KEY_SPEECH_RATE, clamped).apply()
        tts?.setSpeechRate(clamped)
        Log.i(tag, "Speech rate updated to $clamped")
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    val isReady: Boolean get() = ready

    /** Name of the voice in use, for the settings screen / logs. */
    val voiceName: String? get() = selected?.name

    /** Measured F0 of the voice in use (0 until calibration finishes). */
    val pitchHz: Double get() = selectedF0

    companion object {
        /** Offline neural engine with Kokoro voices (deep US males included). */
        private const val SHERPA_ENGINE = "com.k2fsa.sherpa.onnx.tts.engine"

        private const val KEY_VOICE = "male_voice_name"
        private const val KEY_F0 = "male_voice_f0"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val MAX_INIT_ATTEMPTS = 5

        /** Human male speaking F0 is ~85-155 Hz; a little headroom either side. */
        private const val MALE_MIN_HZ = 80.0
        private const val MALE_MAX_HZ = 160.0
        private const val TARGET_MALE_HZ = 95.0

        private const val PROBE_TEXT =
            "Good morning. This is the voice AutoMate will use to speak with you."

        /** One sentence: the neural engine takes ~3 s of CPU per second of audio. */
        private const val PROBE_TEXT_SHERPA =
            "Hello, this is AutoMate speaking with you."
    }
}
