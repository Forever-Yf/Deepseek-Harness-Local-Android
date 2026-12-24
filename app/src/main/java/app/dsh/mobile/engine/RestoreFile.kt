package app.dsh.mobile.engine

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Publish only a complete, closed file. Never open the final destination for
 * writing. A killed process can leave a temporary file, not a half-installed log. */
internal object RestoreFile {
    data class Fragment(val length: Long, val modified: Long)

    /** Pre-601 restores could leave exact prefixes at the final pathname. Restrict
     * repair to an incomplete Zstd frame or immutable content-addressed object.
     * A complete shorter log can be a valid, independent local history. */
    fun fragment(zip: ZipFile, entry: ZipEntry, dest: File, size: Long): Fragment? {
        val name = entry.name
        val attachment = BackupAttachments.digest(name) != null
        val log = name.startsWith("sessions/") && name.count { it == '/' } == 3 &&
            BackupSessionFormat.isGeneration(dest.name)
        if ((!attachment && !log) || !Files.isRegularFile(dest.toPath(), NOFOLLOW_LINKS) ||
            dest.canonicalFile != dest) return null
        val stamp = Fragment(dest.length(), dest.lastModified())
        if (stamp.length >= size) return null
        if (stamp.length > 0L) {
            if (log && BackupSessionFormat.isFrameBoundary(zip, entry, stamp.length)) return null
            if (!samePrefix(zip, entry, dest, stamp.length)) return null
        }
        return stamp
    }

    private fun samePrefix(zip: ZipFile, entry: ZipEntry, dest: File, length: Long): Boolean {
        val a = ByteArray(32768)
        val b = ByteArray(a.size)
        DataInputStream(zip.getInputStream(entry)).use { source ->
            DataInputStream(Files.newInputStream(dest.toPath(), NOFOLLOW_LINKS)).use { local ->
                var left = length
                while (left > 0L) {
                    val n = minOf(left, a.size.toLong()).toInt()
                    source.readFully(a, 0, n)
                    local.readFully(b, 0, n)
                    if (!a.contentEquals(b)) return false
                    left -= n
                }
                return local.read() == -1
            }
        }
    }

    fun install(
        zip: ZipFile, entry: ZipEntry, dest: File, fragment: Fragment?, verify: () -> Boolean,
        write: (OutputStream) -> Unit,
    ) {
        val parent = requireNotNull(dest.parentFile)
        parent.mkdirs()
        if (!verify()) throw DataExport.ImportException("Restore destination changed")
        val tmp = File.createTempFile(".dsh-restore-", ".part", parent)
        var preserved: File? = null
        try {
            tmp.outputStream().use { output ->
                write(output)
                output.fd.sync()
            }
            if (BackupAttachments.digest(entry.name) != null) {
                Files.setPosixFilePermissions(tmp.toPath(), setOf(OWNER_READ))
            }
            if (!verify() || tmp.canonicalFile != tmp) throw DataExport.ImportException("Restore destination changed")
            if (fragment != null) {
                if (!Files.isRegularFile(dest.toPath(), NOFOLLOW_LINKS) ||
                    fragment != Fragment(dest.length(), dest.lastModified()) ||
                    !samePrefix(zip, entry, dest, fragment.length) || !verify()) {
                    throw DataExport.ImportException("Local file changed during restore")
                }
                // Keep a reversible copy of the original even after successful repair.
                val old = File.createTempFile(".dsh-prior-", ".part", parent)
                try {
                    Files.move(dest.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    preserved = old
                } catch (error: IOException) {
                    if (dest.exists() && old.length() == 0L) old.delete()
                    throw error
                }
            }
            try {
                if (!verify()) throw DataExport.ImportException("Restore destination changed")
                publish(tmp, dest)
            } catch (error: Exception) {
                preserved?.let { old ->
                    if (verify() && Files.notExists(dest.toPath(), NOFOLLOW_LINKS)) {
                        runCatching { Files.move(old.toPath(), dest.toPath()) }
                    }
                }
                throw error
            }
        } finally {
            if (tmp.canonicalFile == tmp) tmp.delete()
        }
    }

    private fun publish(file: File, dest: File) {
        // Hard links provide create-if-absent on private storage. Emulated
        // shared storage may not support links. In that case use a sibling
        // move without ATOMIC_MOVE (which may replace an existing path).
        try {
            Files.createLink(dest.toPath(), file.toPath())
            return
        } catch (error: FileAlreadyExistsException) {
            throw error
        } catch (_: UnsupportedOperationException) {
        } catch (_: IOException) {
        }
        Files.move(file.toPath(), dest.toPath())
    }
}
