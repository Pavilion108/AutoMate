package com.automate.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Phone-side trigger for the codespace timesheet pipeline.
 *
 *   1. starts the codespace through the GitHub API (needs a `github_token` variable with
 *      codespace scope) and waits until it is Available
 *   2. waits for the upload server port to accept connections (the public 6081 URL)
 *   3. uploads the trace file as multipart with go=1|2|0 and dry
 *   4. polls /status until the pipeline reports done or failed
 *
 * Progress is reported through [notify] so the caller decides how to surface it.
 * Variables (all optional; defaults target the beehive-live codespace):
 *   github_token            - PAT with codespace scope; empty = assume codespace running
 *   codespace_name          - default beehive-live-q7jw5pgr5w7rf67g5
 *   upload_key              - default matches the codespace .upload-key
 *   trace_file_path         - default /sdcard/Download/trace.csv
 *   pipeline_dry            - "1" for a dry run (nothing written)
 *   pipeline_timeout_minutes - default 20
 */
object CodespacePipeline {
    private const val TAG = "CodespacePipeline"
    private const val DEFAULT_CODESPACE = "vigilant-space-couscous-4j5xpw945jvrf7rj7"
    private const val DEFAULT_BASE_URL = "https://beehive-relay.ignite-bca.workers.dev"
    private const val DEFAULT_KEY = "3c46a561713fe3a7a5b3fb664431788e"
    private const val DEFAULT_TRACE = "/sdcard/Download/trace.csv"

    // Fire-and-forget work (e.g. waking the metro codespace) that must not block the UI.
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Outcome of a pipeline run: ok flag + per-day report lines for the review dialog. */
    data class Result(
        val ok: Boolean,
        val dry: Boolean,
        val detail: String,
        val reportLines: List<String>
    )

    suspend fun run(store: VariableStore, notify: (String, String) -> Unit): Result {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        val tracePath = store.getVariable("trace_file_path")?.ifBlank { null } ?: DEFAULT_TRACE
        // Fill is always fill-only. Submitting is a separate, explicit action (Submit All).
        val go = "2"
        // SAFE DEFAULT: dry-run unless the user explicitly sets pipeline_dry to "0".
        // A missing variable previously meant LIVE fill+submit — a sample trace could
        // have written and submitted real timesheets.
        val dry = store.getVariable("pipeline_dry") != "0"
        val timeoutMin = store.getVariable("pipeline_timeout_minutes")?.toLongOrNull() ?: 20L
        var base = resolveBaseUrl(cs, token, store)

        notify("Fill Timesheet", "Checking codespace...")
        if (!waitReachable("$base/status?key=$key", 15_000)) {
            notify("Fill Timesheet", "Codespace asleep - waking it (1-2 min)...")
            if (!ensureAvailable(cs, token) { notify("Fill Timesheet", it) }) {
                notify("Fill Timesheet", "Codespace did not become available.")
                return Result(false, dry, "codespace unavailable", emptyList())
            }
            val fresh = awaitTunnel(cs, token, key, store, 240_000) {
                notify("Fill Timesheet", it)
            }
            if (fresh == null) {
                notify("Fill Timesheet", "Tunnel did not come up after waking. Retry in a minute.")
                return Result(false, dry, "tunnel wake timeout", emptyList())
            }
            base = fresh
        }

        val file = File(tracePath)
        if (!file.isFile) {
            notify("Fill Timesheet", "Trace file not found: $tracePath (copy it to the phone first)")
            return Result(false, dry, "trace file missing", emptyList())
        }

        // A stale trace silently produces wrong hours: the days since the trace was
        // taken would be filed as "Internal Meeting". Say so before the run.
        val ageHours = (System.currentTimeMillis() - file.lastModified()) / 3_600_000
        if (ageHours >= 12) {
            val stamp = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US)
                .format(java.util.Date(file.lastModified()))
            notify(
                "Fill Timesheet",
                "Warning: the trace is from $stamp (${ageHours}h old). Regenerate it on the PC for today's work."
            )
        }

