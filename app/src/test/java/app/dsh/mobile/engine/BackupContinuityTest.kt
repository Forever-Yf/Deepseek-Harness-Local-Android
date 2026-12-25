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

    @Test fun rejectUnrelatedZipButKeepLegacyAndIdempotentRestores() {
        for (zip in listOf(archive(), archive("notes.txt" to "notes".toByteArray()),
            archive("manifest.json" to "{}".toByteArray()))) {
            val preflight = assertThrows(DataExport.ImportException::class.java) { DataExport.preflightContainer(zip) }
            assertEquals("backup_no_content", preflight.message)
            val error = assertThrows(DataExport.ImportException::class.java) { DataExport.importFrom(layout(), zip) }
            assertEquals("backup_no_content", error.message)
            assertFalse(home.exists())
        }
        val legacy = archive("workspaces/a.txt" to byteArrayOf(1))
        DataExport.preflightContainer(legacy)
        DataExport.preflightContainer(archive("sessions/old" to byteArrayOf(1)))
        DataExport.preflightContainer(archive("workspaces/empty/" to byteArrayOf()))
        DataExport.preflightContainer(archive(BackupLayout.REGISTRY to "{}".toByteArray()))
        assertEquals(1, DataExport.importFrom(layout(), legacy).workspaceFiles)
        DataExport.preflightContainer(legacy)
        assertEquals(1, DataExport.importFrom(layout(), legacy).overwritten)
    }

    @Test fun flatSessionLogsFailAtExportWithoutAffectingWorkspaceDocuments() {
        val document = home.resolve("workspaces/project/file.jsonl").store("document".toByteArray())
        for (name in listOf("legacy.jsonl", "legacy.jsonl.zstd", "s/session.v4.jsonl")) {
            val file = home.resolve("sessions/project/$name").store("history".toByteArray())
            val error = assertThrows(DataExport.ExportException::class.java) {
                temp.newFile().outputStream().use { DataExport.exportTo(layout(), it, "test", "test") }
            }
            assertEquals("backup_flat_log", error.message)
            assertEquals("history", file.readText())
            assertTrue(file.delete())
        }
        assertEquals(1, temp.newFile().outputStream().use { DataExport.exportTo(layout(), it, "test", "test") }.workspaceFiles)
        assertEquals("document", document.readText())
    }

    @Test fun selectedSessionIdentityUsesCanonicalUtf16FoldersOnly() {
        val ids = linkedMapOf(
            "session:abc" to "session~003Aabc", "中文" to "~4E2D~6587", "x/y" to "x~002Fy",
            "." to "~002E", ".." to "~002E~002E", "😀" to "~D83D~DE00", "~" to "~007E", "a.b" to "a.b",
        )
        val selected = WorkspaceSelection.Snapshot(null, ids.keys, emptyMap())
        for ((id, folder) in ids) {
            assertEquals(folder, BackupSessionFormat.segment(id))
            assertTrue(selected.includeSession("--test--/$folder/session.v4.jsonl.zstd"))
            val move = SessionHeaderMove.Move(id, "/old", "/new")
            val path = "sessions/--old--/$folder/session.v4.jsonl.zstd"
            val sessions = BackupSessionPaths(mapOf(id to move))
            sessions.index(setOf(path))
            assertEquals(move, sessions.move(path))
            assertEquals(path.replace("--old--", "--new--"), sessions.destination(path))
        }
        assertFalse(selected.includeSession("--test--/session~003aabc/session.v4.jsonl.zstd"))
        assertFalse(selected.includeSession("--test--/other/session.v4.jsonl.zstd"))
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

    @Test fun repairedLogCanBeExportedWithItsMatchingCheckpointButNeverRelabelsLocalEdits() {
        val path = "storages/session_projcache/sessions/s.json"
        val checkpoint = """{"version":7,"record":{"identity":{"formatVersion":4,"createdAt":1,"isSeeded":false,"inheritedEventCount":0},"rows":{"title":{"ver":1,"seq":0,"val":"original"},"sessionListMetadata":{"ver":1,"seq":0,"val":{"blank":false,"lastPromptAt":2}}}}}"""
        val first = testSessionFrame(header)
        val bytes = first + testSessionFrame(event)
        val backup = archive(log to bytes, path to checkpoint.toByteArray())
        val record = home.resolve(path)
        val dest = home.resolve(log)
        fun export() = SessionListCache.export(home, sequenceOf(log to dest))
        fun repair(old: String) {
            dest.store(bytes.copyOf(first.size + 4))
            record.store(old.toByteArray())
            assertTrue(record.setLastModified(1_700_000_000_000L))
            assertFalse(export().containsKey(path))
            val result = DataExport.importFrom(layout(), backup, node = verificationNode(), cacheDir = root)
            assertEquals(1, result.sessionFiles)
            assertArrayEquals(bytes, dest.readBytes())
            assertEquals(old, record.readText())
        }
        repair(checkpoint)
        assertTrue(export().containsKey(path))
        repair(checkpoint.replace("original", "local edit"))
        assertFalse(export().containsKey(path))
        repair(checkpoint.replace("lastPromptAt\":2", "lastPromptAt\":3"))
        assertFalse(export().containsKey(path))
        // A partial recovery may keep bytes that differ from the original log.
        record.writeText(checkpoint)
        assertTrue(record.setLastModified(1_700_000_000_000L))
        ZipFile(backup).use { SessionListCache.restore(home, it, mapOf(log to dest), emptySet()) }
        assertFalse(export().containsKey(path))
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

    @Test fun selectedParentsIncludeNestedChildrenAndTheirAttachmentsButNoSiblingProject() =
        verifySelection("parent", "child")

    @Test fun selectedEscapedParentsAndChildrenKeepAttachmentsAndExcludeUnrelatedHistory() =
        verifySelection("session:abc", "中文")

    @Test fun fullExportSkipsWorkspaceDependenciesButKeepsLogsWithTheSameName() {
        val node = verificationNode()
        val name = log.replace("/s/", "/node_modules/")
        val json = JSONObject(header).put("id", "node_modules")
        val original = testSessionFrame("$json\n") + testSessionFrame(event)
        home.resolve(name).store(original)
        home.resolve("workspaces/project/readme").store("keep".toByteArray())
        home.resolve("workspaces/project/node_modules/pkg/index.js").store("skip".toByteArray())
        val zip = temp.newFile()
        val result = zip.outputStream().use { DataExport.exportTo(layout(), it, "test", "test", node = node, cacheDir = root) }
        assertEquals(1, result.workspaceFiles)
        ZipFile(zip).use { z ->
            assertNotNull(z.getEntry("workspaces/project/readme"))
            assertNull(z.getEntry("workspaces/project/node_modules/pkg/index.js"))
            assertArrayEquals(original, z.getInputStream(z.getEntry(name)).use { it.readBytes() })
        }
    }

    @Test fun nodeModulesIsAValidSessionIdInScopedExports() =
        verifySelection("node_modules", "child")

    private fun verifySelection(rootId: String, childId: String) {
        val node = verificationNode()
        val src = layout()
        val native = home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("a").apply { mkdirs() }
        val b = native.resolve("b").apply { mkdirs() }
        src.registry.parentFile!!.mkdirs()
        src.registry.writeText("""{"unit":{"name":"workspace","version":2},"global":{"workspaceIds":["a","b"],"initialized":true},
          "tables":{"workspaces":{
          "a":{"title":"A","path":${JSONObject.quote(a.path)},"createdAt":"c","updatedAt":"u","sessionIds":["$rootId"]},
          "b":{"title":"B","path":${JSONObject.quote(b.path)},"createdAt":"c","updatedAt":"u","sessionIds":["other"]}}}}""")
        fun catalog(id: String) = """{"type":"subagent/catalog","seq":0,"time":2,"data":{"version":3,"childId":"$id","childCreatedAt":1,"mode":"continuable","label":"task","name":"task"}}"""
        fun save(id: String, parent: String?, row: String) {
            val h = JSONObject(header).put("id", id)
            if (parent != null) h.put("origin", "subagent").put("parentSession", parent).put("delegationDepth", 1)
            home.resolve(log.replace("/s/", "/${BackupSessionFormat.segment(id)}/")).store(testSessionFrame("$h\n") + testSessionFrame("$row\n"))
        }
        save(rootId, null, catalog(childId))
        save(childId, rootId, catalog("grandchild"))
        save("grandchild", childId, """{"type":"user/message","seq":0,"data":{"content":[{"type":"file","attachment":{"name":"doc.txt","attachmentId":"sha256:$hash"}}]}}""")
        save("other", null, event.trim())
        save("orphan", rootId, event.trim())
        val alias = "attachments/v1/files/ba/$hash/doc.txt"
        home.resolve(alias).store("abc".toByteArray())
        home.resolve("attachments/v1/file-objects/ba/$hash").store("abc".toByteArray())
        val selected = WorkspaceExportRequest(setOf(a.path), DataExport.workspaceChoices(src).map { it.id }.toSet(), false)
        fun export() = temp.newFile().also { zip ->
            zip.outputStream().use { DataExport.exportTo(src, it, "app", "engine", request = selected, node = node, cacheDir = root) }
        }
        val zip = export()
        ZipFile(zip).use { z ->
            for (id in listOf(rootId, childId, "grandchild")) assertNotNull(z.getEntry(log.replace("/s/", "/${BackupSessionFormat.segment(id)}/")))
            for (id in listOf("other", "orphan")) assertNull(z.getEntry(log.replace("/s/", "/${BackupSessionFormat.segment(id)}/")))
            assertNotNull(z.getEntry(alias))
        }
        save(childId, "other", catalog("grandchild"))
        assertThrows(DataExport.ExportException::class.java) { export() }
    }
}
