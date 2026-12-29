package com.safetylog.app.domain

import android.content.Context
import android.content.SharedPreferences
import java.util.Calendar
import java.util.TimeZone

/** Persisted monthly counter state for the free-tier inspection quota. */
data class StoredQuota(val monthKey: String?, val count: Int)

/** Persistence seam so quota logic is unit-testable without Android SharedPreferences. */
interface FreeQuotaStore {
    fun read(): StoredQuota
    fun write(monthKey: String, count: Int)
}

/** SharedPreferences-backed store (month key + monotonic monthly count). */
class PrefsFreeQuotaStore(context: Context) : FreeQuotaStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("safetylog_quota_prefs", Context.MODE_PRIVATE)

    override fun read(): StoredQuota = StoredQuota(
        monthKey = prefs.getString(KEY_MONTH, null),
        count = prefs.getInt(KEY_COUNT, 0)
    )

    override fun write(monthKey: String, count: Int) {
        prefs.edit().putString(KEY_MONTH, monthKey).putInt(KEY_COUNT, count).apply()
    }

    companion object {
        const val KEY_MONTH = "free_quota_month"
        const val KEY_COUNT = "free_quota_count"
    }
}

/**
 * Pure free-quota math. The monthly count is monotonic within a month: deleting equipment
 * (which cascades inspection rows) or importing records can never lower it, so the free
 * monthly allowance cannot be reset by deleting assets. It rolls over on the first instant
 * of a new local calendar month.
 */
object FreeQuotaPolicy {

    fun monthKey(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
        return String.format(
            java.util.Locale.US,
            "%04d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1
        )
    }

    fun startOfMonthMillis(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = millis
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    /**
     * Effective usage this month: the stored monotonic count when it belongs to the current
     * month (at least the live DB count, which captures records inserted outside the
     * counter), otherwise the DB count for a fresh month (rollover bootstrap).
     */
    fun effectiveCount(
        storedMonthKey: String?,
        storedCount: Int,
        currentMonthKey: String,
        dbCountThisMonth: Int
    ): Int {
        val db = dbCountThisMonth.coerceAtLeast(0)
        return if (storedMonthKey == currentMonthKey) maxOf(storedCount.coerceAtLeast(0), db) else db
    }
}
