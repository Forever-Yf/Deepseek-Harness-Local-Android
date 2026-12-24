package app.dsh.mobile.engine

import java.io.File
import java.io.IOException

/** A document needs both the immutable content and the precise named copy from its block.
 * Never select an alias because a different project uses an identical byte sequence. */
internal object SelectedAttachments {
    fun collect(logs: List<File>, node: File?, cacheDir: File?, relations: SessionRelations? = null): Map<String, String> {
        val sources = logs.map { file ->
            if (!file.isFile || file.canonicalFile != file) throw IOException("Invalid session path")
            val parent = file.parentFile ?: throw IOException("Missing session directory")
            val name = "sessions/${parent.parentFile!!.name}/${parent.name}/${file.name}"
            BackupSessionFormat.Source(name, file.length(), null) { file.inputStream() }
        }
        return try {
            BackupSessionFormat.inspect(sources, node, cacheDir, relations)
        } catch (e: DataExport.ImportException) {
            throw DataExport.ExportException(e.message ?: BackupSessionFormat.ERROR)
        }
    }

    fun checkComplete(required: Map<String, String>, available: Set<String>, importing: Boolean) {
        val missing = required.entries.firstOrNull { it.key !in available } ?: return
        // The hint identifies the referencing event, never an attachment name or user text.
        val kind = if (missing.key.startsWith("attachments/v1/files/")) "alias" else "missing"
        val reason = "backup_attachment_$kind:${missing.value}"
        if (importing) throw DataExport.ImportException(reason)
        throw DataExport.ExportException(reason)
    }
}
