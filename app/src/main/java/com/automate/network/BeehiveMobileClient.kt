package com.automate.network

import android.content.Context
import android.util.Base64
import android.util.Log
import com.automate.engine.VariableStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BeehiveMobileClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val variableStore: VariableStore
) {
    companion object {
        private const val TAG = "BeehiveMobileClient"
        const val DEFAULT_HRMS_URL = "https://dkothary.beehivehcm.com"
        const val DEFAULT_API_URL = "https://dkothary.beehivehcm.com/MobileAPI/BeehiveMobileService.svc"
        const val DEFAULT_API_CODE = "ZGtvdGhhcnk="
        const val DEFAULT_API_KEY = "eb1d5e90-e055-4110-b136-b0da97df9af4"
        const val DEFAULT_USER_ID = 176
        const val DEFAULT_USER_NAME = "E0099"
    }

    data class ApiCredentials(
        val apiUrl: String,
        val apiCode: String,
        val apiKey: String
    )

    data class RegularizationItem(
        val date: String,
        val day: String,
        val status: String,
        val daysAgo: Int,
        val daysLeft: Int
    )

    data class AttendanceStatus(
        val isError: Boolean,
        val errorMsg: String,
        val inTime: String,
        val outTime: String,
        val inTimeStatus: String,
        val isInTime: Boolean,
        val isOutTime: Boolean,
        val shiftOutTime: String
    )

    data class AttendanceDay(
        val isError: Boolean,
        val errorMsg: String,
        val dailyAttendanceId: Int,
        val fullDayStatus: String,
        val inTime: String,
        val outTime: String,
        val shiftInTime: String,
        val shiftOutTime: String,
        val workingHours: String
    )

    data class FinalDayPreview(
        val isError: Boolean,
        val errorMsg: String,
        val finalDayStatus: String,
        val totalWorkingHours: String
    )

    data class ApplicationSaveResult(
        val isError: Boolean,
        val errorMsg: String,
        val applicationId: Int
    )

    sealed class PunchResult {
        data class Success(val message: String, val recordedTime: String) : PunchResult()
        data class Failure(val error: String) : PunchResult()
    }

    /**
     * Resolves API URL, Code, and Key from the server's MobileSetup endpoint.
     */
    suspend fun fetchApiSetup(hrmsUrl: String = DEFAULT_HRMS_URL): ApiCredentials? = withContext(Dispatchers.IO) {
        try {
            val url = URL("${hrmsUrl.trim().removeSuffix("/")}/MobileSetup/GetAPI")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("DovL21vYmlsZWFwaTIuYmVlaGl2ZXNv", "MobileApp")
            }

            val payload = JSONObject().apply {
                put("device", "DovL21vYmlsZWFwaTIuYmVlaGl2ZXNv")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }

            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "GetAPI failed with HTTP ${conn.responseCode}")
                return@withContext null
            }

            val response = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(response)
            if (json.optBoolean("IsError", false)) {
                Log.w(TAG, "GetAPI returned error: ${json.optString("ErrorMsg")}")
                return@withContext null
            }

            val rawAuth = json.optString("AuthToken", "")
            if (rawAuth.isBlank()) return@withContext null

            val decoded = String(Base64.decode(rawAuth, Base64.DEFAULT), Charsets.UTF_8)
            val parts = decoded.split("####")
            if (parts.size >= 3) {
                val creds = ApiCredentials(
                    apiUrl = parts[0],
                    apiCode = parts[1],
                    apiKey = parts[2]
                )
                variableStore.setVariable("beehive_api_url", creds.apiUrl)
                variableStore.setVariable("beehive_api_code", creds.apiCode)
                variableStore.setVariable("beehive_api_key", creds.apiKey)
                Log.i(TAG, "Resolved Beehive credentials: url=${creds.apiUrl}, code=${creds.apiCode}")
                return@withContext creds
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchApiSetup error: ${e.message}", e)
        }
        null
    }

    /**
     * Validates employee username (e.g. "E0099") and returns numeric user ID (e.g. 176).
     */
    suspend fun validateUserName(username: String? = null): Int? = withContext(Dispatchers.IO) {
        val resolvedName = username?.trim()?.ifBlank { null }
            ?: variableStore.getBeehiveUser().ifBlank { DEFAULT_USER_NAME }
        val creds = getCredentials()
        val soap = """
            <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
              <soapenv:Header>
                <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
              </soapenv:Header>
              <soapenv:Body>
                <tem:ValidateUserName>
                  <tem:username>$resolvedName</tem:username>
                </tem:ValidateUserName>
              </soapenv:Body>
            </soapenv:Envelope>
        """.trimIndent()

        val xml = callSoap(creds.apiUrl, "http://tempuri.org/IBeehiveMobileService/ValidateUserName", soap)
            ?: return@withContext null

        val isError = Regex("<a:IsError>([^<]*)</a:IsError>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: true
        if (isError) {
            val err = Regex("<a:ErrorMsg>([^<]*)</a:ErrorMsg>").find(xml)?.groupValues?.get(1) ?: "Unknown"
            Log.w(TAG, "ValidateUserName returned error: $err")
            return@withContext null
        }

        val userId = Regex("<a:userid>([^<]*)</a:userid>").find(xml)?.groupValues?.get(1)?.toIntOrNull()
        if (userId != null) {
            variableStore.setVariable("beehive_user_id", userId.toString())
            Log.i(TAG, "Validated user '$resolvedName' -> iduser=$userId")
        }
        userId
    }

    /**
     * Gets today's real attendance status directly from Beehive server.
     */
    suspend fun getAttendanceStatus(userId: Int? = null): AttendanceStatus? = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()

        val soap = """
            <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
              <soapenv:Header>
                <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
              </soapenv:Header>
              <soapenv:Body>
                <tem:GetMeAttendance>
                  <tem:userid>$resolvedUserId</tem:userid>
                </tem:GetMeAttendance>
              </soapenv:Body>
            </soapenv:Envelope>
        """.trimIndent()

        val xml = callSoap(creds.apiUrl, "http://tempuri.org/IBeehiveMobileService/GetMeAttendance", soap)
            ?: return@withContext null

        val isError = Regex("<a:IsError>([^<]*)</a:IsError>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: true
        val errorMsg = Regex("<a:ErrorMsg>([^<]*)</a:ErrorMsg>").find(xml)?.groupValues?.get(1) ?: ""
        val inTime = Regex("<a:InTime>([^<]*)</a:InTime>").find(xml)?.groupValues?.get(1) ?: ""
        val outTime = Regex("<a:OutTime>([^<]*)</a:OutTime>").find(xml)?.groupValues?.get(1) ?: ""
        val inTimeStatus = Regex("<a:InTimeStatus>([^<]*)</a:InTimeStatus>").find(xml)?.groupValues?.get(1) ?: ""
        val isInTime = Regex("<a:IsInTime>([^<]*)</a:IsInTime>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: false
        val isOutTime = Regex("<a:IsOutTime>([^<]*)</a:IsOutTime>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: false
        val shiftOutTime = Regex("<a:ShiftOutTime>([^<]*)</a:ShiftOutTime>").find(xml)?.groupValues?.get(1) ?: ""

        AttendanceStatus(
            isError = isError,
            errorMsg = errorMsg,
            inTime = inTime,
            outTime = outTime,
            inTimeStatus = inTimeStatus,
            isInTime = isInTime,
            isOutTime = isOutTime,
            shiftOutTime = shiftOutTime
        )
    }

    /**
     * Returns absent / half-day items inside the 7-day regularization window.
     * The range deliberately spans yesterday-minus-a-week so the window is correct
     * even on the first days of a month. Leave, Half Day Leave, weekly off and
     * holidays are excluded because they must never be converted into attendance.
     */
    suspend fun getCalendarRegularization(userId: Int? = null): List<RegularizationItem> = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()

        val today = java.time.LocalDate.now()
        val windowStart = today.minusDays(8)
        val dateFormat = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy", java.util.Locale.US)

        // GetCalendarNew returns the month you ask for. A window that crosses a
        // month boundary therefore needs one call per month, or the last few days
        // of the previous month (exactly the 7-day window) are silently missed.
        val months = linkedSetOf<java.time.YearMonth>()
        months.add(java.time.YearMonth.from(windowStart))
        months.add(java.time.YearMonth.from(today))

        val result = mutableListOf<RegularizationItem>()
        val seen = mutableSetOf<String>()

        for (month in months) {
            val soap = """
                <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
                  <soapenv:Header>
                    <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                    <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
                  </soapenv:Header>
                  <soapenv:Body>
                    <tem:GetCalendarNew>
                      <tem:userid>$resolvedUserId</tem:userid>
                      <tem:start>${month.atDay(1).format(dateFormat)}</tem:start>
                      <tem:end>${month.atEndOfMonth().format(dateFormat)}</tem:end>
                      <tem:pageType></tem:pageType>
                    </tem:GetCalendarNew>
                  </soapenv:Body>
                </soapenv:Envelope>
            """.trimIndent()

            val xml = callSoap(creds.apiUrl, "http://tempuri.org/IBeehiveMobileService/GetCalendarNew", soap)
                ?: continue
            val items = Regex("<a:CalendarDataNew>(.*?)</a:CalendarDataNew>", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml)

            for (it in items) {
                val block = it.groupValues[1]
                val type = Regex("<a:type>(.*?)</a:type>").find(block)?.groupValues?.get(1) ?: ""
                if (type != "status") continue

                val title = Regex("<a:title>(.*?)</a:title>").find(block)?.groupValues?.get(1) ?: ""
                if (!com.automate.engine.RegularizationCalc.isRegularizableTitle(title)) continue

                val startTag = Regex("<a:start>(.*?)</a:start>").find(block)?.groupValues?.get(1) ?: ""
                val datePart = startTag.split("T").firstOrNull() ?: continue
                if (!seen.add(datePart)) continue
                val itemDate = try { java.time.LocalDate.parse(datePart) } catch (e: Exception) { null } ?: continue

                val daysAgo = java.time.temporal.ChronoUnit.DAYS.between(itemDate, today).toInt()
                if (daysAgo in 1..7) {
                    result.add(
                        RegularizationItem(
                            date = itemDate.format(dateFormat),
                            day = itemDate.dayOfWeek.getDisplayName(
                                java.time.format.TextStyle.FULL,
                                java.util.Locale.US
                            ),
                            status = title,
                            daysAgo = daysAgo,
                            daysLeft = (7 - daysAgo).coerceAtLeast(0)
                        )
                    )
                }
            }
        }
        result.sortedByDescending { it.daysAgo }
    }

    /**
     * Fetches one day's attendance (DailyAttendanceID, real Time In/Out and shift).
     * This is the same read-only call the official regularization screen uses.
     */
    suspend fun getAttendance(date: String, userId: Int? = null): AttendanceDay? = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()
        val inner = "<tem:userid>$resolvedUserId</tem:userid><tem:date>${xmlEscape(date)}</tem:date>"
        val xml = callSoap(
            creds.apiUrl,
            "http://tempuri.org/IBeehiveMobileService/GetAttendance",
            soapEnvelope("GetAttendance", inner, creds)
        ) ?: return@withContext null

        AttendanceDay(
            isError = tagValue(xml, "IsError").toBoolean(),
            errorMsg = tagValue(xml, "ErrorMsg"),
            dailyAttendanceId = tagValue(xml, "DailyAttendanceID").toIntOrNull() ?: 0,
            fullDayStatus = tagValue(xml, "FullDayStatus"),
            inTime = tagValue(xml, "InTime"),
            outTime = tagValue(xml, "OutTime"),
            shiftInTime = tagValue(xml, "ShiftInTime"),
            shiftOutTime = tagValue(xml, "ShiftOutTime"),
            workingHours = tagValue(xml, "WorkingHours")
        )
    }

    /**
     * Read-only preview. The official app shows this before saving so the user can
     * see that the proposed times really produce "Present".
     */
    suspend fun getFinalDayStatus(
        date: String,
        inTime: String,
        outDate: String,
        outTime: String,
        dailyAttendanceId: Int,
        reason: String,
        userId: Int? = null
    ): FinalDayPreview? = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()
        val inner = buildString {
            append("<tem:userid>$resolvedUserId</tem:userid>")
            append("<tem:AttendanceApplicationID>0</tem:AttendanceApplicationID>")
            append("<tem:DailyattendanceID>$dailyAttendanceId</tem:DailyattendanceID>")
            append("<tem:InDate>${xmlEscape(date)}</tem:InDate>")
            append("<tem:InTime>${xmlEscape(inTime)}</tem:InTime>")
            append("<tem:OutDate>${xmlEscape(outDate)}</tem:OutDate>")
            append("<tem:OutTime>${xmlEscape(outTime)}</tem:OutTime>")
            append("<tem:AttendanceType>Regularize</tem:AttendanceType>")
            append("<tem:Reason>${xmlEscape(reason)}</tem:Reason>")
        }
        val xml = callSoap(
            creds.apiUrl,
            "http://tempuri.org/IBeehiveMobileService/GetAttendanceFinalDayStatus",
            soapEnvelope("GetAttendanceFinalDayStatus", inner, creds)
        ) ?: return@withContext null

        FinalDayPreview(
            isError = tagValue(xml, "IsError").toBoolean(),
            errorMsg = tagValue(xml, "ErrorMsg"),
            finalDayStatus = tagValue(xml, "finalDayStatus"),
            totalWorkingHours = tagValue(xml, "totalWorkingHours")
        )
    }

    /**
     * Submits the regularization application. This is a write, so callers must have
     * explicit user approval first.
     */
    suspend fun saveAttendanceApplication(
        date: String,
        inTime: String,
        outDate: String,
        outTime: String,
        dailyAttendanceId: Int,
        reason: String,
        userId: Int? = null
    ): ApplicationSaveResult = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()
        val inner = buildString {
            append("<tem:AttendanceApplicationID>0</tem:AttendanceApplicationID>")
            append("<tem:userid>$resolvedUserId</tem:userid>")
            append("<tem:InDate>${xmlEscape(date)}</tem:InDate>")
            append("<tem:InTime>${xmlEscape(inTime)}</tem:InTime>")
            append("<tem:OutDate>${xmlEscape(outDate)}</tem:OutDate>")
            append("<tem:OutTime>${xmlEscape(outTime)}</tem:OutTime>")
            append("<tem:AttendanceType>Regularize</tem:AttendanceType>")
            append("<tem:Reason>${xmlEscape(reason)}</tem:Reason>")
            append("<tem:DailyattendanceID>$dailyAttendanceId</tem:DailyattendanceID>")
        }
        val xml = callSoap(
            creds.apiUrl,
            "http://tempuri.org/IBeehiveMobileService/SaveAttendanceApplication",
            soapEnvelope("SaveAttendanceApplication", inner, creds)
        ) ?: return@withContext ApplicationSaveResult(true, "No response from Beehive", 0)

        if (!xml.contains("<a:IsError>")) {
            return@withContext ApplicationSaveResult(true, "Unparseable Beehive response", 0)
        }
        ApplicationSaveResult(
            isError = tagValue(xml, "IsError").toBoolean(),
            errorMsg = tagValue(xml, "ErrorMsg"),
            applicationId = tagValue(xml, "AttendanceApplicationID").toIntOrNull() ?: 0
        )
    }

    /**
     * Punches TIME IN headlessly directly to the server.
     */
    suspend fun punchTimeIn(latitude: Double, longitude: Double, userId: Int? = null): PunchResult = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()

        Log.i(TAG, "Submitting headless TIME IN punch: user=$resolvedUserId, pos=($latitude, $longitude)")

        val soap = """
            <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
              <soapenv:Header>
                <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
              </soapenv:Header>
              <soapenv:Body>
                <tem:TimeIn>
                  <tem:userid>$resolvedUserId</tem:userid>
                  <tem:latitude>$latitude</tem:latitude>
                  <tem:longitude>$longitude</tem:longitude>
                </tem:TimeIn>
              </soapenv:Body>
            </soapenv:Envelope>
        """.trimIndent()

        val xml = callSoap(creds.apiUrl, "http://tempuri.org/IBeehiveMobileService/TimeIn", soap)
            ?: return@withContext PunchResult.Failure("Network error communicating with Beehive server")

        val isError = Regex("<a:IsError>([^<]*)</a:IsError>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: true
        val errorMsg = Regex("<a:ErrorMsg>([^<]*)</a:ErrorMsg>").find(xml)?.groupValues?.get(1) ?: ""

        if (!isError) {
            Log.i(TAG, "TIME IN punch SUCCESS via headless API!")
            PunchResult.Success("Time IN marked successfully", "")
        } else {
            Log.w(TAG, "TIME IN punch rejected by server: $errorMsg")
            PunchResult.Failure(errorMsg)
        }
    }

    /**
     * Punches TIME OUT headlessly directly to the server.
     */
    suspend fun punchTimeOut(latitude: Double, longitude: Double, userId: Int? = null): PunchResult = withContext(Dispatchers.IO) {
        val resolvedUserId = userId ?: getUserId()
        val creds = getCredentials()

        Log.i(TAG, "Submitting headless TIME OUT punch: user=$resolvedUserId, pos=($latitude, $longitude)")

        val soap = """
            <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
              <soapenv:Header>
                <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
              </soapenv:Header>
              <soapenv:Body>
                <tem:TimeOut>
                  <tem:userid>$resolvedUserId</tem:userid>
                  <tem:latitude>$latitude</tem:latitude>
                  <tem:longitude>$longitude</tem:longitude>
                </tem:TimeOut>
              </soapenv:Body>
            </soapenv:Envelope>
        """.trimIndent()

        val xml = callSoap(creds.apiUrl, "http://tempuri.org/IBeehiveMobileService/TimeOut", soap)
            ?: return@withContext PunchResult.Failure("Network error communicating with Beehive server")

        val isError = Regex("<a:IsError>([^<]*)</a:IsError>").find(xml)?.groupValues?.get(1)?.toBoolean() ?: true
        val errorMsg = Regex("<a:ErrorMsg>([^<]*)</a:ErrorMsg>").find(xml)?.groupValues?.get(1) ?: ""

        if (!isError) {
            Log.i(TAG, "TIME OUT punch SUCCESS via headless API!")
            PunchResult.Success("Time OUT marked successfully", "")
        } else {
            Log.w(TAG, "TIME OUT punch rejected by server: $errorMsg")
            PunchResult.Failure(errorMsg)
        }
    }

    private suspend fun getCredentials(): ApiCredentials {
        val apiUrl = variableStore.getStringVariable("beehive_api_url")
            .ifEmpty { DEFAULT_API_URL }
        val apiCode = variableStore.getStringVariable("beehive_api_code")
            .ifEmpty { DEFAULT_API_CODE }
        val apiKey = variableStore.getStringVariable("beehive_api_key")
            .ifEmpty { DEFAULT_API_KEY }
        return ApiCredentials(apiUrl, apiCode, apiKey)
    }

    private suspend fun getUserId(): Int {
        val stored = variableStore.getStringVariable("beehive_user_id").toIntOrNull()
        if (stored != null) return stored
        // First punch after install / after switching accounts: resolve the id from
        // the configured login instead of silently using the original owner's id.
        val configured = variableStore.getBeehiveUser().ifBlank { DEFAULT_USER_NAME }
        return validateUserName(configured) ?: DEFAULT_USER_ID
    }

    private fun soapEnvelope(action: String, inner: String, creds: ApiCredentials): String = """
        <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
          <soapenv:Header>
            <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
            <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
          </soapenv:Header>
          <soapenv:Body>
            <tem:$action>$inner</tem:$action>
          </soapenv:Body>
        </soapenv:Envelope>
    """.trimIndent()

    private fun tagValue(xml: String, tag: String): String =
        Regex("<a:$tag>([^<]*)</a:$tag>").find(xml)?.groupValues?.get(1) ?: ""

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun callSoap(endpoint: String, soapAction: String, envelope: String): String? {
        return try {
            val url = URL(endpoint)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
                setRequestProperty("SOAPAction", soapAction)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(envelope)
                it.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) {
                Log.w(TAG, "SOAP call to $soapAction failed with HTTP $code: ${text.take(200)}")
            }
            text
        } catch (e: Exception) {
            Log.e(TAG, "callSoap error for $soapAction: ${e.message}", e)
            null
        }
    }
}
