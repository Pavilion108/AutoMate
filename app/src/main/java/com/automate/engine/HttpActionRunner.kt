package com.automate.engine

import android.util.Log
import com.automate.domain.model.Action
import java.io.BufferedOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * HTTP actions for the generic task engine: plain requests and multipart file uploads.
 *
 * No extra dependencies (HttpURLConnection only). Every string field supports ${variable}
 * tokens so profiles stay configurable at runtime, e.g.
 *   url = "https://${codespace_name}-6081.app.github.dev/status?key=${upload_key}"
 */
object HttpActionRunner {
    private const val TAG = "HttpActionRunner"

    /** Replaces every ${name} token with the current value of that variable ("" if unset). */
    suspend fun resolve(text: String, store: VariableStore): String {
        if (!text.contains("\${")) return text
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val start = text.indexOf("\${", i)
            if (start < 0) {
                sb.append(text, i, text.length)
                break
            }
            sb.append(text, i, start)
            val end = text.indexOf('}', start + 2)
            if (end < 0) {
                sb.append(text, start, text.length)
                break
            }
            sb.append(store.getVariable(text.substring(start + 2, end)) ?: "")
            i = end + 1
        }
        return sb.toString()
    }

    suspend fun httpRequest(action: Action, store: VariableStore): Boolean {
        val urlStr = resolve(action.url.ifBlank { action.target }, store)
        return try {
            val method = action.httpMethod.ifBlank { "GET" }.uppercase()
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = action.timeoutSeconds.coerceAtLeast(5) * 1000
                instanceFollowRedirects = true
            }
            action.httpHeaders.forEach { h ->
                val idx = h.indexOf(':')
                if (idx > 0) {
                    conn.setRequestProperty(
                        h.substring(0, idx).trim(),
                        resolve(h.substring(idx + 1).trim(), store)
                    )
                }
            }
            val body = resolve(action.httpBody, store)
            if (method != "GET" && method != "HEAD" && body.isNotEmpty()) {
                conn.doOutput = true
                if (conn.getRequestProperty("Content-Type") == null) {
                    conn.setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = readBody(conn, code)
            Log.i(TAG, "$method $urlStr -> $code (${text.length} chars)")
            saveResponse(action, store, code, text)
            conn.disconnect()
            code in 200..299
        } catch (e: Exception) {
            Log.e(TAG, "HTTP request failed: $urlStr", e)
            false
        }
    }

    suspend fun uploadFile(action: Action, store: VariableStore): Boolean {
        val urlStr = resolve(action.url.ifBlank { action.target }, store)
        val filePath = resolve(action.filePath.ifBlank { action.text }, store)
        val file = File(filePath)
        if (!file.isFile) {
            Log.e(TAG, "Upload file not found: $filePath")
            return false
        }
        return try {
            val boundary = "----AutoMateBoundary" + UUID.randomUUID().toString().replace("-", "")
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = action.timeoutSeconds.coerceAtLeast(30) * 1000
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            BufferedOutputStream(conn.outputStream).use { out ->
                fun line(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
                action.formFields.forEach { f ->
                    val idx = f.indexOf('=')
                    if (idx <= 0) return@forEach
                    line("--$boundary\r\n")
                    line("Content-Disposition: form-data; name=\"${f.substring(0, idx)}\"\r\n\r\n")
                    line(resolve(f.substring(idx + 1), store) + "\r\n")
                }
                line("--$boundary\r\n")
                line("Content-Disposition: form-data; name=\"file\"; filename=\"${file.name}\"\r\n")
                line("Content-Type: application/octet-stream\r\n\r\n")
                file.inputStream().use { it.copyTo(out) }
                line("\r\n--$boundary--\r\n")
            }
            val code = conn.responseCode
            val text = readBody(conn, code)
            Log.i(TAG, "upload ${file.name} -> $code (${text.take(200)})")
            saveResponse(action, store, code, text)
            conn.disconnect()
            code in 200..299
        } catch (e: Exception) {
            Log.e(TAG, "Upload failed: $urlStr", e)
            false
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        return try {
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            stream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    private suspend fun saveResponse(action: Action, store: VariableStore, code: Int, text: String) {
        if (action.responseVariable.isNotBlank()) {
            store.setVariable(action.responseVariable, text.take(4000), "STRING")
            store.setVariable(action.responseVariable + "_code", code.toString(), "INTEGER")
        }
    }
}
