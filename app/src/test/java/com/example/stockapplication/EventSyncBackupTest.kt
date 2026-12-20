package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.AppSettings
import com.example.stockapplication.data.Event
import com.example.stockapplication.data.EventCost
import com.example.stockapplication.data.JsonImport
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.sync.SyncBridge
import com.example.stockapplication.data.sync.SyncConfig
import com.example.stockapplication.data.sync.SyncEngine
import com.example.stockapplication.data.sync.syncArray
import com.example.stockapplication.data.sync.syncNum
import com.example.stockapplication.data.sync.syncObjectOf
import com.example.stockapplication.data.sync.syncStr
import com.example.stockapplication.data.toJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EventSyncBackupTest {
    private val config = SyncConfig(
        enabled = true, deviceId = "dev-aaaaaaaaaaaa", locationId = "loc-11111111",
        locationName = "Main", deviceName = "Test",
    )

    @Test
    fun `events and event costs round-trip through state and backup`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, StockDatabase::class.java)
            .allowMainThreadQueries().build()
        val dao = db.stockDao()
        val bridge = SyncBridge(context, dao)
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "events").add(
            syncObjectOf(
                "uuid" to "ev-1", "at" to 10L, "dirty" to 0L, "name" to "Comic Con",
                "startAt" to 100L, "endAt" to 200L, "place" to "Center", "notes" to "",
                "archived" to 0L,
            )
        )
        SyncEngine.list(state, "eventCosts").add(
            syncObjectOf(
                "uuid" to "ec-1", "at" to 10L, "dirty" to 0L, "eventUuid" to "ev-1",
                "label" to "Booth", "amountCents" to 5000L, "spentAt" to 100L,
                "note" to "", "deviceId" to "dev-aaaaaaaaaaaa",
            )
        )
        db.withTransaction { bridge.applyState(state, config, state) }
        val event = dao.snapshotEvents().single()
        val cost = dao.snapshotEventCosts().single()
        assertEquals("Comic Con", event.name)
        assertEquals("Booth", cost.label)

        val local = bridge.localState(config)
        assertEquals(100L, (SyncEngine.list(local, "events").first() as Map<*, *>)["startAt"].syncNum())
        assertEquals("ec-1", (SyncEngine.list(local, "eventCosts").first() as Map<*, *>)["uuid"].syncStr())

        val backup = dao.snapshot(AppSettings(), "test", includePromos = true).toJson()
        val parsed = JsonImport.readBackup(backup)
        assertEquals("Comic Con", parsed.events.single().name)
        assertEquals("Booth", parsed.eventCosts.single().label)

        // A tombstoned/deleted event cost is removed by the next applied state.
        val removed = SyncEngine.emptyState()
        db.withTransaction { bridge.applyState(removed, config, removed) }
        assertTrue(dao.snapshotEvents().isEmpty())
        assertTrue(dao.snapshotEventCosts().isEmpty())
    }

    @Test
    fun `a branch event cost merges once and replays without duplicating`() {
        val rev = syncObjectOf(
            "format" to SyncEngine.FMT_REV, "version" to SyncEngine.VERSION.toLong(),
            "revId" to "r1-dev-sub", "seq" to 1L, "prevSeq" to 0L, "at" to 1L,
            "deviceId" to "dev-bbbbbbbbbbbb", "locationId" to "loc-22222222", "kind" to "sub",
            "appVersion" to "test",
            "ops" to syncArray().apply {
                add(
                    syncObjectOf(
                        "op" to "add", "kind" to "eventCost", "uuid" to "ec-sub", "at" to 1L,
                        "fields" to syncObjectOf(
                            "eventUuid" to "ev-main", "label" to "Booth", "amountCents" to 2500L,
                            "spentAt" to 10L, "note" to "", "deviceId" to "dev-bbbbbbbbbbbb",
                        ),
                    )
                )
            },
        )
        val first = SyncEngine.merge(SyncEngine.MergeInput(revs = listOf(rev)))
        val costs = SyncEngine.list(first.state, "eventCosts")
        assertEquals(1, costs.size)
        assertEquals("Booth", (costs.first() as Map<*, *>)["label"].syncStr())
        val replay = SyncEngine.merge(
            SyncEngine.MergeInput(
                snapshot = first.state.apply { this["seq"] = first.lastAppliedSeq },
                revs = listOf(rev),
            )
        )
        assertEquals(1, SyncEngine.list(replay.state, "eventCosts").size)
    }
}
