package com.example.stockapplication.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.example.stockapplication.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** The outcome of asking GitHub whether a newer release exists. */
internal sealed interface UpdateCheck {
    data class Available(val release: UpdateRelease) : UpdateCheck
    data object UpToDate : UpdateCheck
    data class Failed(val failure: UpdateFailure) : UpdateCheck
}

/** The outcome of fetching and validating the APK for a release. */
internal sealed interface UpdateDownload {
    data class Ready(val apk: File) : UpdateDownload
    data class Failed(val failure: UpdateFailure) : UpdateDownload
}

enum class UpdateFailureKind {
    NETWORK,
    RATE_LIMITED,
    NOT_FOUND,
    HTTP,
    DOWNLOAD,
    CHECKSUM,
    NOT_AN_APK,
    WRONG_PACKAGE,
    OLD_VERSION,
    SIGNING_KEY,
    UNKNOWN,
}

data class UpdateFailure(
    val kind: UpdateFailureKind,
    /** Only set for [UpdateFailureKind.HTTP], so the dialog can show the actual status code. */
    val httpStatus: Int? = null,
)

/** The release notes for a version, used by the post-update changelog. */
internal data class ReleaseInfo(
    val versionName: String,
    val notes: String,
    val htmlUrl: String?,
)

/**
 * Talks to the public GitHub API and downloads a release APK.
 *
 * Deliberately uses `HttpURLConnection` and `org.json`, both already on the platform, rather than
 * adding an HTTP client or a JSON library for two requests a day.
 */
internal class UpdateChecker(private val context: Context) {

    private val packageManager = context.packageManager

    suspend fun checkForUpdate(): UpdateCheck = withContext(Dispatchers.IO) {
        try {
            val connection = apiConnection(latestReleaseUrl())
            try {
                val status = connection.responseCode
                when {
                    status == HttpURLConnection.HTTP_NOT_FOUND ->
                        return@withContext UpdateCheck.Failed(UpdateFailure(UpdateFailureKind.NOT_FOUND))

                    status == HttpURLConnection.HTTP_FORBIDDEN || status == 429 ->
                        return@withContext UpdateCheck.Failed(
                            UpdateFailure(UpdateFailureKind.RATE_LIMITED)
                        )

                    status !in 200..299 ->
                        return@withContext UpdateCheck.Failed(
                            UpdateFailure(UpdateFailureKind.HTTP, httpStatus = status)
                        )
                }

                val body = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                val release = UpdateRelease.fromApiJson(JSONObject(body))
                    ?: return@withContext UpdateCheck.Failed(
                        UpdateFailure(UpdateFailureKind.NOT_FOUND)
                    )

                if (isVersionNewer(release.versionName, BuildConfig.VERSION_NAME)) {
                    UpdateCheck.Available(release)
                } else {
                    UpdateCheck.UpToDate
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            UpdateCheck.Failed(UpdateFailure(UpdateFailureKind.NETWORK))
        } catch (e: Exception) {
            UpdateCheck.Failed(UpdateFailure(UpdateFailureKind.UNKNOWN))
        }
    }

    /**
     * Reads the notes for [versionName] from its GitHub release.
     *
     * Returns null for a version with no matching release tag or when GitHub cannot be reached;
     * the changelog then falls back to a generic "updated to …" message rather than blocking the
     * user or showing an empty dialog forever.
     */
    suspend fun releaseInfoFor(versionName: String): ReleaseInfo? = withContext(Dispatchers.IO) {
        val tag = if (versionName.startsWith("v", ignoreCase = true)) {
            versionName
        } else {
            "v$versionName"
        }
        val url = "https://api.github.com/repos/${BuildConfig.UPDATE_REPOSITORY}/releases/tags/$tag"
        try {
            val connection = apiConnection(url, readTimeoutMillis = 15_000)
            try {
                if (connection.responseCode !in 200..299) return@withContext null
                val body = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                val json = JSONObject(body)
                ReleaseInfo(
                    versionName = json.optString("tag_name").removePrefix("v").removePrefix("V"),
                    notes = json.optString("body").trim(),
                    htmlUrl = json.optString("html_url").trim().ifEmpty { null },
                )
            } finally {
                connection.disconnect()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Downloads [release] into the app's cache and verifies it.
     *
     * Three checks run before the file is offered to the installer:
     *
     *  - the SHA-256 digest GitHub reported for the asset, when present;
     *  - the package name and version code inside the APK, so a mislabelled or stale asset is
     *    rejected before Android has to fail the install;
     *  - the signing certificate, so an APK signed with a different key can never replace this
     *    app even if the repository or an asset were tampered with.
     */
    suspend fun download(
        release: UpdateRelease,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): UpdateDownload = withContext(Dispatchers.IO) {
        if (!release.apkUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.NOT_FOUND))
        }

        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        // A previous attempt's file is never useful: each release has its own name, and the
        // digest/version checks make reusing one pointless.
        directory.listFiles()?.forEach { it.delete() }
        val file = File(directory, safeFileName(release.apkName))

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CrummyStock-Android")
            }

            val status = connection.responseCode
            if (status !in 200..299) {
                return@withContext UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.DOWNLOAD))
            }

            val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.apkSizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReport = 0L

            connection.inputStream.use { input ->
                FileOutputStream(file).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 150) {
                            lastReport = now
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            onProgress(downloaded, total)

            if (release.apkSizeBytes > 0 && downloaded != release.apkSizeBytes) {
                file.delete()
                return@withContext UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.DOWNLOAD))
            }

