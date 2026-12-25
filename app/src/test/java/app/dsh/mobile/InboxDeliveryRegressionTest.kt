package app.dsh.mobile

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class InboxDeliveryRegressionTest {
    @Test fun acknowledgementKeepsLaterShares() {
        assertEquals(listOf("c"), remainingInbox(listOf("a", "b", "c"), listOf("a", "b")))
        assertEquals(listOf("b"), remainingInbox(listOf("b"), listOf("a")))
        assertTrue(remainingInbox(listOf("a"), listOf("a")).isEmpty())
    }

    @Test fun lostReceiptNeverRebindsAShareAfterSwitchingChat() {
        val a = InboxEntry("/a")
        val b = InboxEntry("/b")
        val first = bindInbox(listOf(a, b), setOf(a.id), "chat-a")
        assertEquals(listOf("chat-a", null), first.map { it.owner })
        val next = bindInbox(first, setOf(a.id, b.id), "chat-b")
        assertEquals(listOf("chat-a", "chat-b"), next.map { it.owner })
        val replaced = InboxEntry("/a")
        assertNull(bindInbox(listOf(replaced), setOf(a.id), "chat-a").single().owner)
    }

    @Test fun payloadsNeverUseQueueNames() {
        assertEquals("memo.pdf", webInboxFileName("memo.pdf"))
        for (name in listOf("pending.json", "pending.json.tmp")) {
            assertNotEquals(name, webInboxFileName(name))
        }
    }

    @Test fun repeatedLongNamesKeepTheirExtensionAndContents() {
        val dir = Files.createTempDirectory("inbox-name").toFile()
        try {
            for (name in listOf("文".repeat(83) + ".pdf", "📘".repeat(100) + ".txt", "x".repeat(200) + ".csv")) {
                val files = List(3) { n ->
                    reserveWebInboxFile(dir, name, 1720000000000L).apply { writeText(n.toString()) }
                }
                assertEquals(3, files.distinct().size)
                assertEquals(listOf("0", "1", "2"), files.map { it.readText() })
                for (file in files) {
                    assertTrue(file.name.length <= 120)
                    assertTrue(file.name.toByteArray(Charsets.UTF_8).size <= 255)
                    assertTrue(file.name.endsWith("." + name.substringAfterLast('.')))
                    assertFalse(file.name.contains('?'))
                    assertEquals(file.name, String(file.name.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
