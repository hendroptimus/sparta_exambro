package com.example

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

class ExamPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getBaseUrl(): String {
        val stored = prefs.getString(KEY_BASE_URL, null)?.trim()
        return if (stored.isNullOrEmpty()) DEFAULT_BASE_URL else stored
    }

    fun setBaseUrl(rawUrl: String): String {
        val normalized = normalizeBaseUrl(rawUrl)
        prefs.edit().putString(KEY_BASE_URL, normalized).apply()
        return normalized
    }

    fun isPlaceholderUrl(url: String = getBaseUrl()): Boolean {
        return url.contains("[IP_SERVER]", ignoreCase = true) || url.isBlank()
    }

    // Konfigurasi batas maksimal pelanggaran (default: 1 = langsung kunci pada pelanggaran pertama)
    fun getMaxViolations(): Int {
        return prefs.getInt(KEY_MAX_VIOLATIONS, DEFAULT_MAX_VIOLATIONS)
            .coerceIn(MIN_VIOLATIONS, MAX_VIOLATIONS_LIMIT)
    }

    fun setMaxViolations(value: Int) {
        prefs.edit()
            .putInt(KEY_MAX_VIOLATIONS, value.coerceIn(MIN_VIOLATIONS, MAX_VIOLATIONS_LIMIT))
            .apply()
    }

    fun getViolationCount(): Int = prefs.getInt(KEY_VIOLATION_COUNT, 0).coerceAtLeast(0)

    fun setViolationCount(count: Int) {
        prefs.edit().putInt(KEY_VIOLATION_COUNT, count.coerceAtLeast(0)).apply()
    }

    fun isViolationLocked(): Boolean = prefs.getBoolean(KEY_IS_VIOLATION_LOCKED, false)

    fun isLockedByServer(): Boolean = prefs.getBoolean(KEY_LOCKED_BY_SERVER, false)

    fun setViolationLocked(locked: Boolean, byServer: Boolean = false) {
        prefs.edit()
            .putBoolean(KEY_IS_VIOLATION_LOCKED, locked)
            .putBoolean(KEY_LOCKED_BY_SERVER, if (locked) byServer else false)
            .apply()
    }

    fun clearViolationState() {
        prefs.edit()
            .putInt(KEY_VIOLATION_COUNT, 0)
            .putBoolean(KEY_IS_VIOLATION_LOCKED, false)
            .putBoolean(KEY_LOCKED_BY_SERVER, false)
            .apply()
    }

    fun verifyAdminPin(inputPin: String): Boolean {
        val savedHash = prefs.getString(KEY_ADMIN_PIN_HASH, null)
        val savedSalt = prefs.getString(KEY_ADMIN_PIN_SALT, null)
        if (savedHash.isNullOrEmpty() || savedSalt.isNullOrEmpty()) {
            return MessageDigest.isEqual(
                hashPin(inputPin, DEFAULT_SALT).toByteArray(Charsets.UTF_8),
                hashPin(DEFAULT_ADMIN_PIN, DEFAULT_SALT).toByteArray(Charsets.UTF_8)
            )
        }
        val candidateHash = hashPin(inputPin, savedSalt)
        return MessageDigest.isEqual(
            candidateHash.toByteArray(Charsets.UTF_8),
            savedHash.toByteArray(Charsets.UTF_8)
        )
    }

    fun setAdminPin(newPin: String) {
        val saltBytes = ByteArray(16)
        SecureRandom().nextBytes(saltBytes)
        val saltBase64 = Base64.encodeToString(saltBytes, Base64.NO_WRAP)
        val hashed = hashPin(newPin, saltBase64)
        prefs.edit()
            .putString(KEY_ADMIN_PIN_SALT, saltBase64)
            .putString(KEY_ADMIN_PIN_HASH, hashed)
            .apply()
    }

    private fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val combined = "$salt:$pin".toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(digest.digest(combined), Base64.NO_WRAP)
    }

    companion object {
        const val PREFS_NAME = "sparta_exam_prefs"
        const val KEY_BASE_URL = "server_base_url"
        private const val KEY_ADMIN_PIN_HASH = "admin_pin_hash"
        private const val KEY_ADMIN_PIN_SALT = "admin_pin_salt"

        private const val KEY_MAX_VIOLATIONS = "max_violations"
        private const val KEY_VIOLATION_COUNT = "violation_count"
        private const val KEY_IS_VIOLATION_LOCKED = "is_violation_locked"
        private const val KEY_LOCKED_BY_SERVER = "locked_by_server"

        const val DEFAULT_BASE_URL = "http://[IP_SERVER]/sparta-browser/"
        const val DEFAULT_MAX_VIOLATIONS = 1
        const val MIN_VIOLATIONS = 1
        const val MAX_VIOLATIONS_LIMIT = 10

        private const val DEFAULT_ADMIN_PIN = "3333"
        private const val DEFAULT_SALT = "sparta-smkn3-tjp-static-salt"

        fun isValidHttpUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.contains("[IP_SERVER]", ignoreCase = true)) {
                return false
            }
            val uri = Uri.parse(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host ?: return false
            return host.isNotBlank() && !host.contains(" ")
        }

        fun normalizeBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        }

        fun isSameOriginAsServer(targetUrl: String?, serverBaseUrl: String): Boolean {
            if (targetUrl.isNullOrBlank() || serverBaseUrl.contains("[IP_SERVER]", ignoreCase = true)) {
                return false
            }
            val target = Uri.parse(targetUrl)
            val server = Uri.parse(serverBaseUrl)
            val targetScheme = target.scheme?.lowercase(Locale.ROOT) ?: return false
            val serverScheme = server.scheme?.lowercase(Locale.ROOT) ?: return false
            val targetHost = target.host?.lowercase(Locale.ROOT) ?: return false
            val serverHost = server.host?.lowercase(Locale.ROOT) ?: return false
            if (targetScheme != serverScheme || targetHost != serverHost) return false

            val targetPort = effectivePort(target)
            val serverPort = effectivePort(server)
            return targetPort == serverPort
        }

        private fun effectivePort(uri: Uri): Int {
            if (uri.port != -1) return uri.port
            return when (uri.scheme?.lowercase(Locale.ROOT)) {
                "https" -> 443
                "http" -> 80
                else -> -1
            }
        }
    }
}
