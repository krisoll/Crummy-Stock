package com.example.stockapplication

import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind
import com.example.stockapplication.data.sync.StockLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StockLedgerTest {

    private fun event(
        uuid: String,
        delta: Int,
        at: Long = 0L,
        seq: Long = 0L,
        kind: String = StockEventKind.DELTA,
        baseSeq: Long = 0L,
        baseAt: Long = 0L,
        conflicted: Int = 0,
    ) = StockEvent(
        uuid = uuid,
        productUuid = "prod-1",
        poolId = "pool-1",
        delta = delta,
        kind = kind,
        baseSeq = baseSeq,
        baseAt = baseAt,
        at = at,
        seq = seq,
        conflicted = conflicted,
    )

    @Test
    fun `two offline sales both subtract`() {
        val result = StockLedger.materialize(
            10,
            listOf(
                event("sale-a", -1, at = 1),
                event("sale-b", -1, at = 2),
            ),
        )
        assertEquals(8, result.quantity)
        assertEquals(2, result.applied.size)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test
    fun `a replayed event is applied once`() {
        val sale = event("sale-a", -1, at = 1)
        val result = StockLedger.materialize(10, listOf(sale, sale))
        assertEquals(9, result.quantity)
        assertEquals(1, result.applied.size)
    }

    @Test
    fun `stock may go negative when two devices oversell`() {
        val result = StockLedger.materialize(
            1,
            listOf(event("sale-a", -1, at = 1), event("sale-b", -1, at = 2)),
        )
        assertEquals(-1, result.quantity)
    }

    @Test
    fun `a stocktake with no later change is applied`() {
        val count = event(
            "count-1", delta = 7, at = 10, seq = 5,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val result = StockLedger.materialize(3, listOf(count))
        assertEquals(10, result.quantity)
        assertEquals(1, result.applied.size)
    }

    @Test
    fun `a stocktake is flagged when a pushed change is newer than its base revision`() {
        val count = event(
            "count-1", delta = 7, at = 10, seq = 6,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val laterSale = event("sale-later", -1, at = 11, seq = 5)
        val result = StockLedger.materialize(3, listOf(count, laterSale))
        assertEquals(2, result.quantity)
        assertEquals(1, result.conflicts.size)
        assertEquals("count-1", result.conflicts.single().uuid)
    }

    @Test
    fun `a movement pushed after the stocktake applies on top without flagging it`() {
        val count = event(
            "count-1", delta = 7, at = 10, seq = 5,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val laterSale = event("sale-later", -1, at = 11, seq = 6)
        val result = StockLedger.materialize(3, listOf(count, laterSale))
        assertEquals(9, result.quantity)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test
    fun `a stocktake is flagged when an unpushed change happened after the count began`() {
        val count = event(
            "count-1", delta = 7, at = 10,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val laterLocalSale = event("sale-local", -1, at = 12, seq = 0)
        val result = StockLedger.materialize(3, listOf(count, laterLocalSale))
        assertEquals(2, result.quantity)
        assertEquals("count-1", result.conflicts.single().uuid)
    }

    @Test
    fun `a stocktake does not conflict with itself`() {
        val count = event(
            "count-1", delta = 7, at = 10, seq = 5,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        assertFalse(StockLedger.isStocktakeStale(count, listOf(count)))
    }

    @Test
    fun `an opening or migration baseline is not a later change`() {
        val count = event(
            "count-1", delta = 7, at = 10,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val opening = event("opening-1", delta = 5, at = 11).copy(reason = "opening")
        val migration = event("migration-1", delta = 5, at = 12).copy(reason = "migration")
        assertFalse(StockLedger.isStocktakeStale(count, listOf(count, opening, migration)))
    }

    @Test
    fun `a conflicted event is not treated as a later change`() {
        val count = event(
            "count-1", delta = 7, at = 10, seq = 5,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 9,
        )
        val alreadyConflicted = event("count-0", delta = 99, at = 11, seq = 6, conflicted = 1)
        val result = StockLedger.materialize(3, listOf(count, alreadyConflicted))
        assertEquals(10, result.quantity)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test
    fun `quantity clamps instead of overflowing an Int`() {
        val result = StockLedger.materialize(
            Int.MAX_VALUE,
            listOf(event("restock", 10, at = 1)),
        )
        assertEquals(Int.MAX_VALUE, result.quantity)
    }

    @Test
    fun `events apply in revision order when timestamps disagree`() {
        val count = event(
            "count-1", delta = 7, at = 1, seq = 6,
            kind = StockEventKind.STOCKTAKE, baseSeq = 4, baseAt = 0,
        )
        val laterSale = event("sale-later", -1, at = 0, seq = 5)
        // seq 5 happened before the count's own seq 6 even though its wall clock is older.
        val result = StockLedger.materialize(3, listOf(count, laterSale))
        assertEquals(2, result.quantity)
        assertEquals("count-1", result.conflicts.single().uuid)
    }
}
