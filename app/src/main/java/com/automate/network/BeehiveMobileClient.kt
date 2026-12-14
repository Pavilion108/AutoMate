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
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Date
import java.util.Locale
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

    data class RegularizationCandidate(
        val date: String,
        val day: String,
        val status: String,
        val daysAgo: Int,
        val daysLeft: Int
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
    suspend fun validateUserName(username: String = DEFAULT_USER_NAME): Int? = withContext(Dispatchers.IO) {
        val creds = getCredentials()
        val soap = """
            <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
              <soapenv:Header>
                <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
              </soapenv:Header>
              <soapenv:Body>
                <tem:ValidateUserName>
                  <tem:username>$username</tem:username>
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
            Log.i(TAG, "Validated user '$username' -> iduser=$userId")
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
     * Reengineered regularisation list: absent / half-day rows from Beehive's own
     * calendar within the 7-day window, INCLUDING today (old code skipped day 0).
     */
    suspend fun getRegularizationCandidates(): List<RegularizationCandidate> = withContext(Dispatchers.IO) {
        val result = mutableListOf<RegularizationCandidate>()
        try {
            val creds = getCredentials()
            val userId = getUserId()
            val today = LocalDate.now()
            val fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US)
            val months = linkedSetOf(YearMonth.from(today.minusDays(7L)), YearMonth.from(today))
            val seen = mutableSetOf<String>()
            for (month in months) {
                val start = month.atDay(1).format(fmt)
                val end = month.atEndOfMonth().format(fmt)
                val soap = """
                    <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tem="http://tempuri.org/">
                      <soapenv:Header>
                        <APIKey xmlns="http://beehivehronline.com/v1">${creds.apiKey}</APIKey>
                        <APICode xmlns="http://beehivehronline.com/v1">${creds.apiCode}</APICode>
                      </soapenv:Header>
                      <soapenv:Body>
                        <tem:GetCalendarNew>
                          <tem:userid>$userId</tem:userid>
                          <tem:start>$start</tem:start>
                          <tem:end>$end</tem:end>
                          <tem:pageType></tem:pageType>
                        </tem:GetCalendarNew>
                      </soapenv:Body>
                    </soapenv:Envelope>
                """.trimIndent()
                val xml = callSoap(
                    creds.apiUrl,
                    "http://tempuri.org/IBeehiveMobileService/GetCalendarNew",
                    soap
                ) ?: continue
                Regex("<a:CalendarDataNew>(.*?)</a:CalendarDataNew>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(xml).forEach { match ->
                        val block = match.groupValues[1]
                        val type = Regex("<a:type>(.*?)</a:type>").find(block)?.groupValues?.get(1).orEmpty()
                        if (!type.equals("status", ignoreCase = true)) return@forEach
                        val title = Regex("<a:title>(.*?)</a:title>").find(block)?.groupValues?.get(1).orEmpty().trim()
                        val lower = title.lowercase(Locale.US)
                        if (lower.isEmpty() || lower.contains("leave") || lower.contains("holiday") ||
                            lower.contains("weekly") || lower.contains("week off") || lower == "wo" || lower == "off"
                        ) return@forEach
                        val regularizable = lower.contains("absent") || lower.contains("half day")
                        if (!regularizable) return@forEach
                        val rawStart = Regex("<a:start>(.*?)</a:start>").find(block)?.groupValues?.get(1).orEmpty()
                        val dateText = rawStart.substringBefore("T")
                        val date = runCatching { LocalDate.parse(dateText) }.getOrNull() ?: return@forEach
                        if (!seen.add(date.toString())) return@forEach
                        val daysAgo = ChronoUnit.DAYS.between(date, today).toInt()
                        if (daysAgo !in 0..7) return@forEach
                        result.add(
                            RegularizationCandidate(
                                date = date.format(fmt),
                                day = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US),
                                status = title,
                                daysAgo = daysAgo,
                                daysLeft = 7 - daysAgo
                            )
                        )
                    }
            }
            result.sortBy { it.daysAgo }
        } catch (e: Exception) {
            Log.w(TAG, "Regularization query failed: ${e.message}")
        }
        result
    }

    /**
     * Converts Beehive's own InTime string (e.g. "10:59 AM", "10:59:30 AM", "22:59")
     * into epoch millis on today's local date. Used so timeout math is anchored to the
     * time Beehive actually recorded, not to when the app happened to notice it.
     */
    fun parseAttendanceClockToEpochMs(clock: String): Long? {
        val value = clock.trim()
        if (value.isEmpty()) return null
        val today = Calendar.getInstance()
        val patterns = listOf(
            "h:mm a", "h:mm:ss a", "HH:mm", "HH:mm:ss",
            "dd-MM-yyyy h:mm a", "dd-MM-yyyy HH:mm", "dd/MM/yyyy h:mm a", "dd/MM/yyyy HH:mm"
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.isLenient = false
                val parsed = fmt.parse(value) ?: continue
                val cal = Calendar.getInstance().apply { time = parsed }
                cal.set(Calendar.YEAR, today.get(Calendar.YEAR))
                cal.set(Calendar.MONTH, today.get(Calendar.MONTH))
                cal.set(Calendar.DAY_OF_MONTH, today.get(Calendar.DAY_OF_MONTH))
                return cal.timeInMillis
            } catch (_: Exception) {
            }
        }
        return null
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
        val stored = variableStore.getStringVariable("beehive_user_id")
        return stored.toIntOrNull() ?: DEFAULT_USER_ID
    }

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
