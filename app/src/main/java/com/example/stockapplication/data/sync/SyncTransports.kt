package com.example.stockapplication.data.sync

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One file to write in a commit: text, bytes, or "leave it if it is already there" (blobs). */
internal class SyncFile(
    val path: String,
    val text: String? = null,
    val bytes: ByteArray? = null,
    val keepExisting: Boolean = false,
)

/** Another device moved the hub between our read and our write; pull again and rebase. */
internal class SyncConflictException(message: String) : IOException(message)

/**
 * One open hub: list what exists, fetch a file, and commit a set of files plus the new manifest.
 *
 * Both backends implement this exact shape so the session cannot care where the shop lives. The
 * contract is intentionally small: `commit` must be atomic from a reader's point of view — blobs
 * and revs first, `hub.json` last — and must fail with [SyncConflictException] if the hub moved
 * since [open], so the caller rebases instead of overwriting another device's rev.
 */
internal interface SyncTransport {
    suspend fun open(): SyncSession
}

internal interface SyncSession {
    /** Every file path that exists under the hub, with its size. */
    suspend fun list(): Map<String, Long>

    suspend fun readText(path: String): String?

    suspend fun readBytes(path: String): ByteArray?

    suspend fun commit(files: List<SyncFile>, hubText: String, message: String)

    /** The transport's own name, for the hub's device registry. */
    val platform: String
}

/** Path normalisation shared by both backends (`stock-sync/` + `revs/...`). */
internal object SyncPaths {
    fun prefix(value: String?): String {
        val trimmed = (value ?: "stock-sync").replace(Regex("[\\\\/]+$"), "").replace(Regex("^[\\\\/]+"), "")
        return (if (trimmed.isEmpty()) "stock-sync" else trimmed) + "/"
    }

    fun join(prefix: String, rel: String): String = prefix(prefix) + rel

    fun repoParts(repo: String): Pair<String, String> {
        val cleaned = repo.trim().removeSuffix(".git").removePrefix("https://github.com/")
        val parts = cleaned.split('/').filter { it.isNotBlank() }
        if (parts.size != 2) throw IOException("Enter the repository as owner/name, for example jadok/stock-hub.")
        return parts[0] to parts[1]
    }
}

// ---------------------------------------------------------------------- GitHub

/**
 * A private repository as the hub, spoken through the Git Data API.
 *
 * One sync is one commit: every blob, the rev and (when compacting) the snapshot are added to a
 * tree, the tree becomes a commit whose parent is the commit we opened, and only then does the
 * branch ref move — with `force: false`, which is the compare-and-swap. If another device pushed
 * in the meantime GitHub refuses the ref update and the session rebases. An empty repository is
 * bootstrapped with its first commit and ref from the same file set.
 *
 * Nothing is ever deleted from the repository: old revs are the audit trail, and a snapshot only
 * raises the floor a reader starts from.
 */
