package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** A trade show, convention or other dated selling event. Synced as Main-owned catalogue. */
@Entity(tableName = "events")
data class Event(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val startAt: Long,
    val endAt: Long,
    val place: String = "",
    val notes: String = "",
    val archived: Boolean = false,
    val uuid: String = "",
    val at: Long = 0L,
    val dirty: Int = 0,
) {
    fun covers(dayStart: Long, dayEnd: Long): Boolean = startAt <= dayEnd && endAt >= dayStart
}
