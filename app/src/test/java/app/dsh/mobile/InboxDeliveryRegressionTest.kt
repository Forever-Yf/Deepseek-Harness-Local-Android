package app.dsh.mobile

import org.junit.Assert.*
import org.junit.Test

class InboxDeliveryRegressionTest {
    @Test fun acknowledgementKeepsLaterShares() {
        assertEquals(listOf("c"), remainingInbox(listOf("a", "b", "c"), listOf("a", "b")))
        assertEquals(listOf("b"), remainingInbox(listOf("b"), listOf("a")))
        assertTrue(remainingInbox(listOf("a"), listOf("a")).isEmpty())
    }

    @Test fun payloadsNeverUseQueueNames() {
        assertEquals("memo.pdf", webInboxFileName("memo.pdf"))
        for (name in listOf("pending.json", "pending.json.tmp")) {
            assertNotEquals(name, webInboxFileName(name))
        }
    }
}