internal class GitHubTransport(
    private val context: Context,
    private val config: SyncConfig,
) : SyncTransport {

    override suspend fun open(): SyncSession = withContext(Dispatchers.IO) {
        val (owner, name) = SyncPaths.repoParts(config.repo)
        val branch = config.branch.ifBlank { "main" }
        val encoded = URLEncoder.encode(branch, "UTF-8")
        val head: String
        val treeSha: String
        val ref = runCatching {
            val json = githubObject(config, api(owner, name, "/git/ref/heads/$encoded"))
            val sha = (json.get("object") as? SyncObject)?.get("sha").syncStr().orEmpty()
            sha.ifEmpty { throw IOException("The branch $branch has no commits yet.") }
        }
        if (ref.isSuccess) {
            head = ref.getOrThrow()
            val commit = githubObject(config, api(owner, name, "/git/commits/$head"))
            treeSha = (commit.get("tree") as? SyncObject)?.get("sha").syncStr().orEmpty()
        } else {
            val error = ref.exceptionOrNull()
            if (error is EmptyRepositoryException || (error is HttpStatusException && error.status == 404)) {
                // Empty repository, or a branch that does not exist yet. The first main sync
                // creates the root commit and the branch ref; a sub gets newHub()'s error.
                head = ""
                treeSha = ""
            } else {
                throw error ?: IOException("GitHub refused the request.")
            }
        }
        Session(owner, name, branch, encoded, head, treeSha)
    }

    private fun api(owner: String, name: String, rest: String): String =
        "https://api.github.com/repos/$owner/$name$rest"

    private inner class Session(
        private val owner: String,
        private val name: String,
        private val branch: String,
        private val encodedBranch: String,
        private var head: String,
        private var treeSha: String,
    ) : SyncSession {

        override val platform: String = "android"

        private var cache: Map<String, String>? = null
        private var cacheHead: String = ""

        override suspend fun list(): Map<String, Long> {
            if (head.isEmpty()) return emptyMap()
            cache?.takeIf { cacheHead == head }?.let { return it.keys.associateWith { 0L } }
            val tree = response(api(owner, name, "/git/trees/$encodedBranch?recursive=1"))
            val map = LinkedHashMap<String, String>()
            (tree["tree"] as? SyncArray)?.forEach { entry ->
                val row = entry as? SyncObject ?: return@forEach
                if (row["type"].syncStr() != "blob") return@forEach
                val path = row["path"].syncStr()
                if (path.isNotEmpty()) map[path] = row["sha"].syncStr()
            }
            cache = map
            cacheHead = head
            return map.keys.associateWith { 0L }
        }

        private suspend fun shaOf(path: String): String? {
            if (head.isEmpty()) return null
            list()
            return cache?.get(path)
        }

        override suspend fun readText(path: String): String? {
            val sha = shaOf(path) ?: return null
            return String(response(api(owner, name, "/git/blobs/$sha"), raw = true), Charsets.UTF_8)
        }

        override suspend fun readBytes(path: String): ByteArray? {
            val sha = shaOf(path) ?: return null
            return response(api(owner, name, "/git/blobs/$sha"), raw = true)
        }

        override suspend fun commit(files: List<SyncFile>, hubText: String, message: String) {
            val all = files + SyncFile(SyncPaths.join(config.prefix, "hub.json"), text = hubText)
            val known = if (head.isEmpty()) emptyMap() else list().keys.associateWith { true }
            val wanted = all.filter { file -> !(file.keepExisting && known.containsKey(file.path)) }
            // blobs first: nothing the manifest names may be missing when it lands
            val tree = syncArray()
            wanted.forEach { file ->
                val bytes = file.bytes ?: (file.text ?: "").toByteArray(Charsets.UTF_8)
                val body = syncObjectOf(
                    "content" to Base64.encodeToString(bytes, Base64.NO_WRAP),
                    "encoding" to "base64",
                )
                val blob = response(api(owner, name, "/git/blobs"), method = "POST", body = body)
                tree.add(
                    syncObjectOf(
                        "path" to file.path,
                        "mode" to "100644",
                        "type" to "blob",
                        "sha" to blob["sha"].syncStr(),
                    )
                )
            }
            val treeBody = syncObject()
            if (treeSha.isNotEmpty() && head.isNotEmpty()) treeBody["base_tree"] = treeSha
            treeBody["tree"] = tree
            val newTree = response(api(owner, name, "/git/trees"), method = "POST", body = treeBody)
            val commitBody = syncObjectOf(
                "message" to message,
                "tree" to newTree["sha"].syncStr(),
                "parents" to if (head.isEmpty()) syncArray() else syncArray().apply { add(head) },
            )
            val commit = response(api(owner, name, "/git/commits"), method = "POST", body = commitBody)
            val sha = commit["sha"].syncStr()
            if (head.isEmpty()) {
                response(
                    api(owner, name, "/git/refs"),
                    method = "POST",
                    body = syncObjectOf("ref" to "refs/heads/$branch", "sha" to sha),
                )
            } else {
                response(
                    api(owner, name, "/git/refs/heads/$encodedBranch"),
                    method = "PATCH",
                    body = syncObjectOf("sha" to sha, "force" to false),
                )
            }
            head = sha
            treeSha = newTree["sha"].syncStr()
            cache = null
        }

        private suspend fun response(
            url: String,
            method: String = "GET",
            body: Any? = null,
            raw: Boolean = false,
        ): ByteArray = withContext(Dispatchers.IO) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20_000
                readTimeout = 40_000
                setRequestProperty(
                    "Accept",
                    if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json",
                )
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "CrummyStock-Android")
                if (config.token.isNotBlank()) setRequestProperty("Authorization", "Bearer " + config.token)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            try {
                if (body != null) {
                    connection.outputStream.use { it.write(syncStableStringify(body).toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                when {
                    status in 200..299 -> bytes
                    status == 401 -> throw IOException("The token was rejected. Check it in GitHub and try again.", )
                    status == 403 -> throw IOException("GitHub refused access (403). The token needs Contents read and write on this repository.")
                    status == 404 -> throw HttpStatusException(404, "Repository or file not found (404).")
                    status == 409 || status == 422 -> throw githubPushFailure(status, bytes)
                    else -> throw HttpStatusException(status, "HTTP $status" + errorMessage(bytes))
                }
            } finally {
                connection.disconnect()
            }
        }

        private fun errorMessage(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val text = String(bytes, Charsets.UTF_8)
            val message = runCatching {
                (syncParseJson(text) as? SyncObject)?.get("message").syncStr()
            }.getOrNull()
            return if (message.isNullOrBlank()) "" else " · " + message
        }

        private suspend fun response(url: String, method: String = "GET", body: Any? = null): SyncObject {
            val bytes = response(url, method, body, raw = false)
            if (bytes.isEmpty()) return syncObject()
            return syncParseJson(String(bytes, Charsets.UTF_8)) as? SyncObject ?: syncObject()
        }
    }
}

internal class HttpStatusException(val status: Int, message: String) : IOException(message)

/** The repository exists but has no commits; the first main sync creates the root commit. */
internal class EmptyRepositoryException : IOException(
    "The hub repository is empty. The main inventory should sync first."
)

/**
 * GitHub uses 409/422 for several unrelated failures. A moved ref is retryable; a protected
 * branch, a ruleset, a required review, or a validation error is not, and retrying it just
 * hides the real reason behind "The hub changed while pushing.".
 */
private fun githubPushFailure(status: Int, bytes: ByteArray): IOException {
    val message = runCatching {
        (syncParseJson(String(bytes, Charsets.UTF_8)) as? SyncObject)?.get("message").syncStr()
    }.getOrNull().orEmpty()

    // An empty repository is not a conflict: there is no branch to move yet. The main device
    // bootstraps it; a sub gets a clear "sync the main first" error from newHub().
    if (status == 409 && message.contains("empty", ignoreCase = true)) {
        return EmptyRepositoryException()
    }

    val retryable = status == 409 || (
        status == 422 && (
            message.isBlank() ||
                message.contains("fast forward", ignoreCase = true) ||
                message.contains("reference update", ignoreCase = true) ||
                message.contains("ref update", ignoreCase = true) ||
                message.contains("already exists", ignoreCase = true)
            )
        )

    return if (retryable) {
        SyncConflictException("The hub changed while pushing.")
    } else {
        IOException(
            "GitHub refused the push: ${message.ifBlank { "HTTP $status" }}. " +
                "Use an unprotected private repository and a branch that allows direct pushes."
        )
    }
}

// ---------------------------------------------------------------------- GitHub HTTP

/** One API call. Kept at file level so `open()` can use it before a session exists. */
private suspend fun githubResponse(
    config: SyncConfig,
    url: String,
    method: String = "GET",
    body: Any? = null,
    raw: Boolean = false,
): ByteArray = withContext(Dispatchers.IO) {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 20_000
        readTimeout = 40_000
        setRequestProperty(
            "Accept",
            if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json",
        )
        setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        setRequestProperty("User-Agent", "CrummyStock-Android")
        if (config.token.isNotBlank()) setRequestProperty("Authorization", "Bearer " + config.token)
        if (body != null) {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
    }
    try {
        if (body != null) {
            connection.outputStream.use { it.write(syncStableStringify(body).toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        when {
            status in 200..299 -> bytes
            status == 401 -> throw IOException("The token was rejected. Check it in GitHub and try again.")
            status == 403 -> throw IOException("GitHub refused access (403). The token needs Contents read and write on this repository.")
            status == 404 -> throw HttpStatusException(404, "Repository or file not found (404).")
            status == 409 || status == 422 -> throw githubPushFailure(status, bytes)
            else -> throw HttpStatusException(status, "HTTP $status" + githubErrorMessage(bytes))
        }
    } finally {
        connection.disconnect()
    }
}

private suspend fun githubObject(
    config: SyncConfig,
    url: String,
    method: String = "GET",
    body: Any? = null,
): SyncObject {
    val bytes = githubResponse(config, url, method, body, raw = false)
    if (bytes.isEmpty()) return syncObject()
    return syncParseJson(String(bytes, Charsets.UTF_8)) as? SyncObject ?: syncObject()
}

private fun githubErrorMessage(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val text = String(bytes, Charsets.UTF_8)
    val message = runCatching {
        (syncParseJson(text) as? SyncObject)?.get("message").syncStr()
    }.getOrNull()
    return if (message.isNullOrBlank()) "" else " · " + message
}

// ---------------------------------------------------------------------- folder

/**
 * A folder the user picked through the system file picker (SAF), which works for a mounted share
 * as well as local storage.
 *
 * Writes are ordered exactly like the GitHub backend: blobs, then the rev, then the snapshot, and
 * only then `hub.json` — so a half-finished sync is invisible to every other device. A short-lived
 * `hub.lock` at the folder root stands in for the repository's compare-and-swap; a lock older than
 * [SyncEngine.LOCK_AGE_MS] is ignored, because a phone that died mid-sync must not wedge the hub.
 */
internal class FolderTransport(
    private val context: Context,
    private val config: SyncConfig,
) : SyncTransport {

    override suspend fun open(): SyncSession = withContext(Dispatchers.IO) {
        val uri = config.folderUri
        if (uri.isBlank()) throw IOException("Choose the sync folder first.")
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                Uri.parse(uri),
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val root = DocumentFile.fromTreeUri(context, Uri.parse(uri))
            ?: throw IOException("That folder is no longer available. Choose it again.")
        if (!root.canWrite()) throw IOException("Permission to use that folder was not given.")
        FolderSession(root)
    }

    private inner class FolderSession(private val root: DocumentFile) : SyncSession {

        override val platform: String = "android"

        init {
            ensurePrefix()
        }

        /** The prefix is a convenience, not a requirement; creating it once keeps the root clean. */
        private fun ensurePrefix() {
            val parts = SyncPaths.prefix(config.prefix).split('/').filter { it.isNotEmpty() }
            var dir = root
            parts.forEach { name ->
                val existing = dir.findFile(name)
                dir = if (existing != null && existing.isDirectory) existing
                else dir.createDirectory(name) ?: dir
            }
        }

        override suspend fun list(): Map<String, Long> = withContext(Dispatchers.IO) {
            val out = LinkedHashMap<String, Long>()
            walk(root, "", out)
            out
        }

        private fun walk(dir: DocumentFile, prefix: String, out: MutableMap<String, Long>) {
            dir.listFiles().forEach { file ->
                val path = if (prefix.isEmpty()) file.name.orEmpty() else prefix + "/" + file.name.orEmpty()
                if (file.isDirectory) walk(file, path, out)
                else if (file.isFile) out[path] = file.length()
            }
        }

        private fun fileAt(path: String): DocumentFile? {
            var dir = root
            val parts = path.split('/').filter { it.isNotEmpty() }
            parts.forEachIndexed { index, name ->
                val next = dir.findFile(name) ?: return null
                if (index == parts.lastIndex) return next.takeIf { it.isFile }
                if (!next.isDirectory) return null
                dir = next
            }
            return null
        }

        private fun dirAt(path: String, create: Boolean): DocumentFile? {
            var dir = root
            path.split('/').filter { it.isNotEmpty() }.forEach { name ->
                val next = dir.findFile(name)
                dir = when {
                    next != null && next.isDirectory -> next
                    create -> dir.createDirectory(name) ?: return null
                    else -> return null
                }
            }
            return dir
        }

        override suspend fun readText(path: String): String? = withContext(Dispatchers.IO) {
            val file = fileAt(path) ?: return@withContext null
            context.contentResolver.openInputStream(file.uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
        }

        override suspend fun readBytes(path: String): ByteArray? = withContext(Dispatchers.IO) {
            val file = fileAt(path) ?: return@withContext null
            context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
        }

        override suspend fun commit(files: List<SyncFile>, hubText: String, message: String) {
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val lock = root.findFile(LOCK) ?: root.createFile("application/json", LOCK)
                if (lock != null) {
                    val text = context.contentResolver.openInputStream(lock.uri)?.use {
                        String(it.readBytes(), Charsets.UTF_8)
                    } ?: ""
                    val current = runCatching { syncParseJson(text) as? SyncObject }.getOrNull()
                    if (current != null &&
                        current["deviceId"].syncStr().isNotEmpty() &&
                        current["deviceId"].syncStr() != config.deviceId &&
                        now - current["at"].syncNum() < SyncEngine.LOCK_AGE_MS
                    ) {
                        throw SyncConflictException("The hub changed while pushing.")
                    }
                    write(
                        lock,
                        syncStableStringify(syncObjectOf("deviceId" to config.deviceId, "at" to now))
                            .toByteArray(Charsets.UTF_8),
                    )
                }
                try {
                    files.forEach { file ->
                        if (file.keepExisting && fileAt(file.path) != null) return@forEach
                        val target = createAt(file.path) ?: throw IOException("Could not write ${file.path}.")
                        write(target, file.bytes ?: (file.text ?: "").toByteArray(Charsets.UTF_8))
                    }
                    val hubFile = createAt(SyncPaths.join(config.prefix, "hub.json"))
                        ?: throw IOException("Could not write hub.json.")
                    write(hubFile, hubText.toByteArray(Charsets.UTF_8))
                } finally {
                    val current = root.findFile(LOCK)
                    val text = current?.let {
                        context.contentResolver.openInputStream(it.uri)?.use { s -> String(s.readBytes(), Charsets.UTF_8) }
                    } ?: ""
                    val row = runCatching { syncParseJson(text) as? SyncObject }.getOrNull()
                    if (row == null || row["deviceId"].syncStr() == config.deviceId) current?.delete()
                }
            }
        }

        private fun createAt(path: String): DocumentFile? {
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            val name = parts.last()
            val parent = dirAt(parts.dropLast(1).joinToString("/"), create = true) ?: return null
            return parent.findFile(name) ?: parent.createFile(mimeFor(name), name)
        }

        private fun mimeFor(name: String): String =
            if (name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true)) "image/jpeg"
            else "application/json"

        private fun write(file: DocumentFile, bytes: ByteArray) {
            context.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(bytes) }
                ?: throw IOException("Could not write ${file.name}.")
        }
    }

    private companion object {
        const val LOCK = "hub.lock"
    }
}
