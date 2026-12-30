package com.safetylog.app.domain

import com.safetylog.app.data.dao.EquipmentDao
import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.model.EquipmentItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * Free-tier rule: unlimited inspections, but only 5 NEW asset registrations per calendar
 * month (Pro tiers are unlimited; Ad-Free never unlocks the asset quota).
 */
class EntitlementManagerTest {

    private class InMemoryQuotaStore : FreeQuotaStore {
        var stored = StoredQuota(null, 0)
        override fun read(): StoredQuota = stored
        override fun write(monthKey: String, count: Int) {
            stored = StoredQuota(monthKey, count)
        }
    }

    private class FakeEquipmentDao : EquipmentDao {
        private val items = mutableListOf<EquipmentItem>()
        private var nextId = 1L
        var failNextUpsert = false

        fun items(): List<EquipmentItem> = items
        fun seed(item: EquipmentItem) {
            items.add(item)
            nextId = maxOf(nextId, item.id + 1)
        }

        override fun getEquipmentSummaries(): Flow<List<EquipmentWithLatestInspection>> = flowOf(emptyList())
        override suspend fun upsertEquipment(item: EquipmentItem): Long {
            if (failNextUpsert) {
                failNextUpsert = false
                throw RuntimeException("simulated disk failure")
            }
            val isInsert = item.id == 0L
            val id = if (isInsert) nextId++ else item.id
            items.removeAll { it.id == id }
            items.add(item.copy(id = id))
            // Match Room @Upsert semantics: inserted rowId on insert, -1L on update.
            return if (isInsert) id else -1L
        }
        override suspend fun updateEquipment(item: EquipmentItem) {
            items.removeAll { it.id == item.id }
            items.add(item)
        }
        override suspend fun getEquipmentById(id: Long): EquipmentItem? = items.find { it.id == id }
        override suspend fun getEquipmentByTag(tagId: String): EquipmentItem? =
            items.find { it.tagId.equals(tagId, ignoreCase = true) }
        override suspend fun getAllEquipment(): List<EquipmentItem> = items
        override suspend fun deleteEquipment(item: EquipmentItem) {
            items.removeAll { it.id == item.id }
        }
    }

    private fun asset(tag: String = "FE-1") = EquipmentItem(
        tagId = tag,
        locationDescription = "Hall",
        equipmentType = "10lb ABC Dry Chemical"
    )

