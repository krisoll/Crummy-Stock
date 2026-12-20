package com.example.stockapplication

import com.example.stockapplication.data.DayOrders
import com.example.stockapplication.data.OrderWithLines
import com.example.stockapplication.data.PaymentMethod
import com.example.stockapplication.data.Sale
import com.example.stockapplication.data.SaleOrder
import com.example.stockapplication.data.SalesDateRange
import com.example.stockapplication.data.filterOrdersByDay
import com.example.stockapplication.data.salesDateRangeCutoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class SalesFilterTest {
    private fun millis(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        Calendar.getInstance().apply {
            set(year, month, day, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun entry(id: String, soldAt: Long, eventUuid: String = ""): OrderWithLines {
        val order = SaleOrder(
            orderId = id,
            soldAt = soldAt,
            paymentMethod = PaymentMethod.CASH,
            itemsSubtotalCents = 100,
            taxRateBasisPoints = 0,
            taxCents = 0,
            cardFeeRateBasisPoints = 0,
            cardFeeCents = 0,
            totalCents = 100,
            itemCount = 1,
            uuid = "order-$id",
            eventUuid = eventUuid,
        )
        return OrderWithLines(
            order = order,
            lines = listOf(Sale(productId = 1, productName = "Item", barcode = "B1", quantity = 1, unitPriceCents = 100, soldAt = soldAt, orderId = id)),
        )
    }

    @Test
    fun `week window includes today and the previous six days`() {
        val now = millis(2026, Calendar.DECEMBER, 20, 15)
        val cutoff = salesDateRangeCutoff(SalesDateRange.WEEK, now)
        assertEquals(millis(2026, Calendar.DECEMBER, 14, 0), cutoff)
        val days = listOf(
            DayOrders(millis(2026, Calendar.DECEMBER, 20), listOf(entry("today", millis(2026, Calendar.DECEMBER, 20, 10)))),
            DayOrders(millis(2026, Calendar.DECEMBER, 14), listOf(entry("edge", millis(2026, Calendar.DECEMBER, 14, 9)))),
            DayOrders(millis(2026, Calendar.DECEMBER, 13), listOf(entry("old", millis(2026, Calendar.DECEMBER, 13, 9)))),
        )
        val filtered = filterOrdersByDay(days, SalesDateRange.WEEK, now = now)
        assertEquals(listOf("today", "edge"), filtered.flatMap { it.orders }.map { it.order.orderId })
    }

    @Test
    fun `month and three-month presets narrow the list`() {
        val now = millis(2026, Calendar.DECEMBER, 20)
        val days = listOf(
            DayOrders(millis(2026, Calendar.DECEMBER, 20), listOf(entry("now", millis(2026, Calendar.DECEMBER, 20)))),
            DayOrders(millis(2026, Calendar.NOVEMBER, 25), listOf(entry("lastMonth", millis(2026, Calendar.NOVEMBER, 25)))),
            DayOrders(millis(2026, Calendar.OCTOBER, 1), listOf(entry("threeMonths", millis(2026, Calendar.OCTOBER, 1)))),
            DayOrders(millis(2026, Calendar.JANUARY, 1), listOf(entry("old", millis(2026, Calendar.JANUARY, 1)))),
        )
        assertEquals(listOf("now", "lastMonth"), filterOrdersByDay(days, SalesDateRange.MONTH, now = now).flatMap { it.orders }.map { it.order.orderId })
        assertEquals(
            listOf("now", "lastMonth", "threeMonths"),
            filterOrdersByDay(days, SalesDateRange.THREE_MONTHS, now = now).flatMap { it.orders }.map { it.order.orderId },
        )
        assertTrue(filterOrdersByDay(days, SalesDateRange.YEAR, now = now).flatMap { it.orders }.size == 4)
    }

    @Test
    fun `event filter isolates one event and no-event sales`() {
        val now = millis(2026, Calendar.DECEMBER, 20)
        val days = listOf(
            DayOrders(
                millis(2026, Calendar.DECEMBER, 20),
                listOf(
                    entry("fair", now, "event-1"),
                    entry("other", now, "event-2"),
                    entry("plain", now, ""),
                ),
            )
        )
        assertEquals(listOf("fair"), filterOrdersByDay(days, SalesDateRange.ALL, "event-1", now).single().orders.map { it.order.orderId })
        assertEquals(listOf("plain"), filterOrdersByDay(days, SalesDateRange.ALL, "", now).single().orders.map { it.order.orderId })
        assertEquals(3, filterOrdersByDay(days, SalesDateRange.ALL, null, now).single().orders.size)
    }
}
