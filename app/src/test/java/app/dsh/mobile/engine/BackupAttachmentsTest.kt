package app.dsh.mobile.engine

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupAttachmentsTest {
    @get:Rule val tmp = TemporaryFolder()

    // Paths and payloads from dsh-attachment-local.saveImage / saveFile.
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAMAAAADCAIAAADZSiLoAAAACXBIWXMAAAPoAAAD6AG1e1JrAAAAEElEQVQImWNIWlsBQQxYWADNiQ3AWj4j2QAAAABJRU5ErkJggg=="
    )
    private val data = "备份正文、中文和二进制 \u0000\u0001\n".toByteArray()
    private val hash = "e05bb6bab31115595a228b3bab0d100af4f81ce44b05e79549b0117b6a303479"
    private val image = "attachments/v1/objects/63/63f3538583a69b4090e52ddea74cd69aa9b3c7b94179a67cc8a1706c141ca283"
    private val obj = "attachments/v1/file-objects/e0/$hash"
    private val names = "attachments/v1/files/e0/$hash"
    private val alias = "$names/别名.txt"
    private val files = mapOf(image to png, obj to data, "$names/记录 1.txt" to data, alias to data)

    private fun layout(): BackupLayout {
        val home = tmp.newFolder()
        return BackupLayout(home, tmp.root, null, home.resolve("workspaces"))
    }

    private fun BackupLayout.put(path: String, bytes: ByteArray) = home.resolve(path).apply {
        parentFile.mkdirs()
        writeBytes(bytes)
    }

    private fun zip(vararg entries: Pair<String, ByteArray>) = tmp.newFile().also { archive ->
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test fun roundTripIncludesBothNamesAndCountsAttachmentsSeparatelyFromProjects() {
        val src = layout()
        for ((path, bytes) in files) src.put(path, bytes)
        src.put("workspaces/example/readme", data)
        src.put("attachments/v1/tmp/unfinished", data)
        src.put("cache/attachments/request-images/preview", png)
        Files.createSymbolicLink(src.home.resolve("$names/link").toPath(), src.home.resolve(obj).toPath())
        val archive = tmp.newFile()
        val summary = archive.outputStream().use { DataExport.exportTo(src, it, "test", "test") }
        assertEquals(4, summary.attachmentFiles)
        assertEquals(1, summary.workspaceFiles)
        assertEquals(1, summary.skippedLinks)
        ZipFile(archive).use { z ->
            val entries = z.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toSet()
            assertEquals(files.keys + "manifest.json" + "workspaces/example/readme", entries)
            val manifest = z.getInputStream(z.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            val counts = JSONObject(manifest).getJSONObject("counts")
            assertEquals(4, counts.getInt("attachments"))
            assertEquals(1, counts.getInt("workspaces"))
        }
        val dst = layout()
        val restored = DataExport.importFrom(dst, archive)
        assertEquals(4, restored.attachmentFiles)
        assertEquals(1, restored.workspaceFiles)
        for ((name, bytes) in files) assertArrayEquals(bytes, dst.home.resolve(name).readBytes())
        val local = dst.home.resolve(alias)
        assertEquals(setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ),
            Files.getPosixFilePermissions(local.toPath()))
        assertTrue(local.delete())
        local.writeText("local")
        val repeat = DataExport.importFrom(dst, archive)
        assertEquals(1, repeat.attachmentFiles)
        assertEquals(1, repeat.preservedAttachments)
        assertEquals(0, repeat.workspaceFiles)
        assertEquals(4, repeat.overwritten)
        assertArrayEquals(data, local.readBytes())
        val prior = dst.home.resolve("attachments/.dsh-restore").listFiles()!!.single()
        assertEquals(alias, prior.resolve("entry.txt").readText())
        assertEquals("local", prior.listFiles()!!.single { it.name.startsWith(".dsh-prior-") }.readText())
        val clean = DataExport.importFrom(dst, archive)
        assertEquals(0, clean.attachmentFiles)
        assertEquals(5, clean.overwritten)
        assertEquals(0, clean.preservedAttachments)
    }

    @Test fun corruptObjectOrNamedCopyFailsExportAndImportBeforeWritingAnyFile() {
        for ((path, bytes) in files) {
            val corrupt = bytes.copyOf().apply { this[0] = (this[0] + 1).toByte() }
            val src = layout()
            src.put(path, corrupt)
            val error = assertThrows(DataExport.ExportException::class.java) {
                tmp.newFile().outputStream().use { DataExport.exportTo(src, it, "test", "test") }
            }
            assertTrue(error.message.orEmpty().contains(path))
            val dst = layout()
            val archive = zip("sessions/first" to data, path to corrupt)
            assertThrows(IOException::class.java) { DataExport.importFrom(dst, archive) }
            assertTrue(dst.home.listFiles()!!.isEmpty())
        }
    }

    @Test fun restoreRejectsUnknownPathsInvalidShardsAndLinkedParents() {
        val dst = layout()
        val outside = tmp.newFolder()
        val shard = dst.home.resolve(obj).parentFile
        shard.parentFile.mkdirs()
        Files.createSymbolicLink(shard.toPath(), outside.toPath())
        val invalid = listOf(
            obj, "attachments/v2/objects/e0/$hash", "attachments/v1/objects/aa/$hash",
            "attachments/v1/tmp/e0/$hash", "attachments/v1/objects/e0/${hash.dropLast(1)}",
            "$names/../escaped", "$names/nested/name", "$names/..", "$names/back\\slash",
            "attachments/v1/objects/../../../profiles/secret",
        )
        val invalidOnly = zip(*invalid.map { it to data }.toTypedArray())
        val rejected = assertThrows(DataExport.ImportException::class.java) { DataExport.importFrom(dst, invalidOnly) }
        assertEquals("backup_no_content", rejected.message)
        val archive = zip("sessions/safe" to data, *invalid.map { it to data }.toTypedArray())
        val restored = DataExport.importFrom(dst, archive)
        assertEquals(invalid.toSet(), restored.skipped.toSet())
        assertEquals(0, restored.attachmentFiles)
        assertEquals(0, restored.workspaceFiles)
        assertTrue(outside.listFiles()!!.isEmpty())
        assertFalse(dst.home.resolve("profiles").exists())
    }

    @Test fun repairedAliasThenFullExportRestoresReadableObjectsAndExcludesOnlyBrokenLegacyTemps() {
        val dst = layout()
        val entry = dst.put(alias, data.copyOf(4))
        dst.put(obj, data.copyOf(7))
        val legitimate = "$names/.dsh-prior-999.part"
        dst.put(legitimate, data)
        val residual = listOf("$names/.dsh-restore-12345678.part", "$names/.dsh-prior-23456789.part")
        for (name in residual) dst.put(name, byteArrayOf(1))
        val original = zip(alias to data, obj to data)
        val restored = DataExport.importFrom(dst, original)
        assertEquals(2, restored.preservedAttachments)
        assertArrayEquals(data, entry.readBytes())
        val originals = dst.home.resolve("attachments/.dsh-restore").listFiles()!!.associate { folder ->
            folder.resolve("entry.txt").readText() to folder.listFiles()!!.single { it.name.endsWith(".part") }.readBytes()
        }
        assertArrayEquals(data.copyOf(4), originals.getValue(alias))
        assertArrayEquals(data.copyOf(7), originals.getValue(obj))
        val out = tmp.newFile()
        out.outputStream().use { DataExport.exportTo(dst, it, "app", "engine") }
        ZipFile(out).use { z ->
            for (path in residual) assertNull(z.getEntry(path))
            assertFalse(z.entries().asSequence().any { it.name.startsWith("attachments/.dsh-restore/") })
        }
        val target = layout()
        assertEquals(3, DataExport.importFrom(target, out).attachmentFiles)
        for (path in listOf(alias, obj, legitimate)) assertArrayEquals(data, target.home.resolve(path).readBytes())
        for (path in residual) {
            val old = dst.home.resolve(path)
            assertTrue(old.isFile)
            assertFalse(BackupAttachments.staleTemp(old, path, hash, setOf(path)))
        }
    }

    @Test fun replacementAbortsIfLocalContentChangesAfterReview() {
        val dst = layout()
        val file = dst.put(alias, "old".toByteArray())
        val previous = file.lastModified()
        assertThrows(DataExport.ImportException::class.java) {
            DataExport.importFrom(dst, zip(alias to data), onProgress = { _, _ ->
                file.writeText("new")
                file.setLastModified(previous)
            })
        }
        assertEquals("new", file.readText())
    }

    @Test fun stagingNeverFollowsAReplacedDirectory() {
        val dst = layout()
        val file = dst.put(alias, "old".toByteArray())
        val other = tmp.newFolder()
        Files.createSymbolicLink(dst.home.resolve("attachments/.dsh-restore").toPath(), other.toPath())
        assertThrows(IOException::class.java) { DataExport.importFrom(dst, zip(alias to data)) }
        assertEquals("old", file.readText())
        assertTrue(other.list()!!.isEmpty())
    }

    @Test fun streamingChecksExactSizeEvenWhenTheDeclaredPrefixHasAValidHash() {
        val out = ByteArrayOutputStream()
        BackupAttachments.verify(data.inputStream(), data.size.toLong(), hash, ByteArray(5), out)
        assertArrayEquals(data, out.toByteArray())
        for (bytes in listOf(data.copyOf(data.size - 1), data.copyOf(data.size + 1))) {
            assertThrows(IOException::class.java) {
                BackupAttachments.verify(bytes.inputStream(), data.size.toLong(), hash, ByteArray(5))
            }
        }
    }

    @Test fun registryLimitAppliesToBothExportSnapshotsAndBeforeImportWrites() {
        val src = layout()
        val valid = """{"global":{"workspaceIds":[]},"tables":{}}""".toByteArray()
        val registry = src.put(BackupLayout.REGISTRY, valid)
        val tooLarge = ByteArray(16 * 1024 * 1024 + 1) { 32 }.also { valid.copyInto(it) }
        val archive = tmp.newFile()
        assertThrows(DataExport.ExportException::class.java) {
            archive.outputStream().use {
                DataExport.exportTo(src, it, "test", "test", onProgress = { _, _ -> registry.writeBytes(tooLarge) })
            }
        }
        assertThrows(DataExport.ExportException::class.java) {
            archive.outputStream().use { DataExport.exportTo(src, it, "test", "test") }
        }
        val dst = layout()
        val oversized = zip(image to png, BackupLayout.REGISTRY to tooLarge)
        assertThrows(DataExport.ImportException::class.java) { DataExport.importFrom(dst, oversized) }
        assertTrue(dst.home.listFiles()!!.isEmpty())

        registry.outputStream().use { it.write(tooLarge, 0, tooLarge.size - 1) }
        archive.outputStream().use { DataExport.exportTo(src, it, "test", "test") }
        assertTrue(DataExport.importFrom(dst, archive).hasRegistry)
    }
}
