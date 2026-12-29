package com.safetylog.app.domain

import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.model.InspectionRecord
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.TimeZone

class EntitlementManager(
    private val inspectionDao: InspectionDao,
    private val quotaStore: FreeQuotaStore? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val timeZone: TimeZone = TimeZone.getDefault()
) {

    val FREE_MONTHLY_LIMIT = 5

    private val quotaMutex = Mutex()

    private fun getStartOfMonthTimestamp(): Long =
        FreeQuotaPolicy.startOfMonthMillis(nowMillis(), timeZone)

    private fun currentMonthKey(): String =
        FreeQuotaPolicy.monthKey(nowMillis(), timeZone)

    /**
     * Reads the effective monthly usage and persists the monotonic counter (bootstraps from
     * the live DB count when the stored key is absent or stale; deletion never lowers it).
     */
    private suspend fun effectiveCountLocked(): Int {
        val monthKey = currentMonthKey()
        val dbCount = inspectionDao.countInspectionsSince(getStartOfMonthTimestamp())
        val store = quotaStore ?: return dbCount
        val stored = store.read()
        val effective = FreeQuotaPolicy.effectiveCount(stored.monthKey, stored.count, monthKey, dbCount)
        if (stored.monthKey != monthKey || stored.count != effective) {
            store.write(monthKey, effective)
        }
        return effective
    }

    suspend fun countInspectionsThisMonth(): Int = quotaMutex.withLock { effectiveCountLocked() }

    /**
     * D-11: recompute the month boundary on every emission and once a minute, so a
     * long-lived dashboard does not keep showing last month's quota after rollover.
     */
    fun countInspectionsThisMonthFlow(): Flow<Int> {
        val minuteTick: Flow<Unit> = flow {
            while (true) {
                emit(Unit)
                delay(60_000L)
            }
        }
        return combine(inspectionDao.getAllInspections(), minuteTick) { inspections, _ ->
            val start = getStartOfMonthTimestamp()
            val dbCount = inspections.count { it.timestamp >= start }
            val store = quotaStore ?: return@combine dbCount
            val stored = store.read()
            FreeQuotaPolicy.effectiveCount(
                stored.monthKey,
                stored.count,
                FreeQuotaPolicy.monthKey(nowMillis(), timeZone),
                dbCount
            )
        }
    }

    /**
     * D-11: check-and-insert serialized so concurrent saves cannot both slip past the free
     * quota. The persistent monthly counter also covers rows a cascade delete removed, so
     * deleting equipment cannot reset the allowance. Pro bypass is unchanged.
     * Returns null when the quota is exhausted.
     */
    suspend fun tryCreateInspection(record: InspectionRecord, isProUser: Boolean): Long? =
        quotaMutex.withLock {
            if (isProUser) return@withLock inspectionDao.insertInspection(record)
            val effective = effectiveCountLocked()
            if (effective >= FREE_MONTHLY_LIMIT) return@withLock null
            val id = inspectionDao.insertInspection(record)
            quotaStore?.write(currentMonthKey(), effective + 1)
            id
        }

    /**
     * Counts inspection records created outside [tryCreateInspection] (e.g. package import)
     * against the free monthly counter so importing records cannot bypass or reset quota.
     */
    suspend fun recordInspectionCreations(count: Int) {
        if (count <= 0) return
        quotaMutex.withLock {
            val monthKey = currentMonthKey()
            val effective = effectiveCountLocked()
            quotaStore?.write(monthKey, effective + count)
        }
    }

    suspend fun canCreateInspection(isProUser: Boolean): Boolean {
        if (isProUser) return true
        return countInspectionsThisMonth() < FREE_MONTHLY_LIMIT
    }

    suspend fun getRemainingFreeInspections(isProUser: Boolean): Int {
        if (isProUser) return Int.MAX_VALUE
        return (FREE_MONTHLY_LIMIT - countInspectionsThisMonth()).coerceAtLeast(0)
    }
}
