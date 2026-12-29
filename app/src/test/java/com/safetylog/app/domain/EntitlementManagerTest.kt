package com.safetylog.app.domain

import com.safetylog.app.data.dao.InspectionDao
import com.safetylog.app.data.model.InspectionRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class EntitlementManagerTest {

    private lateinit var fakeInspectionDao: FakeInspectionDao
    private lateinit var entitlementManager: EntitlementManager

    class FakeInspectionDao : InspectionDao {
        var countToReturn = 0

        override suspend fun insertInspection(record: InspectionRecord): Long {
            countToReturn++
            return 1L
        }
        override suspend fun insertInspectionIfUnderQuota(record: InspectionRecord, startOfMonth: Long, limit: Int): Long? {
            if (countToReturn >= limit) return null
            countToReturn++
            return 1L
        }
        override suspend fun updateInspection(record: InspectionRecord) = Unit
        override suspend fun getInspectionBySyncId(syncId: String): InspectionRecord? = null
        override fun getInspectionsForEquipment(equipmentId: Long): Flow<List<InspectionRecord>> = flowOf(emptyList())
        override suspend fun countInspectionsSince(startOfMonth: Long): Int = countToReturn
        override fun countInspectionsSinceFlow(startOfMonth: Long): Flow<Int> = flowOf(countToReturn)
        override suspend fun getInspectionsInRange(startDate: Long, endDate: Long): List<InspectionRecord> = emptyList()
        override fun getAllInspections(): Flow<List<InspectionRecord>> = flowOf(emptyList())
    }

    @Before
    fun setUp() {
        fakeInspectionDao = FakeInspectionDao()
        entitlementManager = EntitlementManager(fakeInspectionDao)
    }

    @Test
    fun atomicInsertEnforcesFreeQuota() = runBlocking {
        val record = InspectionRecord(
            equipmentId = 1L,
            isPressureOk = true,
            isHoseIntact = true,
            isPinSealed = true,
            isSignagePresent = true,
            isAccessUnobstructed = true,
            overallStatus = "PASSED",
            signaturePath = "/tmp/sig.png"
        )
        fakeInspectionDao.countToReturn = 5
        assertEquals(null, entitlementManager.tryCreateInspection(record, isProUser = false))

        fakeInspectionDao.countToReturn = 4
        assertEquals(1L, entitlementManager.tryCreateInspection(record, isProUser = false))
        assertEquals(5, fakeInspectionDao.countToReturn)

        // Pro users bypass the quota entirely.
        assertEquals(1L, entitlementManager.tryCreateInspection(record, isProUser = true))
    }

    @Test
    fun testFreeUserUnderLimitCanCreateInspection() = runBlocking {
        fakeInspectionDao.countToReturn = 2
        val canCreate = entitlementManager.canCreateInspection(isProUser = false)
        assertTrue(canCreate)

        val remaining = entitlementManager.getRemainingFreeInspections(isProUser = false)
        assertEquals(3, remaining)
    }

    @Test
    fun testFreeUserAtLimitCannotCreateInspection() = runBlocking {
        fakeInspectionDao.countToReturn = 5
        val canCreate = entitlementManager.canCreateInspection(isProUser = false)
        assertFalse(canCreate)

        val remaining = entitlementManager.getRemainingFreeInspections(isProUser = false)
        assertEquals(0, remaining)
    }

    @Test
    fun testFreeUserOverLimitCoercesToZero() = runBlocking {
        fakeInspectionDao.countToReturn = 8
        val canCreate = entitlementManager.canCreateInspection(isProUser = false)
        assertFalse(canCreate)

        val remaining = entitlementManager.getRemainingFreeInspections(isProUser = false)
        assertEquals(0, remaining)
    }

    @Test
    fun testProUserHasUnlimitedInspections() = runBlocking {
        fakeInspectionDao.countToReturn = 100
        val canCreate = entitlementManager.canCreateInspection(isProUser = true)
        assertTrue(canCreate)

        val remaining = entitlementManager.getRemainingFreeInspections(isProUser = true)
        assertEquals(Int.MAX_VALUE, remaining)
    }

    // --- Persistent monotonic free quota counter ---

    private class InMemoryQuotaStore : FreeQuotaStore {
        var stored = StoredQuota(null, 0)
        override fun read(): StoredQuota = stored
        override fun write(monthKey: String, count: Int) {
            stored = StoredQuota(monthKey, count)
        }
    }

    private fun record(syncId: String = "s") = InspectionRecord(
        syncId = syncId,
        equipmentId = 1L,
        isPressureOk = true,
        isHoseIntact = true,
        isPinSealed = true,
        isSignagePresent = true,
        isAccessUnobstructed = true,
        overallStatus = "PASSED",
        signaturePath = "/tmp/sig.png"
    )

    @Test
    fun freeQuotaCounterSurvivesDeletingInspectionsAndRollsOverMonthly() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        var now = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.JANUARY, 15, 12, 0, 0)
        }.timeInMillis
        val dao = FakeInspectionDao()
        val manager = EntitlementManager(dao, store, { now }, utc)

        // Create 3 inspections this month (starts from DB bootstrap 0).
        repeat(3) { assertNotNull(manager.tryCreateInspection(record("sync-$it"), isProUser = false)) }
        assertEquals(3, store.stored.count)
        assertEquals("2027-01", store.stored.monthKey)

        // Equipment delete cascades rows: DB count drops to 0 but the counter must not.
        dao.countToReturn = 0
        val remainingAfterDelete = manager.getRemainingFreeInspections(isProUser = false)
        assertEquals(2, remainingAfterDelete)
        assertEquals(3, store.stored.count)

        // Creating 2 more reaches the cap; the 6th is blocked even though DB has 2.
        assertNotNull(manager.tryCreateInspection(record("sync-4"), isProUser = false))
        assertNotNull(manager.tryCreateInspection(record("sync-5"), isProUser = false))
        assertNull(manager.tryCreateInspection(record("sync-6"), isProUser = false))
        assertEquals(5, store.stored.count)

        // Month rollover resets the allowance (bootstraps from the new month's DB count).
        now = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.FEBRUARY, 1, 0, 0, 1)
        }.timeInMillis
        dao.countToReturn = 0
        assertEquals(5, manager.getRemainingFreeInspections(isProUser = false))
        assertEquals("2027-02", store.stored.monthKey)
        assertEquals(0, store.stored.count)

        // Pro users bypass the quota and do not consume the free counter.
        assertNotNull(manager.tryCreateInspection(record("sync-pro"), isProUser = true))
        assertEquals(0, store.stored.count)
    }

    @Test
    fun importedCreationsAreCountedAgainstFreeQuota() = runBlocking {
        val utc = TimeZone.getTimeZone("UTC")
        val store = InMemoryQuotaStore()
        val now = Calendar.getInstance(utc).apply {
            clear()
            set(2027, Calendar.MARCH, 10, 12, 0, 0)
        }.timeInMillis
        val dao = FakeInspectionDao()
        val manager = EntitlementManager(dao, store, { now }, utc)

        manager.recordInspectionCreations(4)
        assertEquals(4, store.stored.count)
        assertEquals(1, manager.getRemainingFreeInspections(isProUser = false))
        manager.recordInspectionCreations(0)
        assertEquals(4, store.stored.count)
    }

    @Test
    fun effectiveCountUsesCalendarMonthKeysAndDbBootstrap() {
        val utc = TimeZone.getTimeZone("UTC")
        val janEnd = Calendar.getInstance(utc).apply { clear(); set(2027, Calendar.JANUARY, 31, 23, 59, 59) }.timeInMillis
        val febStart = Calendar.getInstance(utc).apply { clear(); set(2027, Calendar.FEBRUARY, 1, 0, 0, 0) }.timeInMillis
        assertEquals("2027-01", FreeQuotaPolicy.monthKey(janEnd, utc))
        assertEquals("2027-02", FreeQuotaPolicy.monthKey(febStart, utc))
        assertEquals(febStart, FreeQuotaPolicy.startOfMonthMillis(janEnd + 1000L, utc))

        // Same month: stored monotonic count wins over a smaller DB count (deletions).
        assertEquals(5, FreeQuotaPolicy.effectiveCount("2027-01", 5, "2027-01", 1))
        // Same month: a larger DB count (rows inserted outside the counter) wins.
        assertEquals(6, FreeQuotaPolicy.effectiveCount("2027-01", 2, "2027-01", 6))
        // Rollover: stored count from another month is ignored; DB count bootstraps fresh.
        assertEquals(0, FreeQuotaPolicy.effectiveCount("2027-01", 5, "2027-02", 0))
        assertEquals(2, FreeQuotaPolicy.effectiveCount(null, 0, "2027-02", 2))
    }
}
