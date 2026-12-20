package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One expense tied to a trade show/event. Append-only shared record: any device may add one
 * offline, and deletes travel as `eventCost` tombstones.
 */
@Entity(tableName = "event_costs")
data class EventCost(
    @PrimaryKey val uuid: String,
    val eventUuid: String,
    val label: String,
    val amountCents: Long,
    val spentAt: Long,
    val note: String = "",
    val deviceId: String = "",
    val at: Long = 0L,
    val seq: Long = 0L,
    val dirty: Int = 1,
)
