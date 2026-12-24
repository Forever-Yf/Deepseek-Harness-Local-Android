package app.dsh.mobile.engine

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BootAndRestoreRegressionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun announcementBelongsToOneProcessAndSurvivesRollingLogs() {
        val expected = "http://127.0.0.1:3091/?token=fixture-only"
        val ready = EngineReadyLine(3091)
        ready.accept("dsh web: http://127.0.0.1:3092/?token=other\r\n")
        ready.accept("noise\r\ndsh w")
        ready.accept("eb: " + expected.dropLast(2))
        assertNull(ready.url)
        ready.accept(expected.takeLast(2) + "\r")
        assertEquals(expected, ready.url)
        repeat(600) { ready.accept("x".repeat(4096)) }
        assertEquals(expected, ready.url)
        assertNull(EngineReadyLine(3091).url)
    }

    @Test fun rollbackIsRepeatableWithTextStampOnly() {
        val stampBackup = tmp.newFile("stamp.old").apply { writeText("old") }
        val metaBackup = File(tmp.root, "missing.json")
        val meta = tmp.newFile("meta.json").apply { writeText("new") }
        val stamp = tmp.newFile("stamp").apply { writeText("new") }
        repeat(2) {
            restoreRuntimeStamp(metaBackup, meta) { dst, text -> dst.writeText(text) }
            restoreRuntimeStamp(stampBackup, stamp) { dst, text -> dst.writeText(text) }
            assertFalse(meta.exists())
            assertEquals("old", stamp.readText())
            assertEquals("old", stampBackup.readText())
        }
    }

    @Test fun matchingDeployedGateIsNotAnEditButModifiedGateIsPreserved() {
        val engine = tmp.newFolder("engine")
        val storage = tmp.newFolder("private")
        val gate = engine.resolve("bin/notify").apply {
            parentFile.mkdirs()
            writeText("stock")
        }
        fun hash(text: String) = RuntimePatchArchive.fingerprint(
            MessageDigest.getInstance("SHA-256").apply { update(text.toByteArray()) },
        )
        fun archive(): File? {
            val staging = tmp.newFolder()
            staging.resolve("bin").mkdir()
            staging.resolve("bin/node").writeText("node")
            return RuntimePatchArchive.prepare(
                engine, staging, storage, "old", "new",
                mapOf("bin/node" to hash("node")), mapOf("bin/notify" to hash("stock")),
            )
        }
        assertNull(archive())
        gate.writeText("changed")
        val saved = checkNotNull(archive())
        ZipFile(saved).use {
            assertEquals("changed", it.getInputStream(it.getEntry("engine/bin/notify")).bufferedReader().readText())
        }
        val partial = saved.parentFile.resolve(".pending").apply { writeText("incomplete") }
        RuntimePatchArchive.cleanupPending(storage)
        assertFalse(partial.exists())
        assertTrue(saved.isFile)
    }
}
