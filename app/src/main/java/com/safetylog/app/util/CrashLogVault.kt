package com.safetylog.app.util

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.safetylog.app.data.auth.SecureTokenStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*

/**
 * Diagnostic and crash log entry stored in the local encrypted vault
 */
data class CrashVaultEntry(
    val timestamp: Long,
    val dateFormatted: String,
    val threadName: String,
    val exceptionType: String,
    val message: String,
    val encryptedStackTrace: String,
    val deviceModel: String,
    val osVersion: String
)

/**
 * Privacy-First Hybrid Crash Vault:
 * Stores crash and diagnostic traces encrypted in the local Android Keystore vault.
 * Provides export capability for field compliance audits and an opt-in toggle for cloud telemetry.
 */
object CrashLogVault {

    private const val PREFS_NAME = "safetylog_crash_vault"
    private const val KEY_CRASH_LOGS_JSON = "encrypted_crash_logs"
    private const val KEY_CLOUD_TELEMETRY_OPT_IN = "opt_in_cloud_telemetry"
    private const val MAX_LOGS = 50

    private var defaultHandler: Thread.UncaughtExceptionHandler? = null
    @Volatile private var isInstalled = false

    fun install(context: Context, secureStorage: SecureTokenStorage) {
        if (isInstalled) return
        isInstalled = true

        defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                recordCrash(context, secureStorage, thread, throwable)
            } catch (_: Exception) {}

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    // Synchronous commit() is required in uncaught exception handler to guarantee disk persistence before process exit
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun recordCrash(
        context: Context,
        secureStorage: SecureTokenStorage,
        thread: Thread,
        throwable: Throwable
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rawTrace = sw.toString()

        val encryptedTrace = secureStorage.encryptString(rawTrace)

        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        // Exception messages and thread names routinely contain emails, URLs with
        // tokens and absolute paths. Encrypt every user-derived field, not just the
        // stack trace, to honour the "encrypted vault" promise.
        val entry = JSONObject().apply {
            put("timestamp", System.currentTimeMillis())
            put("date", dateStr)
            put("thread", secureStorage.encryptString(thread.name) ?: "[unavailable]")
            put("exception", secureStorage.encryptString(throwable.javaClass.simpleName) ?: "[unavailable]")
            put("message", secureStorage.encryptString(throwable.message ?: "No error message provided") ?: "[unavailable]")
            put("encryptedTrace", encryptedTrace ?: "")
            put("device", secureStorage.encryptString("${Build.MANUFACTURER} ${Build.MODEL}") ?: "[unavailable]")
            put("androidVersion", "API ${Build.VERSION.SDK_INT}")
            put("appVersion", "${com.safetylog.app.BuildConfig.VERSION_NAME} (${com.safetylog.app.BuildConfig.VERSION_CODE})")
        }

        val existingStr = prefs.getString(KEY_CRASH_LOGS_JSON, "[]") ?: "[]"
        val array = try { JSONArray(existingStr) } catch (_: Exception) { JSONArray() }

        array.put(entry)

        // Keep at most MAX_LOGS
        val trimmed = JSONArray()
        val startIndex = (array.length() - MAX_LOGS).coerceAtLeast(0)
        for (i in startIndex until array.length()) {
            trimmed.put(array.get(i))
        }

        prefs.edit().putString(KEY_CRASH_LOGS_JSON, trimmed.toString()).commit()
    }

    fun isCloudTelemetryEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_CLOUD_TELEMETRY_OPT_IN, false)
    }

    fun setCloudTelemetryEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_CLOUD_TELEMETRY_OPT_IN, enabled).apply()
    }

    fun getCrashCount(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val str = prefs.getString(KEY_CRASH_LOGS_JSON, "[]") ?: "[]"
        return try { JSONArray(str).length() } catch (_: Exception) { 0 }
    }

    /**
     * Generates a diagnostic report encrypted at rest. Decrypted traces (which can contain
     * emails, URLs and absolute paths) are never written to plaintext cache, and export
     * files are cleaned up by [cleanupDiagnosticExports] (D-18).
     */
    fun exportDiagnosticReport(context: Context, secureStorage: SecureTokenStorage): File {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val str = prefs.getString(KEY_CRASH_LOGS_JSON, "[]") ?: "[]"
        val array = try { JSONArray(str) } catch (_: Exception) { JSONArray() }

        val cacheDir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val reportFile = File(cacheDir, "SafetyLog_Diagnostic_Vault_${System.currentTimeMillis()}.safetylog.enc")

        val sb = StringBuilder()
        sb.append("============================================================\n")
        sb.append("       SAFETYLOG COMPLIANCE & AUDIT VAULT DIAGNOSTICS       \n")
        sb.append("============================================================\n")
        sb.append("Generated: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}\n")
        sb.append("App Version: ${com.safetylog.app.BuildConfig.VERSION_NAME} (Build ${com.safetylog.app.BuildConfig.VERSION_CODE})\n")
        sb.append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("Total Stored Incidents: ${array.length()}\n")
        sb.append("Cloud Telemetry Opt-In: ${if (isCloudTelemetryEnabled(context)) "Enabled" else "Disabled (Privacy-First Local Vault)"}\n\n")

        // Entries written before field-level encryption stored these values as plain
        // text; decryptString() returns null for those, so fall back to the raw value.
        fun readable(value: String): String = secureStorage.decryptString(value) ?: value

        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            sb.append("------------------------------------------------------------\n")
            sb.append("Incident #${i + 1} | ${obj.optString("date")} | Thread: ${readable(obj.optString("thread"))}\n")
            sb.append("Exception: ${readable(obj.optString("exception"))}: ${readable(obj.optString("message"))}\n")
            sb.append("Device: ${readable(obj.optString("device"))}\n")
            val encTrace = obj.optString("encryptedTrace")
            val decrypted = secureStorage.decryptString(encTrace) ?: "[ENCRYPTED DATA CORRUPTED OR KEYS ROTATED]"
            sb.append("Stack Trace:\n$decrypted\n\n")
        }

        // Encrypt before writing: decrypted crash traces may contain PII and secrets.
        val encrypted = secureStorage.encryptData(sb.toString().toByteArray(Charsets.UTF_8))
        FileOutputStream(reportFile).use { fos ->
            fos.write(encrypted.toSerialized().toByteArray(Charsets.UTF_8))
        }

        return reportFile
    }

    /** Remove any previously exported diagnostic files (call on launch and after sharing). */
    fun cleanupDiagnosticExports(context: Context) {
        val dir = File(context.cacheDir, "diagnostics")
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("SafetyLog_Diagnostic_Vault_")) file.delete()
        }
    }

    /**
     * IO-safe suspend variant of [exportDiagnosticReport]: prefs/JSON reads, Keystore
     * decryption of every stored stack trace, and file writing all run on Dispatchers.IO,
     * so it can be awaited safely from coroutines without blocking the caller's thread.
     */
    suspend fun exportDiagnosticReportAsync(context: Context, secureStorage: SecureTokenStorage): File =
        withContext(Dispatchers.IO) {
            exportDiagnosticReport(context, secureStorage)
        }

    suspend fun exportDiagnosticReportIO(context: Context, secureStorage: SecureTokenStorage): File =
        withContext(Dispatchers.IO) {
            exportDiagnosticReport(context, secureStorage)
        }

    fun clearVault(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_CRASH_LOGS_JSON).apply()
    }
}
