package com.safetylog.app.data.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.safetylog.app.MainActivity
import com.safetylog.app.R
import com.safetylog.app.data.model.EquipmentItem
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class InspectionReminderManager(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "safety_inspection_reminders"
        const val CHANNEL_NAME = "Inspection Due Date Reminders"
        const val CHANNEL_DESC = "Compliance alarms and scheduled inspection reminders for fire safety equipment"

        const val ACTION_INSPECTION_REMINDER = "com.safetylog.app.ACTION_INSPECTION_REMINDER"
        const val EXTRA_EQUIPMENT_ID = "extra_equipment_id"
        const val EXTRA_TAG_ID = "extra_tag_id"
        const val EXTRA_EQUIPMENT_TYPE = "extra_equipment_type"
        const val EXTRA_LOCATION = "extra_location"
        const val EXTRA_DUE_DATE = "extra_due_date"
        const val EXTRA_DUE_TIME = "extra_due_time"
        const val EXTRA_DUE_TIMESTAMP = "extra_due_timestamp"
        const val EXTRA_FROM_NOTIFICATION = "com.safetylog.app.extra.FROM_NOTIFICATION"
        const val EXTRA_NOTIFICATION_TOKEN = "com.safetylog.app.extra.NOTIFICATION_TOKEN"

        /**
         * True when [provided] is the per-install secret token created for this app. Only
         * intents carrying it may drive in-app navigation from the exported launcher
         * activity; compared in constant time.
         */
        fun isValidNotificationToken(provided: String?, expected: String): Boolean {
            if (provided.isNullOrEmpty() || expected.isEmpty()) return false
            return java.security.MessageDigest.isEqual(
                provided.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
        }

        internal const val REMINDER_STATE_PREFS = "safetylog_reminder_state"
        internal const val MAX_OVERDUE_FOLLOWUP_DAYS = 30
        internal const val PROMPT_DELAY_MS = 60_000L

        /**
         * Per-install secret token verifying notification intents originated from this app.
         * Synchronized + committed so concurrent callers never generate/persist two different
         * tokens (MainActivity's trust check always sees the persisted value).
         */
        @Synchronized
        fun getOrCreateNotificationToken(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences("safetylog_internal_tokens", Context.MODE_PRIVATE)
            val existing = prefs.getString("notification_secret", null)
            if (!existing.isNullOrEmpty()) return existing
            val bytes = ByteArray(24)
            java.security.SecureRandom().nextBytes(bytes)
            val token = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            prefs.edit().putString("notification_secret", token).commit()
            return prefs.getString("notification_secret", null)?.takeIf { it.isNotEmpty() } ?: token
        }

        /** Notification id posted for an equipment reminder (same base code as its alarm). */
        internal fun notificationId(equipmentId: Long): Int = AlarmCodes.base(equipmentId)

        /** A reminder must only be posted for an existing, enabled, scheduled asset. */
        internal fun shouldDeliverReminder(equipment: EquipmentItem?): Boolean =
            equipment != null && equipment.reminderEnabled && equipment.nextReviewTimestamp > 0L

        /** Local calendar day key used to suppress duplicate same-day reminders. */
        internal fun localDayKey(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
            return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }

        /** Whole local calendar days from [fromMillis] to [toMillis] (DST-safe). */
        internal fun localDaysBetween(fromMillis: Long, toMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): Long {
            fun epochDay(millis: Long): Long {
                val local = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
                val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                    clear()
                    set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
                }
                return utc.timeInMillis / 86_400_000L
            }
            return epochDay(toMillis) - epochDay(fromMillis)
        }

        /**
         * Lead-time trigger computed with local calendar days (not fixed 24h multiples), so
         * a DST change between now and the due date never shifts the reminder time-of-day.
         */
        internal fun leadTriggerMillis(dueAtMillis: Long, leadDays: Int, timeZone: TimeZone = TimeZone.getDefault()): Long {
            val cal = Calendar.getInstance(timeZone).apply {
                timeInMillis = dueAtMillis
                add(Calendar.DAY_OF_YEAR, -leadDays.coerceAtLeast(0))
            }
            return cal.timeInMillis
        }

        /** Next local calendar day at the same wall-clock time as [referenceMillis]. */
        internal fun nextLocalDaySameTime(
            referenceMillis: Long,
            nowMillis: Long,
            timeZone: TimeZone = TimeZone.getDefault()
        ): Long {
            val ref = Calendar.getInstance(timeZone).apply { timeInMillis = referenceMillis }
            return Calendar.getInstance(timeZone).apply {
                timeInMillis = nowMillis
                set(Calendar.HOUR_OF_DAY, ref.get(Calendar.HOUR_OF_DAY))
                set(Calendar.MINUTE, ref.get(Calendar.MINUTE))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
        }

        /**
         * Trigger time for the next reminder alarm, or null when none should be scheduled.
         *
         * - Future due date: fires at the lead-time trigger; if lead time already passed,
         *   fires promptly unless this cycle already notified today, in which case the next
         *   daily lead reminder is scheduled.
         * - Overdue: follows up daily (same local time-of-day) while overdue, capped at
         *   [MAX_OVERDUE_FOLLOWUP_DAYS] days past due, and never re-posts twice on the same day.
         */
        internal fun nextTriggerMillis(
            dueAtMillis: Long,
            leadDays: Int,
            nowMillis: Long,
            firedCycleMillis: Long?,
            firedDayKey: String?,
            timeZone: TimeZone = TimeZone.getDefault()
        ): Long? {
            if (dueAtMillis <= 0L) return null
            val todayKey = localDayKey(nowMillis, timeZone)
            val firedThisCycleToday = firedCycleMillis == dueAtMillis && firedDayKey == todayKey
            val leadTrigger = leadTriggerMillis(dueAtMillis, leadDays, timeZone)
            if (dueAtMillis > nowMillis) {
                if (leadTrigger > nowMillis) return leadTrigger
                return if (firedThisCycleToday) {
                    nextLocalDaySameTime(leadTrigger, nowMillis, timeZone)
                } else {
                    nowMillis + PROMPT_DELAY_MS
                }
            }
            val overdueDays = localDaysBetween(dueAtMillis, nowMillis, timeZone)
            if (overdueDays > MAX_OVERDUE_FOLLOWUP_DAYS) return null
            return if (firedThisCycleToday) {
                nextLocalDaySameTime(leadTrigger, nowMillis, timeZone)
            } else {
                nowMillis + PROMPT_DELAY_MS
            }
        }

        // Dedicated high values so the test alert cannot collide with an equipment alarm
        // or with the dashboard's content PendingIntent (request code 0).
        const val TEST_NOTIFICATION_ID = Int.MAX_VALUE - 1
        private const val TEST_NOTIFICATION_REQUEST_CODE = -1

        /** True when the system allows exact alarms (always true before API 31). */
        fun hasExactAlarmPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            return alarmManager.canScheduleExactAlarms()
        }

        fun initNotificationChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = CHANNEL_DESC
                enableLights(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 350, 150, 350)
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.createNotificationChannel(channel)
        }

        fun getCalendarRRule(frequency: String): String = when (frequency) {
            "Daily" -> "FREQ=DAILY"
            "Weekly" -> "FREQ=WEEKLY"
            "Bi-Weekly" -> "FREQ=WEEKLY;INTERVAL=2"
            "Monthly" -> "FREQ=MONTHLY"
            "Quarterly" -> "FREQ=MONTHLY;INTERVAL=3"
            "Semi-Annually" -> "FREQ=MONTHLY;INTERVAL=6"
            "Annually" -> "FREQ=YEARLY"
            else -> ""
        }
    }

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    private val reminderStatePrefs =
        context.applicationContext.getSharedPreferences(REMINDER_STATE_PREFS, Context.MODE_PRIVATE)

    private fun firedCycleKey(equipmentId: Long) = "fired_cycle_$equipmentId"
    private fun firedDayKey(equipmentId: Long) = "fired_day_$equipmentId"

    /** Persists that a reminder fired for this equipment cycle at [firedAtMillis]. */
    fun markReminderFired(
        equipmentId: Long,
        dueAtMillis: Long,
        firedAtMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ) {
        reminderStatePrefs.edit()
            .putLong(firedCycleKey(equipmentId), dueAtMillis)
            .putString(firedDayKey(equipmentId), localDayKey(firedAtMillis, timeZone))
            .apply()
    }

    /** Clears persisted fired state (call when equipment is edited/its due date changes). */
    fun clearFiredState(equipmentId: Long) {
        reminderStatePrefs.edit()
            .remove(firedCycleKey(equipmentId))
            .remove(firedDayKey(equipmentId))
            .apply()
    }

    private fun firedCycle(equipmentId: Long): Long? =
        if (reminderStatePrefs.contains(firedCycleKey(equipmentId))) {
            reminderStatePrefs.getLong(firedCycleKey(equipmentId), 0L)
        } else null

    private fun firedDay(equipmentId: Long): String? =
        reminderStatePrefs.getString(firedDayKey(equipmentId), null)

    /**
     * Schedules a proactive Android alarm for an equipment item's next scheduled inspection.
     * Idempotent per cycle/day: saving or rescheduling the same asset never re-posts the
     * same reminder, and overdue assets get daily follow-ups instead of one-shot alerts.
     */
    fun scheduleReminder(equipment: EquipmentItem) {
        if (alarmManager == null) return
        if (!equipment.reminderEnabled || equipment.nextReviewTimestamp <= 0L) {
            cancelReminder(equipment.id)
            return
        }

        val now = System.currentTimeMillis()
        val tz = TimeZone.getDefault()
        val storedCycle = firedCycle(equipment.id)
        // The due date changed (edit/inspection advance): old fired state no longer applies.
        if (storedCycle != null && storedCycle != equipment.nextReviewTimestamp) {
            clearFiredState(equipment.id)
        }
        val effectiveCycle = if (storedCycle == equipment.nextReviewTimestamp) storedCycle else null
        val triggerAtMillis = nextTriggerMillis(
            dueAtMillis = equipment.nextReviewTimestamp,
            leadDays = equipment.reminderLeadDays,
            nowMillis = now,
            firedCycleMillis = effectiveCycle,
            firedDayKey = firedDay(equipment.id),
            timeZone = tz
        )
        if (triggerAtMillis == null) {
            cancelAlarmOnly(equipment.id)
            return
        }

        val intent = Intent(context, InspectionAlarmReceiver::class.java).apply {
            action = ACTION_INSPECTION_REMINDER
            putExtra(EXTRA_EQUIPMENT_ID, equipment.id)
            putExtra(EXTRA_TAG_ID, equipment.tagId)
            putExtra(EXTRA_EQUIPMENT_TYPE, equipment.equipmentType)
            putExtra(EXTRA_LOCATION, equipment.locationDescription)
            putExtra(EXTRA_DUE_DATE, equipment.assignedReviewDate)
            putExtra(EXTRA_DUE_TIME, equipment.assignedReviewTime)
            putExtra(EXTRA_DUE_TIMESTAMP, equipment.nextReviewTimestamp)
            putExtra(EXTRA_NOTIFICATION_TOKEN, getOrCreateNotificationToken(context))
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            // Use hashCode() instead of toInt(): id values beyond Int range would silently
            // truncate with toInt() and collide with other equipment's PendingIntents.
            AlarmCodes.base(equipment.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        } catch (_: SecurityException) {
            // Graceful fallback if exact alarms permission restricted by OEM
            alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
        }
    }

    /**
     * Cancels any pending alarm and any posted reminder notification for the given equipment
     * ID, and clears its fired state. Without cancelling the notification, a deleted asset's
     * stale reminder stays in the shade after its alarm fires.
     */
    fun cancelReminder(equipmentId: Long) {
        cancelAlarmOnly(equipmentId)
        cancelNotification(equipmentId)
        clearFiredState(equipmentId)
    }

    /** Cancels the posted reminder notification for [equipmentId] (safe if none exists). */
    fun cancelNotification(equipmentId: Long) {
        try {
            NotificationManagerCompat.from(context).cancel(notificationId(equipmentId))
        } catch (_: SecurityException) {
            // Notification permission revoked; nothing to cancel.
        }
    }

    /** Cancels every reminder notification posted by this app (used by Clear Local Data). */
    fun cancelAllNotifications() {
        try {
            NotificationManagerCompat.from(context).cancelAll()
        } catch (_: SecurityException) {
            // Notification permission revoked; nothing to cancel.
        }
    }

    private fun cancelAlarmOnly(equipmentId: Long) {
        if (alarmManager == null) return
        val intent = Intent(context, InspectionAlarmReceiver::class.java).apply {
            action = ACTION_INSPECTION_REMINDER
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            // Must match scheduleReminder()'s request code derivation.
            AlarmCodes.base(equipmentId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    /**
     * Reschedules alarms for all active equipment.
     */
    fun rescheduleAll(equipmentList: List<EquipmentItem>, isActive: () -> Boolean = { true }) {
        equipmentList.forEach { equipment ->
            // D-10: cooperative cancellation so BootReceiver's timeout can actually stop work.
            if (!isActive()) return
            scheduleReminder(equipment)
        }
    }

    /**
     * Builds a native Android Calendar Contract intent to insert an inspection reminder into Google Calendar / Outlook.
     */
    fun createCalendarIntent(equipment: EquipmentItem): Intent {
        val startMillis = if (equipment.nextReviewTimestamp > 0) equipment.nextReviewTimestamp else System.currentTimeMillis()
        val endMillis = startMillis + (30 * 60 * 1000) // 30 minute standard inspection duration
        val rrule = getCalendarRRule(equipment.reviewFrequency)

        return Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
            putExtra(CalendarContract.Events.TITLE, "Safety Inspection: ${equipment.tagId} (${equipment.equipmentType})")
            putExtra(
                CalendarContract.Events.DESCRIPTION,
                "Mandatory safety compliance inspection for ${equipment.tagId} (${equipment.equipmentType}) at ${equipment.locationDescription}.\n" +
                "Protocol: ${equipment.assignedChecklist}\n" +
                "Recurrence: ${equipment.reviewFrequency}\n" +
                "Logged with SafetyLog Fire & Safety Audit."
            )
            putExtra(CalendarContract.Events.EVENT_LOCATION, equipment.locationDescription)
            if (rrule.isNotBlank()) {
                putExtra(CalendarContract.Events.RRULE, rrule)
            }
            putExtra(CalendarContract.Events.AVAILABILITY, CalendarContract.Events.AVAILABILITY_BUSY)
        }
    }

    /** True when notifications are enabled and (API 33+) POST_NOTIFICATIONS is granted. */
    fun areNotificationsAllowed(context: Context): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    /**
     * Sends an immediate test notification to verify channel audio, vibration, and banner formatting.
     * Returns false when notifications are disabled or the POST_NOTIFICATIONS permission is denied.
     */
    fun sendTestNotification(): Boolean {
        initNotificationChannel(context)
        if (!areNotificationsAllowed(context)) return false

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIFICATION_TOKEN, getOrCreateNotificationToken(context))
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            TEST_NOTIFICATION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("SafetyLog: Inspection Reminder Test")
            .setContentText("Notification channel verified active. Scheduled compliance alarms will alert you here.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Notification channel verified active!\n" +
                    "Scheduled NFPA and OSHA recurring compliance alarms will alert you before assets become overdue."
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
