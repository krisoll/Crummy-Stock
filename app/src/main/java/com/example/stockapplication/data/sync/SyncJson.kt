package com.example.stockapplication.data.sync

import com.example.stockapplication.data.JsonParser

/**
 * The small dynamic-JSON layer the sync engine is written against.
 *
 * The engine is a line-for-line port of the desktop block that the fixtures in
 * `sync-vectors JSON files` grade (docs/SYNC.md). That block is JavaScript, where a record is a plain
 * object and a missing field is `undefined`; trying to project it onto typed Kotlin entities would
 * either lose unknown fields from a newer hub or make every merge function a special case. Using
 * maps keeps one shape on both sides of the wire and lets a field this build does not understand
 * survive a round trip untouched.
 *
 * Values are the ones [JsonParser] produces (`String`, `Boolean`, `JsonNumber`, `List`, `Map`,
 * null), plus the [Long]/[Int]/[Boolean] this app writes itself. Nothing here depends on
 * `org.json`, which is stubbed out in JVM unit tests.
 */
typealias SyncObject = MutableMap<String, Any?>
typealias SyncArray = MutableList<Any?>

internal fun syncObject(): SyncObject = LinkedHashMap()

internal fun syncArray(): SyncArray = ArrayList()

internal fun syncObjectOf(vararg pairs: Pair<String, Any?>): SyncObject =
    LinkedHashMap<String, Any?>().apply { pairs.forEach { (k, v) -> put(k, v) } }

/** A copy with every map and list mutable, so parsed fixture input can be fed to the engine. */
internal fun syncMutable(value: Any?): Any? = when (value) {
    is Map<*, *> -> LinkedHashMap<String, Any?>().apply {
        value.forEach { (k, v) -> put(k.toString(), syncMutable(v)) }
    }
    is List<*> -> ArrayList<Any?>().apply { value.forEach { add(syncMutable(it)) } }
    else -> value
}

/** Deep copy with the same shape as JavaScript's `JSON.parse(JSON.stringify(v))`. */
internal fun syncClone(value: Any?): Any? = when (value) {
    is Map<*, *> -> syncMutable(value)
    is List<*> -> syncMutable(value)
    else -> value
}

internal fun syncObjectOrNull(value: Any?): SyncObject? = value as? SyncObject

internal fun syncArrayOrNull(value: Any?): SyncArray? = value as? SyncArray

/** Reads an array member without adding an empty key to the state. */
internal fun SyncObject.syncRowsOrEmpty(key: String): SyncArray =
    (this[key] as? List<*>) as? SyncArray ?: syncArray()

/** Reads (and creates) an array member of an object, as the engine's `syncList` does. */
internal fun SyncObject.syncRows(key: String): SyncArray {
    val existing = this[key]
    /* A typealias cannot be used in `is` (the generic argument is erased), but every list this
       layer produces is a mutable ArrayList, so a plain List check is exact in practice. */
    if (existing is List<*>) return existing as SyncArray
    val made = syncArray()
    this[key] = made
    return made
}

internal fun SyncObject.syncRow(key: String): SyncObject? = this[key] as? SyncObject

/**
 * JavaScript `String(v)` for the values that reach the engine.
 *
 * `JsonNumber` keeps its source lexeme, which is what stops a 13-digit timestamp from losing its
 * last digit on the way through a `Double`.
 */
internal fun Any?.syncStr(): String = when (this) {
    null -> ""
    is String -> this
    is JsonParser.JsonNumber -> raw
    is JsonParser.JsonNull -> ""
    is Boolean -> if (this) "true" else "false"
    else -> toString()
}

/** JavaScript `Number(v)`, returned as a `Long` because every value the engine compares is whole. */
internal fun Any?.syncNum(): Long = when (this) {
    null -> 0L
    is Long -> this
    is Int -> toLong()
    is Short -> toLong()
    is Byte -> toLong()
    is Double -> if (isFinite()) toLong() else 0L
    is Float -> if (isFinite()) toLong() else 0L
    is JsonParser.JsonNumber -> toLongOrNull() ?: 0L
    is Boolean -> if (this) 1L else 0L
    is String -> trim().let { if (it.isEmpty()) 0L else it.toLongOrNull() ?: 0L }
    else -> 0L
}

/** JavaScript truthiness of the numeric flags (`dirty`, `resolved`, `deleted`). */
internal fun Any?.syncTruthy(): Boolean = when (this) {
    null -> false
    is Boolean -> this
    is String -> isNotEmpty()
    is JsonParser.JsonNull -> false
    else -> syncNum() != 0L
}

