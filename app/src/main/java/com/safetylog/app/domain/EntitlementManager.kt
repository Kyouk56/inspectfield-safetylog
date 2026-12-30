package com.safetylog.app.domain

import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.model.EquipmentItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.TimeZone

/**
 * Free-tier entitlement rules for SafetyLog:
 *  - Standard Free (and Ad-Free, which only removes banner ads) can run UNLIMITED
 *    inspections on existing assets;
 *  - the free monthly quota is on NEW asset registrations: 5 per local calendar month;
 *  - Pro tiers (Individual Pro / Enterprise) have unlimited asset registrations;
 *  - the monthly asset-registration counter is monotonic within the month (deleting an
 *    asset does not refund a slot) and rolls over on the 1st of the month. The highest
 *    month key seen is kept, so rolling the device clock back cannot reset the quota.
 */
class EntitlementManager(
    private val equipmentDao: EquipmentDao,
    private val quotaStore: FreeQuotaStore? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val timeZone: TimeZone = TimeZone.getDefault()
) {

    /** Free-tier new asset registrations allowed per local calendar month. */
    val FREE_MONTHLY_LIMIT = 5

    private val quotaMutex = Mutex()

    /** Bumped whenever the stored counter changes so dashboard flows emit immediately. */
    private val counterVersion = MutableStateFlow(0L)

    private data class QuotaState(val monthKey: String, val count: Int)

    private fun currentMonthKey(): String =
        FreeQuotaPolicy.monthKey(nowMillis(), timeZone)

    /**
     * Reads the effective usage for the current month. The month key written back is the
     * highest key already stored when the device clock is behind it (so a clock rollback
     * cannot re-open the allowance); otherwise it is the current month.
     */
    private fun readState(persistRollover: Boolean): QuotaState {
        val current = currentMonthKey()
        // Fail closed when no quota store is wired: a missing store must never silently
        // disable the Free monthly allowance.
        val store = quotaStore ?: return QuotaState(current, FREE_MONTHLY_LIMIT)
        val stored = store.read()
        val effective = FreeQuotaPolicy.effectiveCount(stored.monthKey, stored.count, current)
        val writeKey = if (stored.monthKey != null && current < stored.monthKey) stored.monthKey else current
        if (persistRollover && (stored.monthKey != writeKey || stored.count != effective)) {
            store.write(writeKey, effective)
            counterVersion.value = counterVersion.value + 1
        }
        return QuotaState(writeKey, effective)
    }

    suspend fun countAssetRegistrationsThisMonth(): Int = quotaMutex.withLock {
        readState(persistRollover = true).count
    }

    /**
     * Emits the current month's asset-registration count immediately on counter changes,
     * once a minute (month boundary rollover), and whenever the stored counter changes.
     */
    fun countAssetRegistrationsThisMonthFlow(): Flow<Int> {
        val minuteTick: Flow<Unit> = flow {
            while (true) {
                emit(Unit)
                delay(60_000L)
            }
        }
        return combine(counterVersion, minuteTick) { _, _ ->
            val current = FreeQuotaPolicy.monthKey(nowMillis(), timeZone)
            val store = quotaStore ?: return@combine FREE_MONTHLY_LIMIT
            val stored = store.read()
            FreeQuotaPolicy.effectiveCount(stored.monthKey, stored.count, current)
        }.distinctUntilChanged()
    }

    /**
     * Atomically checks the free monthly asset-registration quota and inserts a NEW asset.
     * Only genuinely new assets consume a slot:
     *  - a non-zero item id is an edit and never counts;
     *  - a new item whose tag already exists is treated as an edit of that row (no slot).
     * The slot is persisted BEFORE the DB insert (fail-closed: a crash after the write can
     * at worst consume a slot, never under-count and reopen the allowance). Pro users bypass
     * the quota and do not touch the counter. Inspections are never quota-limited.
     * Returns null when the quota is exhausted.
     */
    suspend fun tryCreateEquipment(item: EquipmentItem, isProUser: Boolean): Long? =
        quotaMutex.withLock {
            // Room @Upsert returns -1L on update, so edits and duplicate-tag races return the
            // real existing row id explicitly (never the raw upsert result).
            if (item.id != 0L) {
                equipmentDao.upsertEquipment(item)
                return@withLock item.id
            }
            val existing = equipmentDao.getEquipmentByTag(item.tagId)
            if (existing != null) {
                // Duplicate-tag race or direct edit: update the existing row, no new slot.
                equipmentDao.upsertEquipment(item.copy(id = existing.id))
                return@withLock existing.id
            }
            if (isProUser) return@withLock equipmentDao.upsertEquipment(item)
            val store = quotaStore ?: return@withLock null
            val state = readState(persistRollover = true)
            if (state.count >= FREE_MONTHLY_LIMIT) return@withLock null
            store.write(state.monthKey, state.count + 1)
            counterVersion.value = counterVersion.value + 1
            // New item (id == 0): Room @Upsert inserts and returns the new rowId.
            equipmentDao.upsertEquipment(item)
        }

    /**
     * Atomically reserves [count] new-asset registration slots for a batch operation such as
     * a package import BEFORE any DB rows are written (fail-closed: a later failure can at
     * worst over-count slots for this month, never under-count them). Returns false when the
     * batch would exceed the Free monthly allowance. Pro batches are always allowed and do
     * not consume the free counter. Throws if the counter cannot be persisted.
     */
    suspend fun reserveEquipmentCreations(count: Int, isProUser: Boolean = false): Boolean {
        if (count <= 0 || isProUser) return true
        return quotaMutex.withLock {
            val store = quotaStore ?: return@withLock false
            val state = readState(persistRollover = true)
            if (state.count + count > FREE_MONTHLY_LIMIT) return@withLock false
            store.write(state.monthKey, state.count + count)
            counterVersion.value = counterVersion.value + 1
            true
        }
    }

    /**
     * Compensating release for a batch reservation whose DB transaction was rolled back
     * (e.g. ImportQuotaRaceException). Decrements the current month's counter, clamped at
     * zero and never crossing month keys. Only call when no rows were actually written.
     */
    suspend fun releaseEquipmentCreations(count: Int) {
        if (count <= 0) return
        quotaMutex.withLock {
            val store = quotaStore ?: return@withLock
            val state = readState(persistRollover = true)
            val updated = (state.count - count).coerceAtLeast(0)
            if (updated != state.count) {
                store.write(state.monthKey, updated)
                counterVersion.value = counterVersion.value + 1
            }
        }
    }

    /** Signals that the persisted quota store changed outside this manager (e.g. cleared). */
    fun notifyQuotaStoreChanged() {
        counterVersion.value = counterVersion.value + 1
    }

    /**
     * Counts NEW asset rows created outside the registration form (e.g. package import)
     * against the free monthly registration counter so import cannot bypass/reset quota.
     * Pro imports do not consume the free counter (prevents a false quota after downgrade).
     */
    suspend fun recordEquipmentCreations(count: Int, isProUser: Boolean = false) {
        if (count <= 0 || isProUser) return
        quotaMutex.withLock {
            val store = quotaStore ?: return@withLock
            val state = readState(persistRollover = true)
            store.write(state.monthKey, state.count + count)
            counterVersion.value = counterVersion.value + 1
        }
    }

    suspend fun canCreateEquipment(isProUser: Boolean): Boolean {
        if (isProUser) return true
        return countAssetRegistrationsThisMonth() < FREE_MONTHLY_LIMIT
    }

    suspend fun getRemainingFreeAssetRegistrations(isProUser: Boolean): Int {
        if (isProUser) return Int.MAX_VALUE
        return (FREE_MONTHLY_LIMIT - countAssetRegistrationsThisMonth()).coerceAtLeast(0)
    }
}
