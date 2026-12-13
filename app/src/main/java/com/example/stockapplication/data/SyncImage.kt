package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The hub's index of one product photo, by content hash (docs/SYNC.md §6.8).
 *
 * The photo itself lives in `files/product_images` under a name derived from [hash]; this table
 * exists because a blob can be on the hub before any product references it, and because the
 * *state* the engine merges carries the index, not the bytes. Because the hash is the content,
 * two products with the same picture share one file and one row, and a retried upload is a no-op.
 *
 * [dirty] means "this device holds the bytes and has not committed them yet". It is cleared only
 * after the blob is in the same commit as the rev that names it (§7.1), so a crash between the two
 * re-uploads rather than leaving a product pointing at a missing photo.
 */
@Entity(tableName = "sync_images")
data class SyncImage(
    @PrimaryKey val hash: String,
    val ext: String = "jpg",
    val bytes: Long = 0L,
    val at: Long = 0L,
    /** The rev that first published this blob; 0 while unpushed. */
    val seq: Long = 0L,
    val dirty: Int = 0,
)
