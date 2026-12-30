package com.safetylog.app.domain

import android.content.Context
import android.content.SharedPreferences
import java.util.Calendar
import java.util.TimeZone

/** Persisted monthly counter state for the free-tier new-asset registration quota. */
data class StoredQuota(val monthKey: String?, val count: Int)

/** Persistence seam so quota logic is unit-testable without Android SharedPreferences. */
interface FreeQuotaStore {
    fun read(): StoredQuota
    fun write(monthKey: String, count: Int)
}

/**
 * SharedPreferences-backed store (month key + monotonic monthly count of new asset
 * registrations). Keys are asset-specific so the legacy inspection-quota counter value
 * from older builds is never mistaken for asset registrations.
 */
class PrefsFreeQuotaStore(context: Context) : FreeQuotaStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("safetylog_quota_prefs", Context.MODE_PRIVATE)

    override fun read(): StoredQuota = StoredQuota(
        monthKey = prefs.getString(KEY_MONTH, null),
        count = prefs.getInt(KEY_COUNT, 0)
    )

    override fun write(monthKey: String, count: Int) {
        // Synchronous commit so quota storage failures surface (throw) instead of being
        // silently lost on a later process kill after the DB write already happened.
        val ok = prefs.edit().putString(KEY_MONTH, monthKey).putInt(KEY_COUNT, count).commit()
        if (!ok) throw java.io.IOException("Failed to persist free asset quota counter")
    }

    companion object {
        const val KEY_MONTH = "free_asset_quota_month"
        const val KEY_COUNT = "free_asset_quota_count"
    }
}

/**
 * Pure free-quota math. The free tier allows unlimited inspections but only a limited
 * number of NEW asset registrations per local calendar month. The monthly count is
 * monotonic within a month: deleting equipment cannot refund a registration slot, and
 * package imports count against the same counter. It rolls over on the first instant of a
 * new local calendar month.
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
     * month, otherwise 0 (fresh month rollover). If the device clock is rolled back to an
     * earlier month than the stored key, the stored count is kept (a clock change can never
     * reset the monthly allowance; the stored highest month key is preserved on writes).
     */
    fun effectiveCount(
        storedMonthKey: String?,
        storedCount: Int,
        currentMonthKey: String
    ): Int {
        if (storedMonthKey == null) return 0
        val stored = storedCount.coerceAtLeast(0)
        return when {
            storedMonthKey == currentMonthKey -> stored
            currentMonthKey < storedMonthKey -> stored
            else -> 0
        }
    }
}
