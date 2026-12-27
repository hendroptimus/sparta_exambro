package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ExamStatusResponse(
    val exitUnlocked: Boolean,
    val status: String,
    val isLocked: Boolean = false,
    val hasExplicitLockState: Boolean = false,
    val violationCount: Int? = null
)

class ExamApiClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun fetchExamStatus(
        baseUrl: String,
        cookieHeader: String?
    ): ExamStatusResponse? = withContext(Dispatchers.IO) {
        val endpoint = "${ExamPreferences.normalizeBaseUrl(baseUrl)}api/exam_status.php"
        val requestBuilder = Request.Builder()
            .url(endpoint)
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")

        if (!cookieHeader.isNullOrBlank()) {
            requestBuilder.header("Cookie", cookieHeader)
        }

        return@withContext try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string()?.trim().orEmpty()
                if (body.isEmpty()) return@withContext null
                parseExamStatusJson(body)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun reportViolation(
        baseUrl: String,
        cookieHeader: String?,
        reason: String,
        violationCount: Int,
        maxViolations: Int,
        locallyLocked: Boolean,
        currentPage: String?
    ): ExamStatusResponse? = withContext(Dispatchers.IO) {
        val endpoint = "${ExamPreferences.normalizeBaseUrl(baseUrl)}api/exam_violation.php"
        val payload = JSONObject().apply {
            put("type", "app_background")
            put("reason", reason)
            put("count", violationCount)
            put("max_violations", maxViolations)
            put("locked", locallyLocked)
            put("page", currentPage.orEmpty())
            put("source", "android_app")
        }
        val requestBuilder = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")

        if (!cookieHeader.isNullOrBlank()) {
            requestBuilder.header("Cookie", cookieHeader)
        }

        return@withContext try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string()?.trim().orEmpty()
                if (body.isEmpty()) return@withContext null
                parseExamStatusJson(body)
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseExamStatusJson(rawJson: String): ExamStatusResponse? {
        return try {
            val root = JSONObject(rawJson)
            val dataObj = root.optJSONObject("data") ?: root

            val exitUnlocked = readFlexibleBoolean(dataObj, "exit_unlocked") ||
                readFlexibleBoolean(root, "exit_unlocked")

            val status = dataObj.optString("status", root.optString("status", ""))
                .trim()
                .lowercase(Locale.ROOT)

            val explicitLockKey = listOf("locked", "is_locked", "violation_locked", "session_locked")
            var hasLockKey = false
            var keyLockedValue = false
            for (key in explicitLockKey) {
                if (dataObj.has(key) && !dataObj.isNull(key)) {
                    hasLockKey = true
                    keyLockedValue = keyLockedValue || readFlexibleBoolean(dataObj, key)
                } else if (root.has(key) && !root.isNull(key)) {
                    hasLockKey = true
                    keyLockedValue = keyLockedValue || readFlexibleBoolean(root, key)
                }
            }

            val statusIndicatesLocked = status in LOCKED_STATUSES
            val statusIndicatesUnlocked = status in UNLOCKED_STATUSES

            val isLocked = if (hasLockKey) {
                keyLockedValue || statusIndicatesLocked
            } else {
                statusIndicatesLocked
            }
            val hasExplicitLockState = hasLockKey || statusIndicatesLocked || statusIndicatesUnlocked

            val count = readOptionalInt(dataObj, "violation_count")
                ?: readOptionalInt(dataObj, "violations")
                ?: readOptionalInt(root, "violation_count")
                ?: readOptionalInt(root, "violations")

            ExamStatusResponse(
                exitUnlocked = exitUnlocked,
                status = status,
                isLocked = isLocked,
                hasExplicitLockState = hasExplicitLockState,
                violationCount = count
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readFlexibleBoolean(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        return when (val value = obj.opt(key)) {
            is Boolean -> value
            is Number -> value.toInt() == 1
            is String -> value.equals("true", ignoreCase = true) || value == "1"
            else -> false
        }
    }

    private fun readOptionalInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val value = obj.opt(key)) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val LOCKED_STATUSES = setOf("locked", "blocked", "suspended", "violation", "frozen")
        private val UNLOCKED_STATUSES = setOf("active", "unlocked", "reset", "running", "ongoing", "in_progress")
    }
}
