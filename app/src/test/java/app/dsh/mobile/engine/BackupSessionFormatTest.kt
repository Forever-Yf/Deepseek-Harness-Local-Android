package app.dsh.mobile.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// One single-segment Zstandard frame containing one small, uncompressed raw block.
internal fun testSessionFrame(text: String): ByteArray {
    val data = text.toByteArray()
    require(data.size in 1..65791)
    val size = data.size
    val descriptor = if (size < 256) byteArrayOf(32, size.toByte())
        else byteArrayOf(96, (size - 256).toByte(), ((size - 256) shr 8).toByte())
    val block = (size shl 3) or 1
    return byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte()) + descriptor +
        byteArrayOf(block.toByte(), (block shr 8).toByte(), (block shr 16).toByte()) + data
}

internal fun verificationNode(): File {
    val node = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .map { File(it, "node") }.firstOrNull { it.canExecute() }
    org.junit.Assume.assumeTrue("requires Node with multi-frame Zstandard", node != null &&
        ProcessBuilder(node.path, "-e", "process.exit(require('node:zlib').createZstdDecompress ? 0 : 1)").start().waitFor() == 0)
    return requireNotNull(node)
}

class BackupSessionFormatTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home get() = tmp.root.canonicalFile.resolve("home")
    private val json = """{"type":"session","version":4,"id":"ok","createdAt":1,"isSeeded":false,"delegationDepth":0}""" + "\n"
    private val valid = "sessions/_no-cwd/ok/session.v4.jsonl.zstd" to testSessionFrame(json)

    private fun archive(vararg entries: Pair<String, ByteArray>): File = tmp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun restore(zip: File) = DataExport.importFrom(
        BackupLayout(home, tmp.root.canonicalFile, null, home.resolve("workspaces")), zip,
        node = verificationNode(), cacheDir = tmp.root,
        restorePreferences = { error("no preferences in fixture") },
    )

    @Test fun incompatibleLogAtEndRejectsEntireBackupBeforeWriting() {
        for (bad in listOf(
            "sessions/project/other/session.jsonl",
            "sessions/project/other/session.v4.jsonl",
            "sessions/_no-cwd/ok/session.v3.jsonl",
            "sessions/_no-cwd/ok/session.v4.jsonl",
            "sessions/project/other/session.v12.jsonl",
            "sessions/project/other/session.v4.jsonl/child",
            "sessions/project/legacy.jsonl",
            "sessions/project/legacy.jsonl.zstd",
            "sessions/project/other/session.v4.jsonl.zstd",
        )) {
            val zip = archive("workspaces/example/first" to byteArrayOf(1), valid, bad to json.toByteArray())
            val error = assertThrows(DataExport.ImportException::class.java) { restore(zip) }
            assertEquals(bad, BackupSessionFormat.ERROR, error.message)
            assertFalse(bad, home.exists())
        }
    }

    @Test fun plainOnlyAndTruncatedZstdAreRejected() {
        for (bad in listOf("sessions/p/s/session.v4.jsonl", valid.first)) {
            val zip = archive(bad to valid.second.copyOf(4))
            assertEquals(BackupSessionFormat.ERROR,
                assertThrows(DataExport.ImportException::class.java) { restore(zip) }.message)
            assertFalse(home.exists())
        }
    }

    @Test fun fakeMagicInvalidIdentityAndDamagedTailAbortBeforeWriting() {
        val broken = byteArrayOf(40, -75, 47, -3, 0, 0, 0, 0, 0, 0)
        for (bad in listOf(
            valid.first to broken,
            valid.first to testSessionFrame("not JSON\n"),
            valid.first to testSessionFrame(json.replace("ok", "different")),
            valid.first to testSessionFrame(json.replace("\"version\":4", "\"version\":5")),
            valid.first.replace("_no-cwd", "--other--") to valid.second,
            valid.first to valid.second + broken,
            valid.first to valid.second + testSessionFrame("partial"),
        )) {
            val error = assertThrows(DataExport.ImportException::class.java) {
                restore(archive("workspaces/first" to byteArrayOf(1), bad))
            }
            assertEquals(BackupSessionFormat.ERROR, error.message)
            assertFalse(home.exists())
        }
    }

    @Test fun zstdAndOrdinaryUserFilesRoundTrip() {
        val note = "user data".toByteArray()
        val entries = arrayOf(
            valid, "workspaces/project/session.v4.jsonl" to note,
            "workspaces/project/sessions/a/b/session.jsonl" to note,
            "sessions/_no-cwd/ok/notes.jsonl" to note,
            "sessions/_no-cwd/ok/session.v04.jsonl" to note,
            "sessions/_no-cwd/ok/session.v4.jsonl.tmp" to note,
            "sessions/_no-cwd/ok/session.v9007199254740992.jsonl" to note,
        )
        restore(archive(*entries))
        for ((name, expected) in entries) assertArrayEquals(name, expected, home.resolve(name).readBytes())
    }
}
