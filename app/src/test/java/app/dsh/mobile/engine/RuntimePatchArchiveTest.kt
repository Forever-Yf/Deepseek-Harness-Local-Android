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
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class RuntimePatchArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val engine by lazy { tmp.newFolder("engine") }
    private val storage by lazy { tmp.newFolder("no_backup") }
    private val source = "lib/node_modules/@deepseek-ai/dist/main.js"
    private val original = mapOf(source to "original", "bin/node" to "old", "lib/delete" to "removed")

    private fun write(dir: File, name: String, data: String): File =
        dir.resolve(name).apply { parentFile.mkdirs(); writeText(data) }

    private fun stage(
        contents: Map<String, String> = original,
        previous: String = "599",
        next: String = "600",
        dest: File = storage,
    ): Pair<File, File?> {
        val staging = tmp.newFolder()
        val files = contents.mapValues { (name, text) ->
            val sha = MessageDigest.getInstance("SHA-256")
            sha.update(write(staging, name, text).readBytes())
            RuntimePatchArchive.fingerprint(sha)
        }
        return staging to RuntimePatchArchive.prepare(engine, staging, dest, previous, next, files)
    }

    private fun installWithBaseline() {
        val (staged, saved) = stage(previous = "none", next = "599")
        assertNull(saved)
        checkNotNull(staged.listFiles()).forEach { check(it.renameTo(engine.resolve(it.name))) }
    }

    private fun ZipFile.text(name: String) = getInputStream(getEntry(name)).bufferedReader().use { it.readText() }

    @Test fun skipFreshInstallsAndUnmodifiedFilesEvenWhenUpstreamChanges() {
        installWithBaseline()
        write(engine, "extensions/custom", "ignored")
        assertNull(stage(original + ("bin/node" to "new")).second)
        assertTrue(RuntimePatchArchive.list(storage).isEmpty())
    }

    @Test fun preserveAddedModifiedAndDeletedWithoutReplayingOldCode() {
        installWithBaseline()
        write(engine, source, "patched")
        write(engine, "lib/注释.txt", "用户")
        check(engine.resolve("lib/delete").delete())
        write(engine, "extensions/secret", "private")
        val (staged, archive) = stage(original + ("bin/node" to "new"))
        assertEquals("original", staged.resolve(source).readText())
        assertEquals("patched", engine.resolve(source).readText())
        engine.deleteRecursively()
        ZipFile(checkNotNull(archive)).use { zip ->
            assertEquals(3, zip.size())
            assertEquals("patched", zip.text("engine/$source"))
            assertEquals("用户", zip.text("engine/lib/注释.txt"))
            val manifest = JSONObject(zip.text("manifest.json"))
            assertEquals("installed", manifest.getString("comparedTo"))
            assertEquals("lib/delete", manifest.getJSONArray("deleted").getString(0))
        }
    }

    @Test fun legacyAndCorruptIndexesUseIncomingComparisonAndDoNotDuplicateRetries() {
        original.forEach { (name, text) -> write(engine, name, text) }
        write(engine, source, "patch")
        val first = checkNotNull(stage().second)
        write(engine, ".runtime-fingerprints-v1.gz", "broken")
        assertEquals(first, stage().second)
        assertEquals(listOf(first), RuntimePatchArchive.list(storage))
        ZipFile(first).use { zip ->
            assertEquals(2, zip.size())
            assertEquals("incoming", JSONObject(zip.text("manifest.json")).getString("comparedTo"))
            assertEquals("patch", zip.text("engine/$source"))
        }
    }

    @Test fun noSymlinkTraversalOrPrivateFilesInExport() {
        installWithBaseline()
        val privateFile = write(engine, "extensions/secret", "private")
        Files.createSymbolicLink(engine.resolve("lib/link").toPath(), privateFile.parentFile.toPath())
        val archive = checkNotNull(stage().second)
        ZipFile(archive).use { zip ->
            assertEquals(1, zip.size())
            assertEquals("lib/link", JSONObject(zip.text("manifest.json")).getJSONArray("skipped").getString(0))
        }
        Files.createSymbolicLink(archive.parentFile.resolve("dsh-engine-${"a".repeat(43)}.zip").toPath(), privateFile.toPath())
        archive.parentFile.resolve(".pending").writeText("private")
        val output = ByteArrayOutputStream()
        RuntimePatchArchive.export(storage, output)
        assertArrayEquals(archive.readBytes(), output.toByteArray())
    }

    @Test fun exportKeepsDistinctRevisionsAndIgnoresPendingFiles() {
        installWithBaseline()
        write(engine, source, "first")
        val first = checkNotNull(stage().second)
        write(engine, source, "second")
        val second = checkNotNull(stage().second)
        first.parentFile.resolve(".pending").writeText("partial")
        val output = ByteArrayOutputStream()
        RuntimePatchArchive.export(storage, output)
        val archives = mutableMapOf<String, ByteArray>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                archives[entry.name] = zip.readBytes()
            }
        }
        assertEquals(setOf(first.name, second.name), archives.keys)
        assertArrayEquals(first.readBytes(), archives[first.name])
        assertArrayEquals(second.readBytes(), archives[second.name])
    }

    @Test fun failedArchiveMustLeaveOldTreeIntact() {
        installWithBaseline()
        write(engine, source, "only copy")
        val blocked = tmp.newFile("not-a-directory")
        val error = runCatching { stage(dest = blocked) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("only copy", engine.resolve(source).readText())
    }
}
