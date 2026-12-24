package app.dsh.mobile

import io.flutter.plugin.common.MethodCall
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePromptOutboxTest {
    private val data = "message and queued attachments".toByteArray()

    private fun op(
        root: File,
        action: String,
        id: String = "native-q-1234",
        domain: String = "local",
        session: String = "parent",
        shared: List<String> = emptyList(),
    ): Any = NativePromptOutbox.run(root, MethodCall("queuedPrompt", mapOf(
        "domain" to domain,
        "sessionId" to session,
        "id" to id,
        "action" to action,
        "payload" to data,
        "shared" to shared,
    )))

    @Test
    fun durableEntriesAreOrderedAndScopedAndAnIncompleteWriteIsNotAQueueEntry() {
        val root = Files.createTempDirectory("pending-prompts").toFile()
        try {
            op(root, "save", "native-q-1235")
            op(root, "save")
            val directory = File(root, "native-outbox").listFiles()!!.single()
            val partial = File(directory, "pending-678.tmp").apply { writeText("half") }
            assertEquals(listOf("native-q-1234", "native-q-1235"), op(root, "list"))
            assertFalse(partial.exists())
            assertEquals(emptyList<String>(), op(root, "list", domain = "other"))
            assertEquals(emptyList<String>(), op(root, "list", session = "other"))
            assertTrue(runCatching { op(root, "save") }.isFailure)
            assertArrayEquals(data, op(root, "read") as ByteArray)
            op(root, "remove")
            assertEquals(listOf("native-q-1235"), op(root, "list"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sharedCopiesSurviveQueueingUntilDeliveryOrExplicitRemoval() {
        val root = Files.createTempDirectory("pending-shares").toFile()
        try {
            val shared = File(root, "shared-drafts")
            val source = SharedDraftFiles.Source("memo.txt") { data.inputStream() }
            SharedDraftFiles.stage(shared, SharedDraftFiles.newBatch(), "parent", listOf(source))
            val item = SharedDraftFiles.list(shared, "parent").single()
            op(root, "save")
            assertTrue(item.file.isFile)
            assertArrayEquals(data, op(root, "read") as ByteArray)
            op(root, "remove", shared = listOf(item.id))
            assertFalse(item.file.exists())
            assertEquals(emptyList<String>(), op(root, "list"))
        } finally {
            root.deleteRecursively()
        }
    }
}
