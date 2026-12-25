package app.dsh.mobile

import android.content.Context
import android.util.Log
import app.dsh.mobile.engine.EngineConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.File

/** Keep queue metadata separate from received documents. A failed Web delivery
 * must leave its paths available to the next document. */
object Inbox {

    private const val TAG = "Inbox"
    private const val FILE = "pending.json"

    private fun directory(ctx: Context) = File(ctx.noBackupFilesDir, "web-inbox").apply { mkdirs() }

    // Migrate the app's previous queue, but never parse a new shared file as metadata.
    @Synchronized fun pending(ctx: Context): List<String> = entries(ctx).map { it.path }

    @Synchronized internal fun entries(ctx: Context): List<InboxEntry> {
        val f = File(directory(ctx), FILE)
        val legacy = File(EngineConfig.inboxDir(ctx), FILE)
        if (!f.exists() && legacy.isFile) {
            val inbox = legacy.parentFile
            val paths = runCatching {
                val arr = JSONArray(legacy.readText())
                (0 until arr.length()).map { arr.getString(it) }
            }.getOrNull()
            if (!paths.isNullOrEmpty() && paths.all { File(it).parentFile == inbox }) {
                store(ctx, paths.distinct().map { InboxEntry(it) })
                if (f.isFile) legacy.delete()
            }
        }
        if (!f.isFile) return emptyList()
        // Fail closed. An unreadable file might contain bindings to other chats.
        val arr = JSONArray(f.readText())
        var migrated = false
        val rows = (0 until arr.length()).map { index ->
            when (val item = arr.get(index)) {
                is String -> {
                    migrated = true
                    InboxEntry(item)
                }
                is JSONObject -> InboxEntry(item.getString("path"), item.getString("id"),
                    if (item.isNull("owner")) null else item.getString("owner"))
                else -> error("Invalid inbox record")
            }
        }
        if (migrated) store(ctx, rows)
        return rows
    }

    @Synchronized fun writePending(ctx: Context, paths: List<String>) {
        val existing = entries(ctx).associateBy { it.path }
        store(ctx, paths.distinct().map { existing[it] ?: InboxEntry(it) })
    }

    // Only bind the records present before the async WebView callback. A later
    // share must make its own target selection, even if the filename is reused.
    @Synchronized internal fun claim(ctx: Context, snapshot: Set<String>, owner: String): List<InboxEntry> {
        val current = entries(ctx)
        val bound = bindInbox(current, snapshot, owner)
        if (bound != current) store(ctx, bound)
        return bound.filter { it.id in snapshot && it.owner == owner }
    }

    private fun store(ctx: Context, rows: List<InboxEntry>) {
        val dir = directory(ctx)
        val target = File(dir, FILE)
        if (rows.isEmpty()) {
            java.nio.file.Files.deleteIfExists(target.toPath())
            return
        }
        val arr = JSONArray()
        rows.forEach {
            arr.put(JSONObject().put("path", it.path).put("id", it.id).put("owner", it.owner ?: JSONObject.NULL))
        }
        val tmp = File(dir, "$FILE.tmp")
        runCatching {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(target)) {
                // rename 失败（极少数文件系统）→ 退回直接写，至少不丢内容
                target.writeText(arr.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "writePending failed: ${it.message}") }.getOrThrow()
    }

    @Synchronized internal fun acknowledge(ctx: Context, delivered: List<String>, owner: String): Boolean {
        val rows = entries(ctx)
        val ids = remainingInbox(rows.map { it.id }, delivered).toHashSet()
        val remaining = rows.filter { it.id in ids }
        if (rows != remaining) store(ctx, remaining)
        return remaining.any { it.owner == null || it.owner == owner }
    }

    /** 取走并清空。调用方拿到的是「本次新到的文件」。 */
    @Synchronized fun drain(ctx: Context): List<String> {
        val got = pending(ctx)
        if (got.isNotEmpty()) writePending(ctx, emptyList())
        return got
    }
}


// An additional share may have arrived while Chromium was handling the previous one.
internal fun remainingInbox(current: List<String>, delivered: List<String>): List<String> =
    current.filterNot(delivered.toHashSet()::contains)

internal data class InboxEntry(
    val path: String,
    val id: String = UUID.randomUUID().toString(),
    val owner: String? = null,
)

internal fun bindInbox(rows: List<InboxEntry>, snapshot: Set<String>, owner: String): List<InboxEntry> {
    require(owner.isNotBlank())
    return rows.map { if (it.owner == null && it.id in snapshot) it.copy(owner = owner) else it }
}
