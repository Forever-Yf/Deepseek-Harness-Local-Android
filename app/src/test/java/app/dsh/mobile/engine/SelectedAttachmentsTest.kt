package app.dsh.mobile.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SelectedAttachmentsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val home get() = tmp.root.canonicalFile
    private val a = "af".repeat(32)
    private val b = "09".repeat(32)


    private fun log(id: String, vararg chunks: String): File {
        val header = """{"type":"session","version":4,"id":"$id","createdAt":1,"isSeeded":false,"delegationDepth":0}"""
        return home.resolve("_no-cwd/$id/session.v4.jsonl.zstd").apply {
            parentFile.mkdirs()
            outputStream().use { stream ->
                stream.write(testSessionFrame("$header\n"))
                chunks.forEach { stream.write(testSessionFrame(it)) }
            }
        }
    }

    @Test fun emptyInputNeedsNoDecoderButRealLogsMustNotSilentlyLoseReferences() {
        assertTrue(SelectedAttachments.collect(emptyList(), null, null).isEmpty())
        assertThrows(IOException::class.java) { SelectedAttachments.collect(listOf(log("ok")), null, home) }
    }

    @Test fun readsSplitReferencesAndOnlySelectedLogs() {
        val runtime = verificationNode()
        val excluded = "c".repeat(64)
        val text = "x".repeat(65000) + " sha256:$excluded attachments/v1/files/cc/$excluded/private.txt"
        val first = log("one",
            """{"type":"user/message","seq":0,"data":{"content":[{"type":"text","text":"$text"},{"type":"file","attachment":{"attachmentId":"sha256:$b","name":"报""",
            """告.pdf"}}]}}""" + "\n")
        val second = log("two",
            """{"type":"tool/result","seq":0,"data":{"message":{"content":[{"type":"tool-result","content":[{"type":"image","attachment":{"attachmentId":"sha256:$a"}}]}]}}}""" + "\n")
        log("other", """{"type":"user/message","seq":0,"data":{"content":[{"type":"image","attachment":{"attachmentId":"sha256:$excluded"}}]}}""" + "\n")
        val refs = SelectedAttachments.collect(listOf(first, second), runtime, home)
        assertEquals(mapOf("attachments/v1/file-objects/09/$b" to "one:2",
            "attachments/v1/files/09/$b/报告.pdf" to "one:2", "attachments/v1/objects/af/$a" to "two:2"), refs)
        val link = home.resolve("link.jsonl")
        Files.createSymbolicLink(link.toPath(), first.toPath())
        assertThrows(IOException::class.java) { SelectedAttachments.collect(listOf(link), runtime, home) }
        second.writeBytes(second.readBytes().dropLast(1).toByteArray())
        assertThrows(IOException::class.java) { SelectedAttachments.collect(listOf(first, second), runtime, home) }
        assertTrue(home.list()!!.none { it.startsWith("dsh-refs-") })
    }
}
