package app.dsh.mobile.engine

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupContinuityTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.canonicalFile
    private val home get() = root.resolve("source/files/dsh-home")
    private val log = "sessions/_no-cwd/s/session.v4.jsonl.zstd"
    private val header = """{"version":4,"type":"session","id":"s","isSeeded":false,"createdAt":1,"delegationDepth":0}""" + "\n"
    private val event = """{"type":"turn/start","seq":0,"time":2,"data":{"turn":1}}""" + "\n"
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private fun layout(dir: File = home) = BackupLayout(dir, root.resolve("storage"), null, dir.resolve("workspaces"))
    private fun File.store(bytes: ByteArray) = apply { parentFile!!.mkdirs(); writeBytes(bytes) }
    private fun archive(vararg rows: Pair<String, ByteArray>): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in rows) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    @Test fun firstFrameMustBeExactlyOneHeaderEvenAfterRecoveryConsent() {
        for (recover in listOf(false, true)) {
            val zip = archive("workspaces/early" to byteArrayOf(3), log to testSessionFrame(header + event))
            val error = assertThrows(DataExport.ImportException::class.java) {
                DataExport.importFrom(layout(), zip, node = verificationNode(), cacheDir = root, recoverTail = recover)
            }
            assertEquals("backup_session_invalid:s:1", error.message)
            assertFalse(home.exists())
        }
    }

    @Test fun failedWriteDoesNotOccupyDestinationAndAConcurrentWinnerSurvives() {
        val name = "workspaces/notes.txt"
        val dest = home.resolve(name)
        val body = "complete".toByteArray()
        val file = archive(name to body)
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(name)
            assertThrows(IOException::class.java) {
                RestoreFile.install(zip, entry, dest, null, { true }) {
                    it.write(1)
                    assertFalse(dest.exists())
                    throw IOException("interrupted")
                }
            }
            assertFalse(dest.exists())
            assertTrue(dest.parentFile!!.list()!!.isEmpty())
            assertThrows(IOException::class.java) {
                RestoreFile.install(zip, entry, dest, null, { true }) {
                    it.write(body)
                    dest.writeText("local winner")
                }
            }
            assertEquals("local winner", dest.readText())
        }
        assertTrue(dest.delete())
        assertEquals(1, DataExport.importFrom(layout(), file).workspaceFiles)
        assertArrayEquals(body, dest.readBytes())
    }

    @Test fun exactTornPrefixIsPreservedAndRepairedButACompleteShorterHistoryIsKept() {
        val first = testSessionFrame(header)
        val bytes = first + testSessionFrame(event)
        val alias = "attachments/v1/files/ba/$hash/note.txt"
        val zip = archive(log to bytes, alias to "abc".toByteArray())
        val dest = home.resolve(log).store(bytes.copyOf(first.size + 4))
        val attachment = home.resolve(alias).store("a".toByteArray())
        fun restore() = DataExport.importFrom(layout(), zip, node = verificationNode(), cacheDir = root)
        val fixed = restore()
        assertEquals(1, fixed.sessionFiles)
        assertEquals(1, fixed.attachmentFiles)
        assertArrayEquals(bytes, dest.readBytes())
        assertEquals("abc", attachment.readText())
        assertEquals(2, home.walkTopDown().count { it.name.startsWith(".dsh-prior-") })
        assertEquals(2, restore().overwritten)
        dest.writeBytes(first)
        assertEquals(2, restore().overwritten)
        assertArrayEquals(first, dest.readBytes())
    }

    @Test fun customStorageSupersedesStaleDefaultAndArchiveNeverChoosesTheDestination() {
        val json = """{"unit":{"name":"workspace","version":2},"global":{"workspaceIds":[]},"tables":{"workspaces":{}}}"""
        home.resolve(BackupLayout.REGISTRY).store("stale".toByteArray())
        home.resolve(BackupStorage.MARKER).store("""{"version":1,"path":"custom/path"}""".toByteArray())
        val src = layout()
        assertEquals(home.resolve("custom/path/workspace.json"), src.registry)
        assertThrows(IOException::class.java) { DataExport.workspaceChoices(src) }
        src.registry.store(json.toByteArray())
        val zip = temp.newFile()
        zip.outputStream().use { DataExport.exportTo(src, it, "app", "dsh") }
        ZipFile(zip).use { z ->
            val body = z.getInputStream(z.getEntry(BackupLayout.REGISTRY)).bufferedReader().use { it.readText() }
            assertEquals(json, body)
            assertNull(z.getEntry(BackupStorage.MARKER))
        }
        val target = root.resolve("target/files/dsh-home")
        target.resolve(BackupStorage.MARKER).store("""{"version":1,"path":"another"}""".toByteArray())
        assertTrue(DataExport.importFrom(layout(target), zip).registryChanged)
        assertTrue(target.resolve("another/workspace.json").isFile)
        assertFalse(target.resolve(BackupLayout.REGISTRY).exists())
        assertEquals("stale", home.resolve(BackupLayout.REGISTRY).readText())
    }

    @Test fun badStorageLocationsDoNotFallBackToDefault() {
        val marker = home.resolve(BackupStorage.MARKER)
        home.mkdirs()
        Files.createSymbolicLink(home.resolve("alias").toPath(), root.toPath())
        for (path in listOf("../elsewhere", "profiles/web", "sessions", "/external", "alias/child")) {
            marker.writeText(JSONObject().put("version", 1).put("path", path).toString())
            assertThrows(IOException::class.java) { layout().registry }
        }
        marker.writeText("""{"version":1,"path":null}""")
        assertThrows(IOException::class.java) { layout().registry }
    }

    @Test fun selectedParentsIncludeNestedChildrenAndTheirAttachmentsButNoSiblingProject() {
        val node = verificationNode()
        val src = layout()
        val native = home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("a").apply { mkdirs() }
        val b = native.resolve("b").apply { mkdirs() }
        src.registry.parentFile!!.mkdirs()
        src.registry.writeText("""{"unit":{"name":"workspace","version":2},"global":{"workspaceIds":["a","b"],"initialized":true},
          "tables":{"workspaces":{
          "a":{"title":"A","path":${JSONObject.quote(a.path)},"createdAt":"c","updatedAt":"u","sessionIds":["parent"]},
          "b":{"title":"B","path":${JSONObject.quote(b.path)},"createdAt":"c","updatedAt":"u","sessionIds":["other"]}}}}""")
        fun catalog(id: String) = """{"type":"subagent/catalog","seq":0,"time":2,"data":{"version":3,"childId":"$id","childCreatedAt":1,"mode":"continuable","label":"task","name":"task"}}"""
        fun save(id: String, parent: String?, row: String) {
            val h = JSONObject(header).put("id", id)
            if (parent != null) h.put("origin", "subagent").put("parentSession", parent).put("delegationDepth", 1)
            home.resolve(log.replace("/s/", "/$id/")).store(testSessionFrame("$h\n") + testSessionFrame("$row\n"))
        }
        save("parent", null, catalog("child"))
        save("child", "parent", catalog("grandchild"))
        save("grandchild", "child", """{"type":"user/message","seq":0,"data":{"content":[{"type":"file","attachment":{"name":"doc.txt","attachmentId":"sha256:$hash"}}]}}""")
        save("other", null, event.trim())
        save("orphan", "parent", event.trim())
        val alias = "attachments/v1/files/ba/$hash/doc.txt"
        home.resolve(alias).store("abc".toByteArray())
        home.resolve("attachments/v1/file-objects/ba/$hash").store("abc".toByteArray())
        val selected = WorkspaceExportRequest(setOf(a.path), DataExport.workspaceChoices(src).map { it.id }.toSet(), false)
        fun export() = temp.newFile().also { zip ->
            zip.outputStream().use { DataExport.exportTo(src, it, "app", "engine", request = selected, node = node, cacheDir = root) }
        }
        val zip = export()
        ZipFile(zip).use { z ->
            for (id in listOf("parent", "child", "grandchild")) assertNotNull(z.getEntry(log.replace("/s/", "/$id/")))
            for (id in listOf("other", "orphan")) assertNull(z.getEntry(log.replace("/s/", "/$id/")))
            assertNotNull(z.getEntry(alias))
        }
        save("child", "other", catalog("grandchild"))
        assertThrows(DataExport.ExportException::class.java) { export() }
    }
}
