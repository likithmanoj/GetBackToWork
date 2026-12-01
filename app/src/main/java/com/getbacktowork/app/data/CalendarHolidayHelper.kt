package com.getbacktowork.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class CalendarHolidayCandidate(
    val date: String,
    val title: String,
    val calendarName: String
)

/**
 * Queries synced Google / system calendars locally via Android's CalendarContract provider
 * (100% offline, zero OAuth/network calls) to suggest upcoming holidays >= tomorrow.
 */
object CalendarHolidayHelper {

    private val HOLIDAY_KEYWORDS = listOf(
        "holiday", "holidays", "public holiday", "bank holiday", "national day",
        "independence", "republic day", "gandhi", "diwali", "deepavali", "holi",
        "dussehra", "vijayadashami", "ganesh", "navratri", "pongal", "onam", "ugadi",
        "eid", "ramadan", "muharram", "christmas", "good friday", "easter",
        "thanksgiving", "new year", "day off", "annual leave", "vacation", "pto"
    )

    fun hasCalendarPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Resolves an upcoming calendar instance into an ISO date string if it belongs to tomorrow or later.
     * All-day Google Calendar instances store midnight UTC, which is earlier than local midnight in
     * UTC- timezones, so all-day events are filtered by their UTC calendar date rather than raw millis.
     */
    fun resolveUpcomingHolidayDateString(
        beginMillis: Long,
        isAllDay: Boolean,
        startMillis: Long,
        todayDateStr: String,
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): String? {
        if (!isAllDay && beginMillis < startMillis) return null
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = if (isAllDay) TimeZone.getTimeZone("UTC") else localTimeZone
        }.format(Date(beginMillis))
        return if (dateStr > todayDateStr) dateStr else null
    }

    /** Identifies official holiday calendars and explicit holiday/leave events without treating routine meetings as holidays. */
    fun isHolidayCalendarOrTitle(
        calendarName: String?,
        ownerAccount: String?,
        title: String?,
        isAllDay: Boolean
    ): Boolean {
        val calLower = calendarName?.lowercase().orEmpty()
        val ownerLower = ownerAccount?.lowercase().orEmpty()
        val titleLower = title?.lowercase()?.trim().orEmpty()
        if (titleLower.isEmpty()) return false

        val isHolidayCalendar = calLower.contains("holiday") ||
            ownerLower.contains("#holiday@group.v.calendar.google.com") ||
            ownerLower.contains("holiday")
        if (isHolidayCalendar) return true

        return isAllDay && HOLIDAY_KEYWORDS.any { titleLower.contains(it) }
    }

    fun fetchUpcomingCalendarHolidays(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        lookaheadDays: Int = 21
    ): List<CalendarHolidayCandidate> {
        if (!hasCalendarPermission(context)) return emptyList()

        val tomorrowCal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, 1)
        }
        val startMillis = tomorrowCal.timeInMillis
        val endCal = (tomorrowCal.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, lookaheadDays.coerceIn(1, 60))
        }
        val endMillis = endCal.timeInMillis
        val localFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val todayDateStr = localFmt.format(Date(nowMillis))

        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        android.content.ContentUris.appendId(uriBuilder, startMillis)
        android.content.ContentUris.appendId(uriBuilder, endMillis)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.OWNER_ACCOUNT
        )

        val seenDates = mutableMapOf<String, CalendarHolidayCandidate>()
        try {
            context.contentResolver.query(
                uriBuilder.build(),
                projection,
                "${CalendarContract.Instances.VISIBLE} = 1",
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val calNameIdx = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
                val ownerIdx = cursor.getColumnIndex(CalendarContract.Instances.OWNER_ACCOUNT)

                while (cursor.moveToNext()) {
                    val title = if (titleIdx >= 0) cursor.getString(titleIdx)?.trim().orEmpty() else ""
                    val begin = if (beginIdx >= 0) cursor.getLong(beginIdx) else 0L
                    val isAllDay = allDayIdx >= 0 && cursor.getInt(allDayIdx) == 1
                    val calName = if (calNameIdx >= 0) cursor.getString(calNameIdx)?.trim().orEmpty() else ""
                    val owner = if (ownerIdx >= 0) cursor.getString(ownerIdx)?.trim().orEmpty() else ""

                    if (!isHolidayCalendarOrTitle(calName, owner, title, isAllDay)) continue
                    val dateStr = resolveUpcomingHolidayDateString(
                        beginMillis = begin,
                        isAllDay = isAllDay,
                        startMillis = startMillis,
                        todayDateStr = todayDateStr
                    ) ?: continue
                    if (!seenDates.containsKey(dateStr)) {
                        seenDates[dateStr] = CalendarHolidayCandidate(
                            date = dateStr,
                            title = title,
                            calendarName = calName.ifEmpty { "Calendar" }
                        )
                    }
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        return seenDates.values.sortedBy { it.date }
    }
}