    private fun fixedNow(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month, day, hour, 0, 0)
        }.timeInMillis

    @Test
    fun freeUserCanRegisterFiveNewAssetsPerMonthThenBlocked() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        val manager = EntitlementManager(dao, store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        repeat(5) { i ->
            assertNotNull(manager.tryCreateEquipment(asset("FE-$i"), isProUser = false))
        }
        assertEquals(5, manager.countAssetRegistrationsThisMonth())
        assertEquals(5, dao.items().size)
        assertEquals(5, store.stored.count)

        // Sixth new asset this month is blocked and not inserted.
        assertNull(manager.tryCreateEquipment(asset("FE-5"), isProUser = false))
        assertEquals(5, dao.items().size)
        assertFalse(manager.canCreateEquipment(isProUser = false))
        assertEquals(0, manager.getRemainingFreeAssetRegistrations(isProUser = false))
    }

    @Test
    fun freeUserUnderLimitCanCreateAssets() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        store.write("2027-01", 2)
        assertTrue(manager.canCreateEquipment(isProUser = false))
        assertEquals(3, manager.getRemainingFreeAssetRegistrations(isProUser = false))
    }

    @Test
    fun proUserHasUnlimitedAssetRegistrationsAndDoesNotConsumeCounter() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        store.write("2027-01", 5)
        assertTrue(manager.canCreateEquipment(isProUser = true))
        assertEquals(Int.MAX_VALUE, manager.getRemainingFreeAssetRegistrations(isProUser = true))
        assertNotNull(manager.tryCreateEquipment(asset("FE-PRO"), isProUser = true))
        assertEquals(5, store.stored.count)
    }

    @Test
    fun quotaCounterIsMonotonicAcrossDeletesAndRollsOverMonthly() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        var now = fixedNow(2027, Calendar.JANUARY, 15)
        val manager = EntitlementManager(dao, store, { now }, utc)

        repeat(3) { i -> assertNotNull(manager.tryCreateEquipment(asset("FE-$i"), isProUser = false)) }
        assertEquals(3, store.stored.count)
        assertEquals("2027-01", store.stored.monthKey)

        // Deleting the assets must not refund registration slots.
        dao.items().toList().forEach { dao.deleteEquipment(it) }
        assertEquals(0, dao.items().size)
        assertEquals(2, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        assertEquals(3, store.stored.count)

        assertNotNull(manager.tryCreateEquipment(asset("FE-4"), isProUser = false))
        assertNotNull(manager.tryCreateEquipment(asset("FE-5"), isProUser = false))
        assertNull(manager.tryCreateEquipment(asset("FE-6"), isProUser = false))
        assertEquals(5, store.stored.count)

        // Month rollover resets the allowance.
        now = fixedNow(2027, Calendar.FEBRUARY, 1, hour = 0) + 1000L
        assertEquals(5, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        assertNotNull(manager.tryCreateEquipment(asset("FE-7"), isProUser = false))
        assertEquals("2027-02", store.stored.monthKey)
        assertEquals(1, store.stored.count)
    }

    @Test
    fun importedAssetCreationsCountAgainstQuota() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.MARCH, 10) }, utc)

        manager.recordEquipmentCreations(4)
        assertEquals(4, store.stored.count)
        assertEquals(1, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        manager.recordEquipmentCreations(0)
        assertEquals(4, store.stored.count)

        assertNotNull(manager.tryCreateEquipment(asset("FE-1"), isProUser = false))
        assertNull(manager.tryCreateEquipment(asset("FE-2"), isProUser = false))
        assertEquals(5, store.stored.count)
    }

    @Test
    fun duplicateTagIsTreatedAsEditAndNeverConsumesASlot() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        val manager = EntitlementManager(dao, store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        val firstId = manager.tryCreateEquipment(asset("FE-1"), isProUser = false)
        assertNotNull(firstId)
        assertEquals(1, store.stored.count)

        // Same tag raced in as a "new" item: treated as an edit of the existing row.
        val sameTagId = manager.tryCreateEquipment(asset("fe-1").copy(locationDescription = "Updated"), isProUser = false)
        assertEquals(firstId, sameTagId)
        assertEquals("duplicate tag must not consume another monthly slot", 1, store.stored.count)
        assertEquals(1, dao.items().size)
        assertEquals("Updated", dao.items().first().locationDescription)
    }

    @Test
    fun quotaSlotIsPersistedBeforeInsertSoAFailedInsertCannotUnderCount() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        val manager = EntitlementManager(dao, store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        dao.failNextUpsert = true
        var threw = false
        try {
            manager.tryCreateEquipment(asset("FE-1"), isProUser = false)
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue("simulated insert failure should propagate", threw)
        assertEquals("slot must remain consumed (fail-closed)", 1, store.stored.count)
        assertEquals(0, dao.items().size)

        // Still room for 4 more in the month; the failed asset did not silently free its slot.
        assertEquals(4, manager.getRemainingFreeAssetRegistrations(isProUser = false))
    }

    @Test
    fun proImportsDoNotConsumeTheFreeAssetCounter() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        manager.recordEquipmentCreations(20, isProUser = true)
        assertEquals(0, store.stored.count)
        // A non-Pro import still counts.
        manager.recordEquipmentCreations(3, isProUser = false)
        assertEquals(3, store.stored.count)
        assertEquals(2, manager.getRemainingFreeAssetRegistrations(isProUser = false))
    }

    @Test
    fun editByItemIdReturnsRealIdAndNeverConsumesQuotaEvenThoughUpsertReturnsMinusOne() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        val manager = EntitlementManager(dao, store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        val existingId = manager.tryCreateEquipment(asset("FE-1"), isProUser = false)!!
        assertEquals(1, store.stored.count)

        // Edit path: item.id != 0. Room @Upsert would return -1L on update; manager must
        // return the real row id and not consume another slot.
        val edited = asset("FE-1").copy(id = existingId, locationDescription = "Edited")
        val returned = manager.tryCreateEquipment(edited, isProUser = false)
        assertEquals(existingId, returned)
        assertEquals(1, store.stored.count)
        assertEquals("Edited", dao.items().first().locationDescription)
    }

    @Test
    fun reserveEquipmentCreationsIsAtomicFailClosedAndSkipsPro() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        assertTrue(manager.reserveEquipmentCreations(4, isProUser = false))
        assertEquals(4, store.stored.count)
        // A batch that would exceed the remaining allowance is rejected without consuming.
        assertFalse(manager.reserveEquipmentCreations(2, isProUser = false))
        assertEquals(4, store.stored.count)
        assertTrue(manager.reserveEquipmentCreations(1, isProUser = false))
        assertEquals(5, store.stored.count)

        // Pro reservations never consume the free counter; empty reservations are no-ops.
        assertTrue(manager.reserveEquipmentCreations(10, isProUser = true))
        assertEquals(5, store.stored.count)
        assertTrue(manager.reserveEquipmentCreations(0, isProUser = false))
        assertEquals(5, store.stored.count)
    }

    @Test
    fun legacyLowercaseRowIsFoundCaseInsensitivelyAndUpdatedWithoutConsumingASlot() = runBlocking {
        // Mirrors the production Room query (`COLLATE NOCASE`): a legacy lowercase tag row
        // must be treated as an edit of the same asset, not a new registration.
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao().apply {
            seed(
                EquipmentItem(
                    id = 42L,
                    tagId = "fe-1",
                    locationDescription = "Old Row",
                    equipmentType = "10lb ABC Dry Chemical"
                )
            )
        }
        val manager = EntitlementManager(dao, store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        val returnedId = manager.tryCreateEquipment(asset("FE-1").copy(locationDescription = "Updated"), isProUser = false)
        assertEquals(42L, returnedId)
        assertEquals("legacy row edit must not consume a monthly slot", 0, store.stored.count)
        assertEquals(1, dao.items().size)
        assertEquals("Updated", dao.items().first().locationDescription)
    }

    @Test
    fun missingQuotaStoreFailsClosedForFreeUsers() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val dao = FakeEquipmentDao()
        val manager = EntitlementManager(dao, quotaStore = null, nowMillis = { fixedNow(2027, Calendar.JANUARY, 15) }, timeZone = utc)

        assertNull(manager.tryCreateEquipment(asset("FE-1"), isProUser = false))
        assertEquals(0, dao.items().size)
        assertEquals(0, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        // Pro users are unaffected by the missing free-tier quota store.
        assertNotNull(manager.tryCreateEquipment(asset("FE-PRO"), isProUser = true))
        assertEquals(1, dao.items().size)
    }

    @Test
    fun releaseEquipmentCreationsReturnsReservedSlotsClampedAtZero() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val manager = EntitlementManager(FakeEquipmentDao(), store, { fixedNow(2027, Calendar.JANUARY, 15) }, utc)

        assertTrue(manager.reserveEquipmentCreations(4, isProUser = false))
        assertEquals(4, store.stored.count)
        manager.releaseEquipmentCreations(3)
        assertEquals(1, store.stored.count)
        assertEquals(4, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        // Releasing more than recorded clamps at zero and never wraps.
        manager.releaseEquipmentCreations(10)
        assertEquals(0, store.stored.count)
        manager.releaseEquipmentCreations(0)
        assertEquals(0, store.stored.count)
    }

    @Test
    fun clockRollbackCannotResetTheMonthlyCounter() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val dao = FakeEquipmentDao()
        var now = fixedNow(2027, Calendar.FEBRUARY, 10)
        val manager = EntitlementManager(dao, store, { now }, utc)

        repeat(5) { i -> assertNotNull(manager.tryCreateEquipment(asset("FE-$i"), isProUser = false)) }
        assertEquals("2027-02", store.stored.monthKey)

        // Device clock rolled back to January: allowance must stay consumed, stored key kept.
        now = fixedNow(2027, Calendar.JANUARY, 5)
        assertEquals(0, manager.getRemainingFreeAssetRegistrations(isProUser = false))
        assertNull(manager.tryCreateEquipment(asset("FE-BLOCKED"), isProUser = false))
        assertEquals("2027-02", store.stored.monthKey)
        assertEquals(5, store.stored.count)
    }

    @Test
    fun effectiveCountResetsWhenStoredMonthIsStale() {
        val utc = TimeZone.getTimeZone("UTC")
        val janEnd = fixedNow(2027, Calendar.JANUARY, 31, hour = 23)
        val febStart = fixedNow(2027, Calendar.FEBRUARY, 1, hour = 0)
        assertEquals("2027-01", FreeQuotaPolicy.monthKey(janEnd, utc))
        assertEquals("2027-02", FreeQuotaPolicy.monthKey(febStart, utc))
        assertEquals(febStart, FreeQuotaPolicy.startOfMonthMillis(febStart + 1000L, utc))

        assertEquals(5, FreeQuotaPolicy.effectiveCount("2027-01", 5, "2027-01"))
        assertEquals(0, FreeQuotaPolicy.effectiveCount("2027-01", 5, "2027-02"))
        assertEquals(0, FreeQuotaPolicy.effectiveCount(null, 3, "2027-02"))
        // Clock rollback to an earlier month keeps the stored count (no reset).
        assertEquals(5, FreeQuotaPolicy.effectiveCount("2027-02", 5, "2027-01"))
    }
}
