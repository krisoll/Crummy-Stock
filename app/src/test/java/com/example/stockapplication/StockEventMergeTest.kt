package com.example.stockapplication

import com.example.stockapplication.data.sync.SyncEngine
import com.example.stockapplication.data.sync.SyncObject
import com.example.stockapplication.data.sync.syncArray
import com.example.stockapplication.data.sync.syncNum
import com.example.stockapplication.data.sync.syncObjectOf
import com.example.stockapplication.data.sync.syncStr
import org.junit.Assert.assertEquals
import org.junit.Test

class StockEventMergeTest {

    private fun eventRev(seq: Long, eventUuid: String, delta: Long): SyncObject = syncObjectOf(
        "format" to SyncEngine.FMT_REV,
        "version" to SyncEngine.VERSION.toLong(),
        "revId" to "r$seq-dev",
        "seq" to seq,
        "prevSeq" to seq - 1,
        "at" to seq,
        "deviceId" to "dev-alice",
        "locationId" to "loc-alice",
        "kind" to "sub",
        "appVersion" to "test",
        "ops" to syncArray().apply {
            add(
                syncObjectOf(
                    "op" to "add",
                    "kind" to "stockEvent",
                    "uuid" to eventUuid,
                    "at" to seq,
                    "fields" to syncObjectOf(
                        "productUuid" to "prod-1",
                        "poolId" to "pool-main",
                        "delta" to delta,
                        "reason" to "sale",
                        "kind" to "delta",
                        "at" to seq,
                    ),
                )
            )
        },
    )

    private fun context() = syncObjectOf(
        "me" to syncObjectOf(
            "deviceId" to "dev-bob",
            "locationId" to "loc-bob",
            "role" to "sub",
        ),
        "lastAppliedSeq" to 0L,
        "nowMs" to 100L,
        "appVersion" to "test",
    )

    @Test
    fun `stock events merge from a sub and replay once`() {
        val rev1 = eventRev(1, "evt-1", -1)
        val rev2 = eventRev(2, "evt-2", -1)
        val first = SyncEngine.merge(
            SyncEngine.MergeInput(
                revs = listOf(rev1, rev2),
                ctx = context(),
            )
        )
        val events = SyncEngine.list(first.state, "stockEvents")
        assertEquals(2, events.size)
        assertEquals(-1L, (events[0] as SyncObject)["delta"].syncNum())
        assertEquals("pool-main", (events[0] as SyncObject)["poolId"].syncStr())

        val replay = SyncEngine.merge(
            SyncEngine.MergeInput(
                snapshot = first.state.apply { this["seq"] = first.lastAppliedSeq },
                revs = listOf(rev1, rev2),
                ctx = context(),
            )
        )
        assertEquals(2, SyncEngine.list(replay.state, "stockEvents").size)
    }

    @Test
    fun `the same event from two revisions is stored once`() {
        val out = SyncEngine.merge(
            SyncEngine.MergeInput(
                revs = listOf(eventRev(1, "evt-same", -1), eventRev(2, "evt-same", -1)),
                ctx = context(),
            )
        )
        assertEquals(1, SyncEngine.list(out.state, "stockEvents").size)
    }
}
