package app.dsh.mobile

import android.content.Context
import android.util.Log
import app.dsh.mobile.engine.EngineConfig
import org.json.JSONArray
import java.io.File

/** Keep queue metadata separate from received documents. A failed Web delivery
 * must leave its paths available to the next document. */
object Inbox {

    private const val TAG = "Inbox"
    private const val FILE = "pending.json"

    private fun directory(ctx: Context) = File(ctx.noBackupFilesDir, "web-inbox").apply { mkdirs() }

    // Migrate the app's previous queue, but never parse a new shared file as metadata.
    @Synchronized fun pending(ctx: Context): List<String> {
        val f = File(directory(ctx), FILE)
        val legacy = File(EngineConfig.inboxDir(ctx), FILE)
        if (!f.exists() && legacy.isFile) {
            val inbox = legacy.parentFile
            val paths = runCatching {
                val arr = JSONArray(legacy.readText())
                (0 until arr.length()).map { arr.getString(it) }
            }.getOrNull()
            if (!paths.isNullOrEmpty() && paths.all { File(it).parentFile == inbox }) {
                writePending(ctx, paths)
                if (f.isFile) legacy.delete()
            }
        }
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrElse {
            Log.w(TAG, "pending.json unreadable, treating as empty: ${it.message}")
            emptyList()
        }
    }

    /**
     * 原子写入：先写临时文件再 rename。
     *
     * 直接 `writeText` 到目标文件的话，进程在这期间被杀会留下半个 JSON，
     * 下次读出来解析失败、队列**静默丢失**。rename 在同一文件系统上是原子的。
     */
    @Synchronized fun writePending(ctx: Context, paths: List<String>) {
        val dir = directory(ctx)
        val target = File(dir, FILE)
        if (paths.isEmpty()) {
            runCatching { target.delete() }
            return
        }
        val arr = JSONArray()
        paths.distinct().forEach { arr.put(it) }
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

    @Synchronized fun acknowledge(ctx: Context, delivered: List<String>): Boolean {
        val remaining = remainingInbox(pending(ctx), delivered)
        writePending(ctx, remaining)
        return remaining.isNotEmpty()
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