            if (!digestMatches(release.apkDigest, digest.digest())) {
                file.delete()
                return@withContext UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.CHECKSUM))
            }

            val verificationFailure = verifyApk(file)
            if (verificationFailure != null) {
                file.delete()
                return@withContext UpdateDownload.Failed(verificationFailure)
            }

            UpdateDownload.Ready(file)
        } catch (e: kotlinx.coroutines.CancellationException) {
            file.delete()
            throw e
        } catch (e: IOException) {
            file.delete()
            UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.DOWNLOAD))
        } catch (e: Exception) {
            file.delete()
            UpdateDownload.Failed(UpdateFailure(UpdateFailureKind.UNKNOWN))
        } finally {
            connection?.disconnect()
        }
    }

    private fun latestReleaseUrl(): String =
        "https://api.github.com/repos/${BuildConfig.UPDATE_REPOSITORY}/releases/latest"

    private fun apiConnection(
        url: String,
        readTimeoutMillis: Int = 30_000,
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = readTimeoutMillis
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "CrummyStock-Android")
        }

    /**
     * Checks the metadata inside the downloaded APK against the installed app.
     *
     * Returns null when the APK is installable over this app, or the reason it is not.
     */
    private fun verifyApk(file: File): UpdateFailure? {
        val flags = signatureFlags()
        val archive = packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: return UpdateFailure(UpdateFailureKind.NOT_AN_APK)

        if (archive.packageName != context.packageName) {
            return UpdateFailure(UpdateFailureKind.WRONG_PACKAGE)
        }

        @Suppress("DEPRECATION")
        val archiveCode = archive.versionCode.toLong()
        @Suppress("DEPRECATION")
        val installedCode = packageManager
            .getPackageInfo(context.packageName, 0)
            .versionCode
            .toLong()
        if (archiveCode <= installedCode) {
            return UpdateFailure(UpdateFailureKind.OLD_VERSION)
        }

        val archiveSigners = signerDigests(archive)
        val installedSigners = signerDigests(
            packageManager.getPackageInfo(context.packageName, flags)
        )
        // An empty set means the APK is unsigned or its signatures could not be read. Either
        // way it must not be handed to the installer: a signed release always has a certificate.
        if (archiveSigners.isEmpty() || archiveSigners != installedSigners) {
            return UpdateFailure(UpdateFailureKind.SIGNING_KEY)
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val signingInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            null
        }
        val signatures: List<Signature> = signingInfo
            ?.takeIf { it.isNotEmpty() }
            ?.toList()
            ?: info.signatures?.toList().orEmpty()
        return signatures.map { sha256(it.toByteArray()) }.toSet()
    }

    private fun digestMatches(expected: String?, actual: ByteArray): Boolean {
        if (expected.isNullOrBlank()) return true
        val algorithm = expected.substringBefore(':', "").lowercase()
        if (algorithm != "sha256") return true
        val value = expected.substringAfter(':', "")
        if (value.isEmpty()) return true
        return value.equals(actual.toHex(), ignoreCase = true)
    }

    private fun safeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return when {
            cleaned.isEmpty() -> "CrummyStock-update.apk"
            cleaned.endsWith(".apk", ignoreCase = true) -> cleaned
            else -> "$cleaned.apk"
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val chars = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xFF
            chars[index * 2] = digits[value ushr 4]
            chars[index * 2 + 1] = digits[value and 0x0F]
        }
        return String(chars)
    }
}
