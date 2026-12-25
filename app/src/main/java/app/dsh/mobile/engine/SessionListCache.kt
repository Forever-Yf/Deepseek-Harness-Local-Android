package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.ZipFile

/**
 * The cold DSH session list reads checkpoints without replaying the log. Transfer only
 * the two list rows. Other projections may include permissions and device-specific state.
 * A checkpoint is optional and never a reason to lose a recoverable conversation.
 */
internal object SessionListCache {
    private const val DIR = "storages/session_projcache/sessions"
    private const val MAX_SOURCE = 2 * 1024 * 1024
    private const val MAX_RECORD = 64 * 1024
    private const val MAX_SNAPSHOT = 8 * 1024 * 1024
    // dsh-storage-json's SAFE_KEY_RE, with room for the .json suffix.
    private val key = Regex("[a-zA-Z0-9_-]{1,250}")
    private val logPath = Regex("""sessions/(?:[^/]+/)?($key)/session\.v4\.jsonl(?:\.zstd)?""")
    private val cachePath = Regex("""$DIR/$key\.json""")

    fun isEntry(name: String): Boolean = cachePath.matches(name)

    fun export(home: File, names: Sequence<Pair<String, File>>): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
        val directory = BackupStorage.root(home).resolve("session_projcache/sessions")
        var budget = MAX_SNAPSHOT
        for ((name, log) in names) {
            val id = logPath.matchEntire(name)?.groupValues?.get(1) ?: continue
            val path = "$DIR/$id.json"
            val bytes = optional {
                val source = directory.resolve("$id.json")
                if (!safeFile(source) || source.lastModified() < log.lastModified()) return@optional null
                val size = source.length()
                if (size !in 1..MAX_SOURCE.toLong()) return@optional null
                Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use {
                    select(readExact(it, size))
                }
            } ?: continue
            if (bytes.size > budget) break
            result[path] = bytes
            budget -= bytes.size
        }
        return result
    }

    /** Only a matching, actually installed log can admit a checkpoint. A repeat import
     * can repair a missing checkpoint, but cannot rename a local conversation. */
    fun restore(
        home: File,
        zip: ZipFile,
        logs: Map<String, File>,
        newlyRestored: Set<String>,
        moves: Map<String, SessionHeaderMove.Move> = emptyMap(),
        rebuild: ((List<File>) -> Int)? = null,
    ): Int {
        var restored = 0
        val missing = mutableListOf<File>()
        val directory = BackupStorage.root(home).resolve("session_projcache/sessions")
        for ((name, log) in logs) {
            val id = logPath.matchEntire(name)?.groupValues?.get(1) ?: continue
            val path = "$DIR/$id.json"
            val target = directory.resolve("$id.json")
            if (optional { log.parentFile?.name == id && safeFile(log) && target.canonicalFile == target } != true) continue
            if (optional { Files.exists(target.toPath(), NOFOLLOW_LINKS) } != false) {
                // Repairing a torn log moves its mtime past an otherwise valid checkpoint.
                // A shorter recovered prefix is deliberately absent from newlyRestored.
                if (name in newlyRestored) optional {
                    refreshMatchingCheckpoint(target, log, zip, path, moves[id])
                }
                continue
            }
            // A moved header is intentionally different. Only the installed log can tell us
            // the current title when a later restore encounters local edits.
            if (name !in newlyRestored && (id in moves || optional { matchesLocalLog(zip, name, log) } != true)) {
                missing += log
                continue
            }
            val entry = zip.getEntry(path)
            val saved = entry != null && entry.size in 1..MAX_RECORD.toLong() && optional {
                val text = zip.getInputStream(entry).use { readExact(it, entry.size) }
                put(home, id, text, moves[id])
            } == true
            if (saved) restored++ else missing += log
        }
        if (missing.isNotEmpty() && rebuild != null) restored += optional { rebuild(missing) } ?: 0
        return restored
    }

    /** Keep existing checkpoint bytes, including any nonportable local rows. Only
     * revalidate the two exported rows for a fully installed, verified log. */
    private fun refreshMatchingCheckpoint(
        target: File, log: File, zip: ZipFile, path: String, move: SessionHeaderMove.Move?,
    ) {
        val modified = log.lastModified()
        if (!safeFile(target) || target.lastModified() >= modified) return
        val size = target.length()
        if (size !in 1..MAX_SOURCE.toLong()) return
        val entry = zip.getEntry(path) ?: return
        if (entry.size !in 1..MAX_RECORD.toLong()) return
        val archived = zip.getInputStream(entry).use { select(readExact(it, entry.size), move) } ?: return
        val local = Files.newInputStream(target.toPath(), NOFOLLOW_LINKS).use { select(readExact(it, size)) } ?: return
        if (local.contentEquals(archived) && safeFile(target) && target.lastModified() < modified) {
            target.setLastModified(maxOf(modified, System.currentTimeMillis()))
        }
    }

    private fun matchesLocalLog(zip: ZipFile, name: String, log: File): Boolean {
        val entry = zip.getEntry(name) ?: return false
        if (entry.size != log.length()) return false
        val a = ByteArray(32 * 1024)
        val b = ByteArray(a.size)
        return DataInputStream(zip.getInputStream(entry)).use { archived ->
            DataInputStream(Files.newInputStream(log.toPath(), NOFOLLOW_LINKS)).use { local ->
                var left = entry.size
                while (left > 0) {
                    val n = minOf(left, a.size.toLong()).toInt()
                    archived.readFully(a, 0, n)
                    local.readFully(b, 0, n)
                    if (!a.contentEquals(b)) return false
                    left -= n
                }
                archived.read() == -1 && local.read() == -1
            }
        }
    }

    fun put(home: File, id: String, text: String, move: SessionHeaderMove.Move? = null): Boolean = optional {
        if (!key.matches(id) || text.length > MAX_RECORD) return@optional false
        val bytes = select(text, move) ?: return@optional false
        val dest = BackupStorage.root(home).resolve("session_projcache/sessions/$id.json")
        if (dest.canonicalFile != dest) return@optional false
        dest.parentFile!!.mkdirs()
        if (dest.canonicalFile != dest) return@optional false
        Files.newOutputStream(dest.toPath(), CREATE_NEW).use { it.write(bytes) }
        true
    } == true

    private fun safeFile(file: File) =
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canonicalFile == file

    private fun readExact(input: InputStream, size: Long): String {
        val bytes = ByteArray(size.toInt())
        DataInputStream(input).readFully(bytes)
        require(input.read() == -1)
        return bytes.toString(Charsets.UTF_8)
    }

    // Reconstruct the data on BOTH sides of the archive. Never copy unknown keys,
    // nested fields, or a future version with different fold semantics.
    private fun select(text: String, move: SessionHeaderMove.Move? = null): ByteArray? {
        val root = JSONObject(text)
        if (root.opt("version") != 7) return null
        val record = root.getJSONObject("record")
        val identity = record.getJSONObject("identity")
        if (identity.opt("formatVersion") != 4) return null
        val seeded = identity.opt("isSeeded") as? Boolean ?: false
        val inherited = if (identity.has("inheritedEventCount")) identity.integer("inheritedEventCount") else 0L
        if (!seeded && inherited != 0L) return null
        val cwd = identity.opt("cwd") as? String
        if (move != null && move.from != cwd) return null
        val safeIdentity = JSONObject()
            .put("formatVersion", 4)
            .put("createdAt", identity.integer("createdAt"))
            .put("cwd", move?.to ?: cwd)
            .put("isSeeded", seeded)
            .put("inheritedEventCount", inherited)
        val rows = record.getJSONObject("rows")
        val title = rows.getJSONObject("title")
        val value = (title.opt("val") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val safeRows = JSONObject().put("title", row(title, value))
        rows.optJSONObject("sessionListMetadata")?.let { meta ->
            val data = meta.getJSONObject("val")
            val prompt = data.opt("lastPromptAt") ?: JSONObject.NULL
            require(prompt === JSONObject.NULL || prompt is Number)
            val safe = JSONObject().put("blank", data.get("blank") as Boolean).put("lastPromptAt", prompt)
            safeRows.put("sessionListMetadata", row(meta, safe))
        }
        val safeRecord = JSONObject().put("identity", safeIdentity).put("rows", safeRows)
        return JSONObject().put("version", 7).put("record", safeRecord)
            .toString().toByteArray().takeIf { it.size <= MAX_RECORD }
    }

    private fun row(source: JSONObject, value: Any): JSONObject {
        require(source.opt("ver") == 1)
        return JSONObject().put("ver", 1).put("seq", source.integer("seq")).put("val", value)
    }

    private fun JSONObject.integer(name: String): Long {
        val value = get(name)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it in 0..9_007_199_254_740_991L) }
    }

    private inline fun <T> optional(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        // Android's JSONTokener recursively parses arbitrarily nested legacy input.
        null
    }
}
