package app.dsh.mobile

import io.flutter.plugin.common.MethodCall
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** One private, atomically published record per explicitly queued local message. */
internal object NativePromptOutbox {
    private val ticket = Regex("native-q-[0-9]{1,20}")

    @Synchronized
    fun run(root: File, call: MethodCall): Any {
        val session = requireNotNull(call.argument<String>("sessionId"))
        val domain = requireNotNull(call.argument<String>("domain"))
        require(session.isNotBlank() && session.length <= 256)
        val key = UUID.nameUUIDFromBytes("${domain.length}:$domain$session".toByteArray())
        val directory = File(root, "native-outbox/$key")
        val action = call.argument<String>("action")
        if (action == "list") {
            if (!directory.exists()) return emptyList<String>()
            val entries = checkNotNull(directory.listFiles())
            // The writer holds this same lock. Only interrupted writes remain.
            entries.filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
            return entries.filter { it.isFile && ticket.matches(it.name) }.map { it.name }.sorted()
        }
        val id = requireNotNull(call.argument<String>("id"))
        require(ticket.matches(id))
        val file = File(directory, id)
        return when (action) {
            "read" -> file.readBytes()
            "save" -> {
                val payload = requireNotNull(call.argument<ByteArray>("payload"))
                check(directory.isDirectory || directory.mkdirs())
                check(!file.exists())
                val tmp = File.createTempFile("pending-", ".tmp", directory)
                try {
                    tmp.outputStream().use {
                        it.write(payload)
                        it.fd.sync()
                    }
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    true
                } finally {
                    tmp.delete()
                }
            }
            "remove" -> {
                // If interrupted here, the queue record still holds all bytes.
                // A receipt retry reuses its id, including across process death.
                val shared = File(root, "shared-drafts")
                for (attachment in call.argument<List<String>>("shared").orEmpty()) {
                    SharedDraftFiles.remove(shared, session, attachment)
                }
                Files.deleteIfExists(file.toPath())
                true
            }
            else -> error("Unknown outbox operation")
        }
    }
}
