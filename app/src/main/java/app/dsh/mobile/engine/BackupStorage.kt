package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Only the runtime's own marker can select a private storage directory.
 * The archive always uses the historic storages/ names; a ZIP never changes the destination.
 * Resolve every path component without traversing app-managed links or profile trees. */
internal object BackupStorage {
    const val MARKER = ".android-backup-storage.json"
    const val UNAVAILABLE = "Cannot locate private workspace storage. Start the engine and check storage-json.root."
    private val reserved = setOf("profiles", "workspaces", "sessions", "attachments", "cache",
        "node_modules", "plugin-sources", "extensions", "android-plugins", "dsh-runtimes")

    fun root(home: File): File {
        val base = home.canonicalFile
        val marker = base.resolve(MARKER)
        val path = when {
            Files.notExists(marker.toPath(), NOFOLLOW_LINKS) -> "storages" // pre-marker installation
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 1L..16384L ->
                throw IOException(UNAVAILABLE)
            else -> {
                val meta = try { JSONObject(marker.readText()) } catch (_: Exception) { throw IOException(UNAVAILABLE) }
                if (meta.opt("version") != 1) throw IOException(UNAVAILABLE)
                meta.opt("path") as? String ?: throw IOException(UNAVAILABLE)
            }
        }
        var dir = base
        for (part in path.split('/')) {
            if (part.isBlank() || part.startsWith(".") || part in reserved ||
                part.any { it == '\\' || it == ':' || it.code < 32 || it.code == 127 }) throw IOException(UNAVAILABLE)
            dir = dir.resolve(part)
            if (Files.isSymbolicLink(dir.toPath()) || dir.canonicalFile != dir ||
                (dir.exists() && !dir.isDirectory)) throw IOException(UNAVAILABLE)
        }
        return dir
    }

    fun registry(home: File): File {
        val file = root(home).resolve("workspace.json")
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file) throw IOException(UNAVAILABLE)
        return file
    }
}
