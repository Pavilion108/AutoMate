package com.automate.voice

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

enum class ModelKind { STT, LLM, TTS }

data class ModelEntry(
    val id: String,
    val kind: ModelKind,
    val name: String,
    val url: String,
    val fileName: String,
    val sizeBytes: Long,
    val extractTarBz2: Boolean = false,
    val readyMarker: String
)

data class ModelStatus(
    val entry: ModelEntry,
    val present: Boolean,
    val downloading: Boolean = false,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val error: String? = null
)

/**
 * On-device model store per the local voice-agent guide: models live in
 * app-private storage, downloaded once, and the inference path never touches
 * the network.
 */
@Singleton
class ModelDownloader @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val tag = "ModelDownloader"
    private val modelsDir: File get() = File(context.filesDir, "models")

    val catalog: List<ModelEntry> = listOf(
        ModelEntry(
            id = "stt_whisper_tiny_en",
            kind = ModelKind.STT,
            name = "Speech recognition (whisper tiny.en)",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.en.tar.bz2",
            fileName = "sherpa-onnx-whisper-tiny.en.tar.bz2",
            sizeBytes = 118_071_777L,
            extractTarBz2 = true,
            readyMarker = "stt/tiny.en-tokens.txt"
        ),
        ModelEntry(
            id = "llm_functiongemma_mobile",
            kind = ModelKind.LLM,
            name = "Language model (FunctionGemma 270M mobile actions)",
            url = "https://huggingface.co/litert-community/functiongemma-mobile-actions_q8_ekv1024.litertlm/resolve/main/mobile-actions_q8_ekv1024.litertlm",
            fileName = "mobile-actions_q8_ekv1024.litertlm",
            sizeBytes = 284_426_240L,
            readyMarker = "llm/mobile-actions_q8_ekv1024.litertlm"
        ),
        ModelEntry(
            id = "tts_piper_lessac",
            kind = ModelKind.TTS,
            name = "Voice output (Piper lessac medium)",
            url = "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/lessac/medium/en_US-lessac-medium.onnx",
            fileName = "en_US-lessac-medium.onnx",
            sizeBytes = 63_000_000L,
            readyMarker = "tts/en_US-lessac-medium.onnx"
        )
    )

    private val _statuses = MutableStateFlow<Map<String, ModelStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ModelStatus>> = _statuses.asStateFlow()

    private val active = mutableSetOf<String>()

    fun refresh() {
        val map = catalog.associate { it.id to ModelStatus(it, present = isPresent(it)) }
        val current = _statuses.value
        _statuses.value = map.mapValues { (id, fresh) ->
            current[id]?.takeIf { it.downloading }?.copy(entry = fresh.entry) ?: fresh
        }
    }

    fun isPresent(entry: ModelEntry): Boolean = File(modelsDir, entry.readyMarker).exists()

    fun fileFor(entry: ModelEntry): File = File(modelsDir, entry.readyMarker)

    fun modelDir(kind: ModelKind): File = File(modelsDir, kind.name.lowercase())

    @Synchronized
    fun startDownload(id: String) {
        val entry = catalog.find { it.id == id } ?: return
        if (id in active) return
        active.add(id)
        update(id) { it.copy(present = false, downloading = true, progress = 0f, error = null) }
        Thread {
            try {
                downloadBlocking(entry)
            } catch (t: Throwable) {
                Log.e(tag, "Download failed: $id", t)
                update(id) {
                    it.copy(downloading = false, error = t.message ?: "download failed")
                }
            } finally {
                synchronized(this) { active.remove(id) }
            }
        }.start()
    }

    private fun downloadBlocking(entry: ModelEntry) {
        val dir = File(modelsDir, entry.kind.name.lowercase()).apply { mkdirs() }
        val tmp = File(dir, "${entry.fileName}.part")
        val url = URL(entry.url)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        conn.connect()
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: entry.sizeBytes
        conn.inputStream.use { input ->
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(256 * 1024)
                var read: Int
                var done = 0L
                var lastTick = 0L
                while (input.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read)
                    done += read
                    val now = System.currentTimeMillis()
                    if (now - lastTick > 250 || done == total) {
                        lastTick = now
                        update(entry.id) {
                            it.copy(
                                downloadedBytes = done,
                                progress = if (total > 0) done.toFloat() / total else 0f
                            )
                        }
                    }
                }
            }
        }

        if (entry.extractTarBz2) {
            extractTarBz2(tmp, dir)
            tmp.delete()
        } else {
            val target = File(dir, entry.fileName)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IllegalStateException("Could not move $tmp into place")
        }
        update(entry.id) { it.copy(downloading = false, progress = 1f, present = true) }
        Log.i(tag, "Model ready: ${entry.id}")
    }

    private fun extractTarBz2(archive: File, dir: File) {
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.substringAfterLast('/')
                    if (name.isNotEmpty()) {
                        val out = File(dir, name)
                        FileOutputStream(out).use { fos -> tar.copyTo(fos) }
                    }
                }
                entry = tar.nextEntry
            }
        }
    }

    private inline fun update(id: String, fn: (ModelStatus) -> ModelStatus) {
        _statuses.value = _statuses.value.toMutableMap().apply {
            val cur = get(id) ?: catalog.find { it.id == id }?.let { ModelStatus(it, present = false) }
            if (cur != null) put(id, fn(cur))
        }
    }
}
