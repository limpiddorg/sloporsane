package org.limpidd.sos.mobile

import platform.Foundation.*

private fun formatter(pattern: String) = NSDateFormatter().apply {
    locale = NSLocale(localeIdentifier = "en_US_POSIX")
    dateFormat = pattern
}

private val dayFormat = formatter("MMM d, yyyy")
private val timeFormat = formatter("HH:mm")

internal actual fun crewmateDate(at: Long): CrewmateDate {
    val date = NSDate.dateWithTimeIntervalSince1970(at / 1000.0)
    val calendar = NSCalendar.currentCalendar
    val day = when {
        calendar.isDateInToday(date) -> "Today"
        calendar.isDateInYesterday(date) -> "Yesterday"
        else -> dayFormat.stringFromDate(date)
    }
    return CrewmateDate(day, timeFormat.stringFromDate(date))
}
