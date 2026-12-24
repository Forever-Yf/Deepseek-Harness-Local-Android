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

    private fun restore(zip: File, allowMissing: Boolean = false, recoverTail: Boolean = false) = DataExport.importFrom(
        BackupLayout(home, tmp.root.canonicalFile, null, home.resolve("workspaces")), zip,
        node = verificationNode(), cacheDir = tmp.root,
        allowMissingAttachments = allowMissing, recoverTail = recoverTail,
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
            assertTrue(error.message, error.message.orEmpty().startsWith("backup_session_invalid:ok:") ||
                error.message.orEmpty().startsWith("backup_session_tail:ok:"))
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

    @Test fun ordinaryFileCrcMismatchPreventsAllWritesAndCleanRetryWorks() {
        val entries = arrayOf("workspaces/p/first" to byteArrayOf(1), "workspaces/p/second" to byteArrayOf(2))
        val zip = archive(*entries)
        val bytes = zip.readBytes()
        val index = bytes.indices.last { i -> bytes[i] == 80.toByte() && i + 16 < bytes.size &&
            bytes[i + 1] == 75.toByte() && bytes[i + 2] == 1.toByte() && bytes[i + 3] == 2.toByte() }
        bytes[index + 16] = (bytes[index + 16].toInt() xor 1).toByte()
        zip.writeBytes(bytes)
        assertEquals("backup_crc:second", assertThrows(DataExport.ImportException::class.java) { restore(zip) }.message)
        assertFalse(home.exists())
        assertEquals(2, restore(archive(*entries)).workspaceFiles)
    }

    @Test fun missingAttachmentObjectAndAliasRequireExplicitConsent() {
        val id = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val body = """{"type":"user/message","seq":0,"data":{"content":[{"type":"file","attachment":{"name":"a.txt","attachmentId":"sha256:$id"}}]}}"""
        val log = valid.first to valid.second + testSessionFrame("$body\n")
        val obj = "attachments/v1/file-objects/ba/$id" to "abc".toByteArray()
        val other = "attachments/v1/files/ba/$id/other.txt" to "abc".toByteArray()
        val missing = archive(log, obj, other)
        assertEquals("backup_attachment_missing:ok:2", assertThrows(DataExport.ImportException::class.java) { restore(archive(log, other)) }.message)
        assertEquals("backup_attachment_alias:ok:2", assertThrows(DataExport.ImportException::class.java) { restore(missing) }.message)
        assertFalse(home.exists())
        assertEquals(1, restore(missing, allowMissing = true).sessionFiles)
        assertArrayEquals(log.second, home.resolve(log.first).readBytes())
    }

    @Test fun recoveryIsOptInAndCannotAdmitBrokenEventsOrChangeOriginal() {
        val head = valid.second + testSessionFrame("""{"type":"user/message","seq":0}""" + "\n")
        val tail = testSessionFrame("torn\n").copyOf(9)
        val zip = archive(valid.first to head + tail)
        val original = zip.readBytes()
        assertTrue(assertThrows(DataExport.ImportException::class.java) { restore(zip) }.message.orEmpty().startsWith("backup_session_tail:ok:"))
        for (text in listOf("{invalid", """{"type":"user/message","seq":3}""")) {
            val broken = archive(valid.first to head + testSessionFrame("$text\n") + tail)
            assertEquals("backup_session_invalid:ok:3", assertThrows(DataExport.ImportException::class.java) {
                restore(broken, allowMissing = true, recoverTail = true)
            }.message)
        }
        assertFalse(home.exists())
        assertEquals(1, restore(zip, recoverTail = true).sessionFiles)
        assertArrayEquals(original, zip.readBytes())
        assertArrayEquals(head, home.resolve(valid.first).readBytes())
    }
}
