package app.dsh.mobile.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupSessionPathsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home get() = tmp.root.canonicalFile.resolve("home")
    private val layout get() = BackupLayout(home, tmp.root.canonicalFile, null, home.resolve("workspaces"))
    private val log = "sessions/_no-cwd/s/session.v4.jsonl.zstd"
    private val body = testSessionFrame(
        """{"type":"session","version":4,"id":"s","createdAt":1,"isSeeded":false,"delegationDepth":0}""" + "\n")
    private val first = "workspaces/unrelated/first"

    private fun archive(vararg names: String): File = tmp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (name in listOf(first, log) + names) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
        }
    }

    @Test fun refusesDuplicatesBetweenProjectsInTheSameZipBeforeAnyWrite() {
        val zip = archive("sessions/--old--/s/session.v3.jsonl.zstd")
        val error = assertThrows(DataExport.ImportException::class.java) {
            DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root)
        }
        assertTrue(error.message.orEmpty().contains("Duplicate session"))
        assertFalse(home.exists())
    }

    @Test fun refusesExistingSessionUnderAnOldProjectEvenWithNoRegistry() {
        val original = home.resolve("sessions/--old--/s/session.jsonl.zstd")
        original.parentFile!!.mkdirs()
        original.writeText("keep")
        val zip = archive()
        val error = assertThrows(DataExport.ImportException::class.java) {
            DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root)
        }
        assertTrue(error.message.orEmpty().contains("another project"))
        assertFalse(home.resolve(first).exists())
        assertFalse(home.resolve(log).exists())
        assertEquals("keep", original.readText())
    }

    @Test fun rechecksForCompetingCopiesAfterPreflightAndAllowsIdempotentRetries() {
        val other = home.resolve("sessions/--elsewhere--/s/session.v4.jsonl.zstd")
        val zip = archive()
        assertThrows(DataExport.ImportException::class.java) {
            DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root, onProgress = { done, _ ->
                if (done == 1) {
                    other.parentFile!!.mkdirs()
                    other.writeText("keep")
                }
            })
        }
        assertFalse(home.resolve(first).exists())
        assertFalse(home.resolve(log).exists())
        assertEquals("keep", other.readText())
        assertTrue(other.renameTo(other.parentFile!!.resolve("session.v04.jsonl.zstd")))
        assertEquals(1, DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root).sessionFiles)
        assertEquals(0, DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root).sessionFiles)
        assertArrayEquals(body, home.resolve(log).readBytes())
    }
}
