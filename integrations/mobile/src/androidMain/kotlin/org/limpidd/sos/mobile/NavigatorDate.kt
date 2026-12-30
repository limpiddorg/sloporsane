package org.limpidd.sos.mobile

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dayFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

internal actual fun navigatorDate(at: Long): NavigatorDate {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(at).atZone(zone)
    val today = LocalDate.now(zone)
    val day = when (date.toLocalDate()) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> dayFormat.format(date)
    }
    return NavigatorDate(day, timeFormat.format(date))
}