        notify("Fill Timesheet", "Uploading ${file.name} (${file.length() / 1024} KB)...")
        val fields = mutableListOf("go=$go")
        if (dry) fields.add("dry=1")
        // Per-user Beehive login so a shared worker fills this employee's timesheet.
        val bhUser = store.getVariable("beehive_user")?.trim().orEmpty()
        val bhPass = store.getVariable("beehive_password").orEmpty()
        val bhEid = store.getVariable("beehive_user_id")?.trim().orEmpty()
        if (bhUser.isNotBlank() && bhPass.isNotBlank()) {
            fields.add("username=$bhUser")
            fields.add("password=$bhPass")
            if (bhEid.isNotBlank()) fields.add("employee_id=$bhEid")
        }
        var upload = multipartUpload("$base/upload?key=$key", file, fields, 180_000)
        if (upload == null && token.isNotBlank()) {
            notify("Fill Timesheet", "Upload failed - waking codespace and retrying...")
            if (ensureAvailable(cs, token) { notify("Fill Timesheet", it) }) {
                val fresh = awaitTunnel(cs, token, key, store, 180_000) {
                    notify("Fill Timesheet", it)
                }
                if (fresh != null) {
                    base = fresh
                    upload = multipartUpload("$base/upload?key=$key", file, fields, 180_000)
                }
            }
        }
        if (upload == null) {
            notify("Fill Timesheet", "Upload failed.")
            return Result(false, dry, "upload failed", emptyList())
        }
        Log.i(TAG, "upload response: ${upload.take(300)}")
        val runId = try { JSONObject(upload).optString("run") } catch (_: Exception) { "" }
        val statusUrl = if (runId.isNotBlank()) "$base/status?key=$key&run=$runId" else "$base/status?key=$key"

        val mode = when {
            dry -> "dry-run"
            go == "1" -> "fill + submit"
            go == "2" -> "fill only"
            else -> "upload only"
        }
        notify("Fill Timesheet", "Pipeline running ($mode)...")

