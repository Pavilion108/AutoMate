package com.automate.voice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Push-to-talk speech recognition via sherpa-onnx running the whisper
 * tiny.en ggml model. Model files must already be on disk (ModelDownloader).
 */
@Singleton
class SpeechToText @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val tag = "SpeechToText"
    private var recognizer: OfflineRecognizer? = null

    @Synchronized
    private fun ensureLoaded(modelDir: File) {
        if (recognizer != null) return
        val encoder = File(modelDir, "tiny.en-encoder.int8.onnx").takeIf { it.exists() }
            ?: File(modelDir, "tiny.en-encoder.onnx")
        val decoder = File(modelDir, "tiny.en-decoder.int8.onnx").takeIf { it.exists() }
            ?: File(modelDir, "tiny.en-decoder.onnx")
        val tokens = File(modelDir, "tiny.en-tokens.txt").takeIf { it.exists() }
            ?: File(modelDir, "tokens.txt")
        require(encoder.exists() && decoder.exists() && tokens.exists()) {
            "STT model missing. Download it first (${encoder.name}, ${tokens.name})."
        }
        Log.i(tag, "Loading whisper tiny.en from ${modelDir.absolutePath}")
        val started = System.currentTimeMillis()

        val whisperConfig = OfflineWhisperModelConfig().apply {
            setEncoder(encoder.absolutePath)
            setDecoder(decoder.absolutePath)
            setLanguage("en")
            setTask("transcribe")
        }
        val modelConfig = OfflineModelConfig().apply {
            setWhisper(whisperConfig)
            setTokens(tokens.absolutePath)
            setNumThreads(2)
            setProvider("cpu")
            setDebug(false)
        }
        val config = OfflineRecognizerConfig().apply {
            setFeatConfig(FeatureConfig())
            setModelConfig(modelConfig)
            setDecodingMethod("greedy_search")
        }
        recognizer = OfflineRecognizer(context.assets, config)
        Log.i(tag, "STT ready in ${System.currentTimeMillis() - started}ms")
    }

    /** Samples are 16 kHz mono floats in [-1, 1]. */
    fun transcribe(samples: FloatArray, modelDir: File): String {
        ensureLoaded(modelDir)
        val rec = recognizer ?: return ""
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, samples.size)
            rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    @Synchronized
    fun close() {
        recognizer?.release()
        recognizer = null
    }
}
