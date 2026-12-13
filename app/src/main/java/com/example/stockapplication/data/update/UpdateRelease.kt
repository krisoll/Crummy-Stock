package com.example.stockapplication.data.update

import org.json.JSONObject

/**
 * A GitHub release, reduced to what the in-app updater needs.
 *
 * [apkDigest] is GitHub's own digest for the uploaded asset (`sha256:...`). It is optional
 * because a release uploaded before GitHub recorded digests may not have one, but when it is
 * present it is what makes a download verifiable before the package installer ever sees it.
 */
data class UpdateRelease(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val apkSizeBytes: Long,
    val apkDigest: String?,
) {
    companion object {
        /**
         * Reads the `/releases/latest` payload.
         *
         * Returns null when the release has no APK. A source-only release is not an update:
         * offering it would send the user to a download that cannot install anything.
         */
        fun fromApiJson(json: JSONObject): UpdateRelease? {
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) return null

            val assets = json.optJSONArray("assets") ?: return null
            val apks = (0 until assets.length())
                .mapNotNull { assets.optJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }

            // Prefer the asset the release workflow names. Falling back to the first APK keeps
            // older releases (where the name was decided by hand) working.
            val apk = apks.firstOrNull {
                it.optString("name").startsWith("CrummyStock-", ignoreCase = true)
            } ?: apks.firstOrNull() ?: return null

            val url = apk.optString("browser_download_url").trim()
            val name = apk.optString("name").trim()
            if (url.isEmpty() || name.isEmpty()) return null

            return UpdateRelease(
                tagName = tag,
                versionName = tag.removePrefix("v").removePrefix("V"),
                title = json.optString("name").trim().ifEmpty { tag },
                notes = json.optString("body").trim(),
                apkUrl = url,
                apkName = name,
                apkSizeBytes = apk.optLong("size", 0L),
                apkDigest = apk.optString("digest").trim().ifEmpty { null },
            )
        }
    }
}

/**
 * Whether [candidate] names a later version than [current].
 *
 * Release tags are expected to look like `v1.2.3`. A tag that cannot be parsed is never treated
 * as newer, so a typo cannot make the app offer a downgrade. Build metadata is ignored, and a
 * pre-release sorts before the stable release with the same numbers.
 */
internal fun isVersionNewer(candidate: String, current: String): Boolean =
    compareVersionNames(candidate, current) > 0

internal fun compareVersionNames(a: String, b: String): Int {
    val left = parseVersion(a) ?: return 0
    val right = parseVersion(b) ?: return 0

    val length = maxOf(left.numbers.size, right.numbers.size)
    for (index in 0 until length) {
        val l = left.numbers.getOrElse(index) { 0 }
        val r = right.numbers.getOrElse(index) { 0 }
        if (l != r) return l.compareTo(r)
    }

    return when {
        left.prerelease == null && right.prerelease == null -> 0
        // A stable release wins over a pre-release of the same numbers.
        left.prerelease == null -> 1
        right.prerelease == null -> -1
        else -> left.prerelease.compareTo(right.prerelease)
    }
}

private data class ParsedVersion(val numbers: List<Int>, val prerelease: String?)

private fun parseVersion(text: String): ParsedVersion? {
    val cleaned = text.trim().removePrefix("v").removePrefix("V")
    if (cleaned.isEmpty()) return null

    val withoutBuild = cleaned.substringBefore('+')
    val core = withoutBuild.substringBefore('-')
    val prerelease = withoutBuild.substringAfter('-', "").ifEmpty { null }

    val numbers = core.split('.').map { part ->
        part.toIntOrNull() ?: return null
    }
    // Four components are tolerated (`1.2.3.4`) because some projects use them; more than that
    // is not a version this app can order, so it is rejected rather than guessed at.
    if (numbers.isEmpty() || numbers.size > 4) return null
    return ParsedVersion(numbers, prerelease)
}
