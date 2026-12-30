package com.safetylog.app.data.reminder

import com.safetylog.app.data.model.EquipmentItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ReminderAndScheduleTest {

    @Test
    fun testCalendarRRuleFrequencies() {
        assertEquals("FREQ=DAILY", InspectionReminderManager.getCalendarRRule("Daily"))
        assertEquals("FREQ=WEEKLY", InspectionReminderManager.getCalendarRRule("Weekly"))
        assertEquals("FREQ=WEEKLY;INTERVAL=2", InspectionReminderManager.getCalendarRRule("Bi-Weekly"))
        assertEquals("FREQ=MONTHLY", InspectionReminderManager.getCalendarRRule("Monthly"))
        assertEquals("FREQ=MONTHLY;INTERVAL=3", InspectionReminderManager.getCalendarRRule("Quarterly"))
        assertEquals("FREQ=MONTHLY;INTERVAL=6", InspectionReminderManager.getCalendarRRule("Semi-Annually"))
        assertEquals("FREQ=YEARLY", InspectionReminderManager.getCalendarRRule("Annually"))
        assertEquals("", InspectionReminderManager.getCalendarRRule("Custom Unknown"))
    }

    @Test
    fun testEquipmentItemReminderDefaults() {
        val item = EquipmentItem(
            tagId = "FE-TEST-001",
            equipmentType = "Fire Extinguisher",
            locationDescription = "Warehouse Sector A"
        )
        assertTrue("Reminders should be enabled by default for new equipment", item.reminderEnabled)
        assertEquals("Default lead time should be 1 day prior", 1, item.reminderLeadDays)
    }

    @Test
    fun testLeadTimeCalculations() {
        val oneDayMillis = 24L * 60L * 60L * 1000L
        val threeDaysMillis = 3L * 24L * 60L * 60L * 1000L

        val targetTimestamp = 1775000000000L

        val item1DayLead = EquipmentItem(
            tagId = "FE-01",
            equipmentType = "Fire Extinguisher",
            locationDescription = "Main Hall",
            reminderEnabled = true,
            reminderLeadDays = 1,
            nextReviewTimestamp = targetTimestamp
        )

        val trigger1Day = item1DayLead.nextReviewTimestamp - (item1DayLead.reminderLeadDays.toLong() * oneDayMillis)
        assertEquals(targetTimestamp - oneDayMillis, trigger1Day)

        val item3DayLead = item1DayLead.copy(reminderLeadDays = 3)
        val trigger3Day = item3DayLead.nextReviewTimestamp - (item3DayLead.reminderLeadDays.toLong() * oneDayMillis)
        assertEquals(targetTimestamp - threeDaysMillis, trigger3Day)

        val itemSameDay = item1DayLead.copy(reminderLeadDays = 0)
        val triggerSameDay = itemSameDay.nextReviewTimestamp - (itemSameDay.reminderLeadDays.toLong() * oneDayMillis)
        assertEquals(targetTimestamp, triggerSameDay)
    }

    @Test
    fun testNotificationTokenValidation() {
        val expected = "per-install-secret-token"
        assertTrue(InspectionReminderManager.isValidNotificationToken(expected, expected))
        assertFalse("another app's forged token is rejected", InspectionReminderManager.isValidNotificationToken("wrong-token", expected))
        assertFalse(InspectionReminderManager.isValidNotificationToken(null, expected))
        assertFalse(InspectionReminderManager.isValidNotificationToken("", expected))
        assertFalse("an unprovisioned expected token never matches", InspectionReminderManager.isValidNotificationToken("", ""))
        assertFalse(InspectionReminderManager.isValidNotificationToken(expected, ""))
    }

    @Test
    fun testReminderChannelAndActionConstants() {
        assertEquals("safety_inspection_reminders", InspectionReminderManager.CHANNEL_ID)
        assertEquals("Inspection Due Date Reminders", InspectionReminderManager.CHANNEL_NAME)
        assertEquals("com.safetylog.app.ACTION_INSPECTION_REMINDER", InspectionReminderManager.ACTION_INSPECTION_REMINDER)
        assertEquals("extra_equipment_id", InspectionReminderManager.EXTRA_EQUIPMENT_ID)
        assertEquals("extra_tag_id", InspectionReminderManager.EXTRA_TAG_ID)
    }

    @Test
    fun leadTriggerIsCalendarDayBasedAndDstSafe() {
        // America/New_York springs forward on 2027-03-14. A 1-day lead must stay at the same
        // local wall-clock time (not shift to 08:00 as fixed 24h millis does across the jump).
        val ny = TimeZone.getTimeZone("America/New_York")
        val due = Calendar.getInstance(ny).apply {
            clear()
            set(2027, Calendar.MARCH, 14, 9, 0, 0)
        }.timeInMillis
        val lead = InspectionReminderManager.leadTriggerMillis(due, 1, ny)
        val leadCal = Calendar.getInstance(ny).apply { timeInMillis = lead }
        assertEquals(13, leadCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(9, leadCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, leadCal.get(Calendar.MINUTE))

        // Sanity: fixed 24h before due would have been 08:00 local across the DST jump.
        val naive = Calendar.getInstance(ny).apply { timeInMillis = due - 24L * 60L * 60L * 1000L }
        assertEquals(8, naive.get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun futureLeadReminderFiresAtLeadTriggerAndDoesNotRepeatSameDay() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = utcMillis(utc, 2027, Calendar.JANUARY, 10, 12)
        val due = utcMillis(utc, 2027, Calendar.JANUARY, 15, 9)

        // Lead trigger is 1 day before due at 09:00 (future) -> scheduled exactly then.
        val first = InspectionReminderManager.nextTriggerMillis(due, 1, now, null, null, utc)
        assertEquals(utcMillis(utc, 2027, Calendar.JANUARY, 14, 9), first)

        // Inside the lead window (lead trigger already passed), not yet fired today -> prompt soon.
        val inWindowNow = utcMillis(utc, 2027, Calendar.JANUARY, 14, 12)
        val prompt = InspectionReminderManager.nextTriggerMillis(due, 1, inWindowNow, null, null, utc)
        assertEquals(inWindowNow + InspectionReminderManager.PROMPT_DELAY_MS, prompt)

        // Same cycle already fired today -> save/reschedule schedules tomorrow, not 60s later.
        val todayKey = InspectionReminderManager.localDayKey(inWindowNow, utc)
        val next = InspectionReminderManager.nextTriggerMillis(due, 1, inWindowNow, due, todayKey, utc)
        assertEquals(utcMillis(utc, 2027, Calendar.JANUARY, 15, 9), next)

        // An edited due date (different cycle) clears the fired-day suppression.
        val newDue = utcMillis(utc, 2027, Calendar.FEBRUARY, 20, 9)
        val newCycle = InspectionReminderManager.nextTriggerMillis(newDue, 1, inWindowNow, due, todayKey, utc)
        assertEquals(utcMillis(utc, 2027, Calendar.FEBRUARY, 19, 9), newCycle)
    }

    @Test
    fun overdueRemindersFollowUpDailyUntilCapped() {
        val utc = TimeZone.getTimeZone("UTC")
        val due = utcMillis(utc, 2027, Calendar.JANUARY, 10, 9)
        val now = utcMillis(utc, 2027, Calendar.JANUARY, 12, 15)

        // Overdue and not yet notified today -> fire promptly.
        val prompt = InspectionReminderManager.nextTriggerMillis(due, 1, now, due, "2027-01-11", utc)
        assertEquals(now + InspectionReminderManager.PROMPT_DELAY_MS, prompt)

        // Overdue and already notified today -> next local day at the due time-of-day.
        val todayKey = InspectionReminderManager.localDayKey(now, utc)
        val followUp = InspectionReminderManager.nextTriggerMillis(due, 1, now, due, todayKey, utc)
        assertEquals(utcMillis(utc, 2027, Calendar.JANUARY, 13, 9), followUp)

        // Past the follow-up cap -> no further reminders.
        val wayOverdue = utcMillis(utc, 2027, Calendar.MARCH, 1, 9)
        assertNull(InspectionReminderManager.nextTriggerMillis(due, 1, wayOverdue, due, "2027-02-28", utc))
        // Disabled/blank due dates never schedule.
        assertNull(InspectionReminderManager.nextTriggerMillis(0L, 1, now, null, null, utc))
    }

    @Test
    fun localDayKeyAndDaysBetweenHandleDstDays() {
        val ny = TimeZone.getTimeZone("America/New_York")
        val before = Calendar.getInstance(ny).apply { clear(); set(2027, Calendar.MARCH, 13, 23, 0, 0) }.timeInMillis
        val after = Calendar.getInstance(ny).apply { clear(); set(2027, Calendar.MARCH, 15, 1, 0, 0) }.timeInMillis
        assertEquals("2027-03-13", InspectionReminderManager.localDayKey(before, ny))
        assertEquals("2027-03-15", InspectionReminderManager.localDayKey(after, ny))
        // Calendar days, not elapsed-hours/24 (the 14th is a 23-hour DST day).
        assertEquals(2L, InspectionReminderManager.localDaysBetween(before, after, ny))
    }

    @Test
    fun staleReminderForMissingOrDisabledEquipmentIsNotDelivered() {
        val enabledScheduled = EquipmentItem(
            id = 5L,
            tagId = "FE-5",
            locationDescription = "Hall",
            equipmentType = "10kg",
            reminderEnabled = true,
            nextReviewTimestamp = 1_700_000_000_000L
        )
        assertTrue(InspectionReminderManager.shouldDeliverReminder(enabledScheduled))
        assertFalse(InspectionReminderManager.shouldDeliverReminder(null))
        assertFalse(InspectionReminderManager.shouldDeliverReminder(enabledScheduled.copy(reminderEnabled = false)))
        assertFalse(InspectionReminderManager.shouldDeliverReminder(enabledScheduled.copy(nextReviewTimestamp = 0L)))
        // Notification id tracks the alarm base code (cancelReminder cancels this id).
        assertEquals(AlarmCodes.base(5L), InspectionReminderManager.notificationId(5L))
    }

    private fun utcMillis(tz: TimeZone, year: Int, month: Int, day: Int, hour: Int): Long =
        Calendar.getInstance(tz).apply {
            clear()
            set(year, month, day, hour, 0, 0)
        }.timeInMillis
}