/** The value a proper index needs; JavaScript's `Math.round` is irrelevant to whole numbers. */
internal fun Any?.syncIntOr(default: Long): Long = if (this == null || this is JsonParser.JsonNull) default else syncNum()

/** Canonical text: object keys sorted, arrays left in order (docs/SYNC.md §6.12). */
internal fun syncStableStringify(value: Any?): String {
    val out = StringBuilder()
    syncWriteStable(out, value)
    return out.toString()
}

private fun syncWriteStable(out: StringBuilder, value: Any?) {
    when (value) {
        null, is JsonParser.JsonNull -> out.append("null")
        is String -> syncWriteJsonString(out, value)
        is Boolean -> out.append(if (value) "true" else "false")
        is JsonParser.JsonNumber -> out.append(syncNumberText(value))
        is Int, is Long, is Short, is Byte -> out.append(value.toString())
        is Double -> out.append(syncNumberText(value))
        is Float -> out.append(syncNumberText(value.toDouble()))
        is Map<*, *> -> {
            out.append('{')
            var first = true
            value.keys.map { it.toString() }.sorted().forEach { key ->
                if (!first) out.append(',')
                first = false
                syncWriteJsonString(out, key)
                out.append(':')
                syncWriteStable(out, value[key])
            }
            out.append('}')
        }
        is List<*> -> {
            out.append('[')
            value.forEachIndexed { index, item ->
                if (index > 0) out.append(',')
                syncWriteStable(out, item)
            }
            out.append(']')
        }
        else -> syncWriteJsonString(out, value.toString())
    }
}

private fun syncNumberText(number: JsonParser.JsonNumber): String =
    number.toLongOrNull()?.toString() ?: number.toString()

private fun syncNumberText(number: Double): String {
    if (!number.isFinite()) return "null"
    return if (number == kotlin.math.floor(number) && kotlin.math.abs(number) < 1e15) {
        number.toLong().toString()
    } else {
        number.toString()
    }
}

private fun syncWriteJsonString(out: StringBuilder, value: String) {
    out.append('"')
    for (char in value) {
        when (char) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            else -> if (char < ' ') {
                out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
            } else {
                out.append(char)
            }
        }
    }
    out.append('"')
}

/** Parses a fixture or a hub file into the mutable shape the engine expects. */
internal fun syncParseJson(text: String): Any? = syncMutable(JsonParser.parse(text))

/**
 * `JSON.stringify(value, null, 2)`: keys in insertion order, two-space indentation.
 *
 * The hub files are read by people when a sync goes wrong, so they are written pretty like the
 * desktop app writes them. Key order is insertion order, not sorted — that is what makes a rev
 * read top-to-bottom (format, seq, then the payload) and matches the other app byte for byte.
 */
internal fun syncPrettyJson(value: Any?): String {
    val out = StringBuilder()
    syncWritePretty(out, value, 0)
    return out.toString()
}

private fun syncWritePretty(out: StringBuilder, value: Any?, depth: Int) {
    when (value) {
        null, is JsonParser.JsonNull -> out.append("null")
        is String -> syncWriteJsonString(out, value)
        is Boolean -> out.append(if (value) "true" else "false")
        is JsonParser.JsonNumber -> out.append(syncNumberText(value))
        is Int, is Long, is Short, is Byte -> out.append(value.toString())
        is Double -> out.append(syncNumberText(value))
        is Float -> out.append(syncNumberText(value.toDouble()))
        is Map<*, *> -> {
            if (value.isEmpty()) {
                out.append("{}")
                return
            }
            out.append('{')
            var first = true
            value.forEach { (rawKey, item) ->
                if (!first) out.append(',')
                first = false
                out.append('\n')
                repeat(depth + 1) { out.append("  ") }
                syncWriteJsonString(out, rawKey.toString())
                out.append(": ")
                syncWritePretty(out, item, depth + 1)
            }
            out.append('\n')
            repeat(depth) { out.append("  ") }
            out.append('}')
        }
        is List<*> -> {
            if (value.isEmpty()) {
                out.append("[]")
                return
            }
            out.append('[')
            value.forEachIndexed { index, item ->
                if (index > 0) out.append(',')
                out.append('\n')
                repeat(depth + 1) { out.append("  ") }
                syncWritePretty(out, item, depth + 1)
            }
            out.append('\n')
            repeat(depth) { out.append("  ") }
            out.append(']')
        }
        else -> syncWriteJsonString(out, value.toString())
    }
}
