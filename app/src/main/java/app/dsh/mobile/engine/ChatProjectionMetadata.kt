package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File

/** Small, read-only subset of a Session checkpoint used by maintenance screens. */
internal data class ChatProjectionMetadata(
    val cwd: String,
    val title: String?,
    val createdAt: Long?,
    val environmentId: String?,
    val standalone: Boolean,
    val legacy: Boolean,
) {
    companion object {
        fun read(cache: File, sessionId: String): ChatProjectionMetadata? {
            if (sessionId.isBlank() || '/' in sessionId || '\u0000' in sessionId) return null
            val file = File(cache, "$sessionId.json")
            if (!file.isFile) return null
            return runCatching { parse(file.readText()) }.getOrNull()
        }

        fun parse(text: String): ChatProjectionMetadata? = runCatching {
            val root = JSONObject(text)
            val record = root.optJSONObject("record")
            val identity = record?.getJSONObject("identity") ?: root
            val rows = record?.getJSONObject("rows")
            val environment = rows?.optJSONObject("environment")
            val environmentId = environment?.optJSONObject("val")?.opt("id") as? String
            val title = if (rows != null) {
                rows.optJSONObject("title")?.opt("val") as? String
            } else {
                // Legacy flat cache.
                sequenceOf("title", "name", "summary").mapNotNull { root.opt(it) as? String }
                    .firstOrNull { it.isNotBlank() }
            }
            ChatProjectionMetadata(
                cwd = identity.opt("cwd") as? String ?: "",
                title = title?.takeIf { it.isNotBlank() },
                createdAt = (identity.opt("createdAt") as? Number)?.toLong(),
                environmentId = environmentId,
                standalone = environment != null && environmentId == null,
                legacy = record == null,
            )
        }.getOrNull()
    }
}