        val deadline = System.currentTimeMillis() + timeoutMin * 60_000
        var last = ""
        var lastUpdated = 0L
        while (System.currentTimeMillis() < deadline) {
            delay(2500)
            val pollUrl = "$statusUrl&_t=${System.currentTimeMillis()}"
            val body = httpGet(pollUrl, 20_000) ?: continue
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                null
            } ?: continue
            val updated = json.optLong("updated", 0L)
            if (updated < lastUpdated) {
                continue
            }
            lastUpdated = updated
            val status = json.optJSONObject("status") ?: continue
            val stage = status.optString("stage")
            val detail = status.optString("detail")
            val line = "$stage: $detail"
            if (line != last) {
                last = line
                Log.i(TAG, line)
                notify("Fill Timesheet", line)
            }
            when (stage) {
                "done" -> {
                    val lines = mutableListOf<String>()
                    val arr = status.optJSONArray("report_lines")
                    if (arr != null) for (i in 0 until arr.length()) lines.add(arr.optString(i))
                    store.setVariable("codespace_last_status", detail, "STRING")
                    if (!dry && lines.isNotEmpty()) {
                        notify("Timesheet saved", "Review ${lines.size} day(s) in the app, then Submit All.")
                    } else {
                        notify("Timesheet Done", detail)
                    }
                    return Result(true, dry, detail, lines)
                }
                "failed" -> {
                    store.setVariable("codespace_last_status", detail, "STRING")
                    notify("Timesheet FAILED", detail)
                    return Result(false, dry, detail, emptyList())
                }
            }
        }
        notify("Fill Timesheet", "Timed out waiting for the pipeline. Check the codespace log later.")
        return Result(false, dry, "timed out", emptyList())
    }

    /**
     * Submits every week the last fill saved (still "Open") through the portal UI in the
     * codespace: sidebar Timesheet -> week -> Submit -> Ok. Triggered after the user has
     * reviewed the report and tapped Submit All.
     */
    suspend fun submitAll(store: VariableStore, notify: (String, String) -> Unit): Boolean {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        var base = resolveBaseUrl(cs, token, store)

        notify("Submit Timesheets", "Checking codespace...")
        if (!waitReachable("$base/status?key=$key", 15_000)) {
            notify("Submit Timesheets", "Codespace asleep - waking it (1-2 min)...")
            if (!ensureAvailable(cs, token) { notify("Submit Timesheets", it) }) {
                notify("Submit Timesheets", "Codespace did not become available.")
                return false
            }
            val fresh = awaitTunnel(cs, token, key, store, 240_000) {
                notify("Submit Timesheets", it)
            }
            if (fresh == null) {
                notify("Submit Timesheets", "Tunnel did not come up after waking. Retry in a minute.")
                return false
            }
            base = fresh
        }

        notify("Submit Timesheets", "Triggering submit...")
        val bhUser = store.getVariable("beehive_user")?.trim().orEmpty()
        val bhPass = store.getVariable("beehive_password").orEmpty()
        val bhEid = store.getVariable("beehive_user_id")?.trim().orEmpty()
        val submitBody = JSONObject().apply {
            if (bhUser.isNotBlank() && bhPass.isNotBlank()) {
                put("username", bhUser)
                put("password", bhPass)
                if (bhEid.isNotBlank()) put("employee_id", bhEid)
            }
        }.toString()
        if (!postJson("$base/submit?key=$key", submitBody)) {
            notify("Submit Timesheets", "Submit trigger failed.")
            return false
        }
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            delay(4000)
            val body = httpGet("$base/status?key=$key", 20_000) ?: continue
            val status = try {
                JSONObject(body).optJSONObject("status")
            } catch (e: Exception) {
                null
            } ?: continue
            val stage = status.optString("stage")
            val detail = status.optString("detail")
            val line = "$stage: $detail"
            if (line != last) {
                last = line
                Log.i(TAG, line)
                notify("Submit Timesheets", line)
            }
            when (stage) {
                "done" -> {
                    store.setVariable("codespace_last_status", detail, "STRING")
                    notify("Timesheets Submitted", detail)
                    return true
                }
                "failed" -> {
                    store.setVariable("codespace_last_status", detail, "STRING")
                    notify("Submit FAILED", detail)
                    return false
                }
            }
        }
        notify("Submit Timesheets", "Timed out waiting for submit. Check the codespace later.")
        return false
    }

    /**
     * Finds the public upload URL in priority order:
     *   1. `upload_base_url` variable (manual override)
     *   2. pipeline_urls.json in the repo (published by the codespace tunnel script)
     *   3. the legacy app.github.dev forwarded URL
     */
    /**
     * Morning briefing data from the codespace: upcoming holidays/weekly offs and
     * attendance days still inside the regularization window.
     *
     * Read-only; never writes to the portal. Returns null when the tunnel/calendar
     * cannot be reached, so the caller can say so instead of inventing dates.
     */
    suspend fun fetchBriefing(store: VariableStore): JSONObject? {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY

        var base = resolveBaseUrl(cs, token, store)
        if (!waitReachable("$base/status?key=$key", 12_000)) {
            Log.i(TAG, "Briefing: codespace asleep, waking")
            if (token.isNotBlank() && ensureAvailable(cs, token) { }) {
                val fresh = awaitTunnel(cs, token, key, store, 150_000) { }
                if (fresh != null) base = fresh
            }
        }

        val body = httpGet("$base/briefing?key=$key", 150_000)
        if (body == null) {
            Log.w(TAG, "Briefing: endpoint unreachable")
            return null
        }
        return try {
            val json = JSONObject(body)
            if (json.optBoolean("ok", false)) json else null
        } catch (e: Exception) {
            Log.w(TAG, "Briefing: bad JSON (${e.message})")
            null
        }
    }

    /**
     * Executes desktop-level Time-In / Time-Out for Work From Home without requiring
     * physical office geofence coordinates.
     */
    suspend fun triggerDesktopPunch(store: VariableStore, action: String): Boolean {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        val base = resolveBaseUrl(cs, token, store)

        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val url = URL("$base/punch?key=$key")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val payload = JSONObject().apply {
                    put("action", action)
                    put("mode", "desktop_wfh")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }
                val code = conn.responseCode
                Log.i(TAG, "Desktop WFH punch ($action) response code: $code")
                code in 200..299
            } catch (e: Exception) {
                Log.w(TAG, "Desktop WFH punch call failed: ${e.message}")
                false
            }
        }
    }

    /**
     * Executes desktop/browser-level WhatsApp booking for Mumbai Metro tickets.
     */
    suspend fun triggerMetroBooking(store: VariableStore, tripType: String): Boolean {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        val base = resolveBaseUrl(cs, token, store)

        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val url = URL("$base/metro?key=$key")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val payload = JSONObject().apply {
                    put("action", "book_ticket")
                    put("trip_type", tripType)
                    put("source", store.getStringVariable("metro_source_station").ifEmpty { "Andheri" })
                    put("destination", store.getStringVariable("metro_dest_station").ifEmpty { "Azad Nagar" })
                    put("bot_number", "+919670008889")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }
                val code = conn.responseCode
                Log.i(TAG, "Desktop Metro booking ($tripType) response code: $code")
                // The request is safely queued in KV. Wake the codespace in the
                // background so its daemon can consume it; never block the caller.
                if (code in 200..299 && token.isNotBlank()) {
                    bgScope.launch {
                        ensureAvailable(cs, token) { Log.i(TAG, "metro: $it") }
                    }
                }
                code in 200..299
            } catch (e: Exception) {
                Log.w(TAG, "Desktop Metro booking call failed: ${e.message}")
                false
            }
        }
    }

    suspend fun fetchMetroStatus(store: VariableStore): JSONObject? {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        val base = resolveBaseUrl(cs, token, store)
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val conn = URL("$base/metro/status?key=$key").openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                if (conn.responseCode == 200) {
                    JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                } else null
            } catch (e: Exception) {
                Log.d(TAG, "Metro status fetch skipped: ${e.message}")
                null
            }
        }
    }

    suspend fun fetchMetroTicket(context: Context, store: VariableStore, isReturn: Boolean): Boolean {
        val cs = store.getVariable("codespace_name")?.ifBlank { null } ?: DEFAULT_CODESPACE
        val token = store.getVariable("github_token") ?: ""
        val key = store.getVariable("upload_key")?.ifBlank { null } ?: DEFAULT_KEY
        val base = resolveBaseUrl(cs, token, store)
        val type = if (isReturn) "return" else "outward"
        val fileName = if (isReturn) "metro_return_qr.png" else "metro_outward_qr.png"

        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val url = URL("$base/metro/ticket?type=$type&key=$key")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                if (conn.responseCode == 200) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isNotEmpty()) {
                        val file = File(context.filesDir, fileName)
                        file.writeBytes(bytes)
                        if (isReturn) {
                            store.setReturnTicketReady(true)
                        } else {
                            store.setOutwardTicketReady(true)
                        }
                        Log.i(TAG, "Successfully fetched real Metro $type ticket from browser automation (${bytes.size} bytes)")
                        return@withContext true
                    }
                }
                false
            } catch (e: Exception) {
                Log.d(TAG, "Metro ticket fetch ($type) skipped: ${e.message}")
                false
            }
        }
    }

    private suspend fun resolveBaseUrl(cs: String, token: String, store: VariableStore): String {
        val override = store.getVariable("upload_base_url")?.trim()?.trimEnd('/')
        if (!override.isNullOrBlank()) {
            Log.i(TAG, "Using upload_base_url override: $override")
            return override
        }
        if (token.isNotBlank()) {
            val headers = mapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/vnd.github+json"
            )
            val body = httpGet(
                "https://api.github.com/repos/Pavilion108/beehive-automation/contents/pipeline_urls.json?ref=master",
                20_000, headers
            )
            if (body != null) {
                try {
                    val content = JSONObject(body).optString("content")
                    if (content.isNotBlank()) {
                        val decoded = android.util.Base64
                            .decode(content, android.util.Base64.DEFAULT)
                            .toString(Charsets.UTF_8)
                        val url = JSONObject(decoded).optString("upload_url").trimEnd('/')
                        if (url.startsWith("https://")) {
                            Log.i(TAG, "Tunnel URL from repo: $url")
                            return url
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not parse pipeline_urls.json: ${e.message}")
                }
            }
        }
        return DEFAULT_BASE_URL
    }

    private suspend fun ensureAvailable(cs: String, token: String, progress: (String) -> Unit): Boolean {
        if (token.isBlank()) {
            Log.w(TAG, "No github_token set - assuming the codespace is already running")
            return true
        }
        val api = "https://api.github.com/user/codespaces/$cs"
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Accept" to "application/vnd.github+json",
            "X-GitHub-Api-Version" to "2022-11-28"
        )
        if (stateOf(api, headers) == "Available") {
            Log.i(TAG, "Codespace already available")
            return true
        }
        progress("Starting codespace...")
        if (!postEmpty("$api/start", headers)) {
            progress("Cannot start codespace - token needs classic PAT scope 'codespace'")
            Log.w(TAG, "codespace start rejected - check token scope")
            return false
        }
        val deadline = System.currentTimeMillis() + 240_000
        var waited = 0L
        while (System.currentTimeMillis() < deadline) {
            delay(5000)
            waited += 5000
            val state = stateOf(api, headers)
            Log.i(TAG, "codespace state after ${waited / 1000}s: $state")
            if (state == "Available") {
                progress("Codespace available")
                return true
            }
        }
        return false
    }

    private fun stateOf(url: String, headers: Map<String, String>): String? {
        val body = httpGet(url, 20_000, headers) ?: return null
        return try {
            JSONObject(body).optString("state").ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }

    private fun httpGet(url: String, timeoutMs: Int, headers: Map<String, String> = emptyMap()): String? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                defaultUseCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store")
                setRequestProperty("Pragma", "no-cache")
                connectTimeout = 15_000
                readTimeout = timeoutMs
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "GET $url -> $code")
                conn.disconnect()
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            text
        } catch (e: Exception) {
            Log.w(TAG, "GET failed: $url (${e.message})")
            null
        }
    }

    private fun postJson(url: String, body: String): Boolean {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            Log.i(TAG, "POST $url -> $code")
            conn.disconnect()
            code in 200..399 || code == 409
        } catch (e: Exception) {
            Log.w(TAG, "POST failed: $url (${e.message})")
            false
        }
    }

    private fun postEmpty(url: String, headers: Map<String, String>): Boolean {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { }
            val code = conn.responseCode
            Log.i(TAG, "POST $url -> $code")
            conn.disconnect()
            // 200 started, 202 already starting, 304 already available, 409 conflict
            code in 200..399 || code == 409
        } catch (e: Exception) {
            Log.w(TAG, "POST failed: $url (${e.message})")
            false
        }
    }

    /**
     * After a wake, the tunnel URL changes and the repo copy is updated only once the
     * new server answers 200. Poll the repo and probe until a reachable URL appears.
     */
    private suspend fun awaitTunnel(
        cs: String,
        token: String,
        key: String,
        store: VariableStore,
        timeoutMs: Long,
        progress: (String) -> Unit
    ): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var waited = 0L
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            val candidate = resolveBaseUrl(cs, token, store)
            if (candidate != last) {
                Log.i(TAG, "tunnel candidate: $candidate")
                last = candidate
            }
            if (httpGet("$candidate/status?key=$key", 10_000) != null) {
                progress("Tunnel ready")
                return candidate
            }
            delay(8_000)
            waited += 8_000
            progress("Waiting for tunnel... ${waited / 1000}s")
        }
        return null
    }

    private suspend fun waitReachable(url: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (httpGet(url, 10_000) != null) return true
            delay(5000)
        }
        return false
    }

    private fun multipartUpload(
        url: String,
        file: File,
        fields: List<String>,
        readTimeoutMs: Int
    ): String? {
        return try {
            val boundary = "----AutoMateBoundary" + UUID.randomUUID().toString().replace("-", "")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            BufferedOutputStream(conn.outputStream).use { out ->
                fun line(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
                fields.forEach { f ->
                    val idx = f.indexOf('=')
                    if (idx <= 0) return@forEach
                    line("--$boundary\r\n")
                    line("Content-Disposition: form-data; name=\"${f.substring(0, idx)}\"\r\n\r\n")
                    line(f.substring(idx + 1) + "\r\n")
                }
                line("--$boundary\r\n")
                line("Content-Disposition: form-data; name=\"trace\"; filename=\"${file.name}\"\r\n")
                line("Content-Type: application/octet-stream\r\n\r\n")
                file.inputStream().use { it.copyTo(out) }
                line("\r\n--$boundary--\r\n")
            }
            val code = conn.responseCode
            val text = try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: Exception) {
                ""
            }
            Log.i(TAG, "upload -> $code (${text.take(200)})")
            conn.disconnect()
            if (code in 200..299) text else null
        } catch (e: Exception) {
            Log.e(TAG, "Upload failed", e)
            null
        }
    }
}
