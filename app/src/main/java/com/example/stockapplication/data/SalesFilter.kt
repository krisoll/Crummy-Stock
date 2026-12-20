package com.example.stockapplication.data

import java.util.Calendar

/** Quick date windows offered in Sales history. All windows include today. */
enum class SalesDateRange {
    ALL, WEEK, MONTH, THREE_MONTHS, SIX_MONTHS, YEAR
}

/** Earliest timestamp included by [range], or null for all time. */
fun salesDateRangeCutoff(range: SalesDateRange, now: Long = System.currentTimeMillis()): Long? {
    if (range == SalesDateRange.ALL) return null
    val cal = Calendar.getInstance().apply {
        timeInMillis = now
        when (range) {
            SalesDateRange.ALL -> return null
            SalesDateRange.WEEK -> add(Calendar.DAY_OF_YEAR, -6) // today + previous 6 days
            SalesDateRange.MONTH -> add(Calendar.MONTH, -1)
            SalesDateRange.THREE_MONTHS -> add(Calendar.MONTH, -3)
            SalesDateRange.SIX_MONTHS -> add(Calendar.MONTH, -6)
            SalesDateRange.YEAR -> add(Calendar.YEAR, -1)
        }
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return cal.timeInMillis
}

/**
 * Filters history days by a quick date range and/or an event.
 *
 * [eventUuid] null means any event; empty string means orders with no event; otherwise the exact
 * event uuid. Days with no remaining orders are dropped, so totals follow the visible list.
 */
fun filterOrdersByDay(
    days: List<DayOrders>,
    range: SalesDateRange,
    eventUuid: String? = null,
    now: Long = System.currentTimeMillis(),
): List<DayOrders> {
    val cutoff = salesDateRangeCutoff(range, now)
    return days.mapNotNull { day ->
        val orders = day.orders.filter { item ->
            val order = item.order
            val inRange = cutoff == null || order.soldAt >= cutoff
            val matchesEvent = eventUuid == null || order.eventUuid == eventUuid
            inRange && matchesEvent
        }
        if (orders.isEmpty()) null else day.copy(orders = orders)
    }
}
