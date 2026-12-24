package app.dsh.mobile.engine

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class WorkspaceSelectionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun newLayout(name: String): BackupLayout {
        val root = tmp.root.canonicalFile.resolve(name)
        val home = root.resolve("files/dsh-home")
        return BackupLayout(home, root.resolve("storage"), null, home.resolve("workspaces"))
    }

    private fun File.save(bytes: ByteArray) {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }

    private fun logPath(dir: File, id: String): String {
        val key = dir.path.trimStart('/').replace('/', '-').replace(Regex("[^A-Za-z0-9._-]")) {
            "~%04X".format(it.value.single().code)
        }
        return "sessions/--${key.take(251)}--/$id/session.v4.jsonl.zstd"
    }

    private fun title(id: String) = "storages/session_projcache/sessions/$id.json"

    private fun session(layout: BackupLayout, dir: File, id: String, digest: String) {
        val path = JSONObject.quote(dir.path)
        val header = """{"type":"session","version":4,"id":"$id","createdAt":1,"cwd":$path,"isSeeded":false,"delegationDepth":0}"""
        val event = """{"type":"user/message","seq":0,"time":2,"data":{"source":{"kind":"user"},
            "content":[{"type":"file","attachment":{"attachmentId":"sha256:$digest","name":"note.txt"}}]}}""".replace("\n", "")
        layout.home.resolve(logPath(dir, id)).save(testSessionFrame("$header\n") + testSessionFrame("$event\n"))
        assertTrue(SessionListCache.put(layout.home, id, """{"version":7,"record":{
            "identity":{"formatVersion":4,"createdAt":1,"cwd":$path},
            "rows":{"title":{"ver":1,"seq":0,"val":"Title $id"}}}}"""))
    }

    private fun checkRegistry(text: String, child: File) {
        val root = JSONObject(text)
        val global = root.getJSONObject("global")
        assertEquals("""["child"]""", global.getJSONArray("workspaceIds").toString())
        assertEquals("""["keep1"]""", global.getJSONArray("pinnedSessionIds").toString())
        assertEquals("""["keep2"]""", global.getJSONArray("archivedSessionIds").toString())
        assertFalse(global.has("defaultWorkspaceId"))
        val rows = root.getJSONObject("tables").getJSONObject("workspaces")
        assertEquals(1, rows.length())
        val row = rows.getJSONObject("child")
        assertEquals(child.path, row.getString("path"))
        assertEquals("""["keep1","keep2"]""", row.getJSONArray("sessionIds").toString())
    }

    @Test fun nestedPrivateProjectRestoresAloneWithItsOwnConversationsTitlesAndAttachments() {
        val node = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .map { File(it, "node") }.firstOrNull { it.canExecute() }
        assumeTrue("requires a host Node runtime", node != null)
        val runtime = requireNotNull(node).canonicalFile
        val version = ProcessBuilder(runtime.path, "-p", "process.versions.node").start()
            .inputStream.bufferedReader().use { it.readLine() }.split('.').map { it.toInt() }
        assumeTrue("requires multi-frame Zstd", version[0] > 24 || version[0] == 24 && version[1] >= 24)

        val layout = newLayout("source")
        val destination = newLayout("restored")
        val parent = layout.home.parentFile!!.resolve("native-workspaces/parent")
        val child = parent.resolve("child")
        child.mkdirs()
        parent.resolve("private.txt").writeText("excluded")
        child.resolve("readme.txt").writeText("included")
        layout.registry.parentFile!!.mkdirs()
        layout.registry.writeText("""{"unit":{"name":"workspace","version":2},
            "global":{"initialized":true,"workspaceIds":["parent","child"],"defaultWorkspaceId":"parent",
                "pinnedSessionIds":["skip1","keep1"],"archivedSessionIds":["keep2","skip2"]},
            "tables":{"workspaces":{
                "parent":{"title":"Parent","path":${JSONObject.quote(parent.path)},"createdAt":"c","updatedAt":"u","sessionIds":["skip1","skip2"]},
                "child":{"title":"Child","path":${JSONObject.quote(child.path)},"createdAt":"c","updatedAt":"u","sessionIds":["keep1","keep2"]}}}}""")
        val keep = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val skip = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        val selectedFiles = listOf("attachments/v1/file-objects/ba/$keep", "attachments/v1/files/ba/$keep/note.txt")
        val otherFiles = listOf("attachments/v1/file-objects/2c/$skip", "attachments/v1/files/2c/$skip/note.txt")
        val alias = "attachments/v1/files/ba/$keep/other-project.txt"
        layout.home.resolve(alias).save("abc".toByteArray())
        for (name in selectedFiles) layout.home.resolve(name).save("abc".toByteArray())
        for (name in otherFiles) layout.home.resolve(name).save("hello".toByteArray())
        for (id in listOf("keep1", "keep2")) session(layout, child, id, keep)
        for (id in listOf("skip1", "skip2")) session(layout, parent, id, skip)

        val choices = DataExport.workspaceChoices(layout).map { it.id }.toSet()
        assertEquals(setOf(parent.path, child.path), choices)
        val zip = tmp.newFile()
        val summary = zip.outputStream().use { out ->
            DataExport.exportTo(layout, out, "app", "engine",
                request = WorkspaceExportRequest(setOf(child.path), choices, false),
                node = runtime, cacheDir = tmp.root)
        }
        assertEquals(2, summary.sessionFiles)
        assertEquals(2, summary.titleFiles)
        assertEquals(2, summary.attachmentFiles)
        assertEquals(1, summary.workspaceFiles)
        ZipFile(zip).use { z ->
            val names = z.entries().asSequence().map { it.name }.toSet()
            // The private-project key must encode "child", not its deselected ancestor.
            assertTrue("workspace-projects/private/Y2hpbGQ/readme.txt" in names)
            assertFalse(names.any { it.endsWith("/private.txt") || "skip1" in it || "skip2" in it })
            assertTrue(names.containsAll(selectedFiles))
            assertFalse(alias in names)
            assertTrue(otherFiles.none { it in names })
            for (id in listOf("keep1", "keep2")) {
                assertTrue(logPath(child, id) in names)
                assertTrue(title(id) in names)
            }
            val registry = z.getInputStream(z.getEntry(BackupLayout.REGISTRY)).bufferedReader().use { it.readText() }
            checkRegistry(registry, child)
        }

        val result = DataExport.importFrom(destination, zip, node = runtime, cacheDir = tmp.root)
        assertTrue(result.skipped.isEmpty())
        assertEquals(2, result.sessionFiles)
        assertEquals(2, result.titleFiles)
        assertEquals(2, result.attachmentFiles)
        val moved = destination.home.parentFile!!.resolve("native-workspaces/parent/child")
        checkRegistry(destination.registry.readText(), moved)
        assertEquals("included", moved.resolve("readme.txt").readText())
        assertFalse(moved.parentFile!!.resolve("private.txt").exists())
        for (id in listOf("keep1", "keep2")) {
            assertTrue(destination.home.resolve(logPath(moved, id)).isFile)
            assertTrue(destination.home.resolve(title(id)).readText().contains("Title $id"))
        }
        for (name in selectedFiles) assertEquals("abc", destination.home.resolve(name).readText())
        for (name in otherFiles) assertFalse(destination.home.resolve(name).exists())
    }

    private fun v3(a: File, b: File, c: File): String = """{
        "unit":{"name":"workspace","version":3},
        "global":{"initialized":true,"workspaceIds":["first","second"],"defaultWorkspaceId":"second",
            "archivedSessionIds":["other"],"pinnedSessionIds":["saved"]},
        "tables":{"workspaces":{
            "first":{"title":"First","defaultEnvironmentId":"env-a","createdAt":"c","updatedAt":"u","sessionIds":["saved"]},
            "second":{"title":"Second","defaultEnvironmentId":"env-b","createdAt":"c","updatedAt":"u","sessionIds":["other"]}},
        "environments":{
            "env-a":{"createdAt":"c","updatedAt":"u","resources":[
                {"kind":"dir","path":${JSONObject.quote(a.path)}},{"kind":"dir","path":${JSONObject.quote(b.path)}}]},
            "env-b":{"createdAt":"c","updatedAt":"u","resources":[
                {"kind":"dir","path":${JSONObject.quote(a.path)}},{"kind":"dir","path":${JSONObject.quote(c.path)}}]}
        }}}"""

    @Test fun v3PickerGroupsResourcesAndKeepsSessionOnItsOriginalDirectory() {
        val node = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .map { File(it, "node") }.firstOrNull { it.canExecute() }
        assumeTrue("requires a host Node runtime", node != null)
        val layout = newLayout("old")
        val restored = newLayout("new")
        val native = layout.home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("same")
        val b = native.resolve("other/child")
        val c = native.resolve("other")
        a.resolve("one.txt").save("1".toByteArray())
        b.resolve("two.txt").save("2".toByteArray())
        c.resolve("excluded.txt").save("3".toByteArray())
        layout.registry.save(v3(a, b, c).toByteArray())
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        layout.home.resolve("attachments/v1/file-objects/ba/$digest").save("abc".toByteArray())
        val alias = layout.home.resolve("attachments/v1/files/ba/$digest/note.txt")
        session(layout, b, "saved", digest)
        session(layout, a, "other", digest)
        val choices = DataExport.workspaceChoices(layout)
        assertEquals(2, choices.size)
        val first = choices.single { it.label == "First" }
        assertEquals(listOf(a.path, b.path), first.path.lines())
        val request = WorkspaceExportRequest(setOf(first.id), choices.map { it.id }.toSet(), false)
        for (scope in listOf(request, null)) {
            val failure = assertThrows(DataExport.ExportException::class.java) {
                DataExport.exportTo(layout, java.io.ByteArrayOutputStream(), "app", "engine",
                    request = scope, node = node, cacheDir = tmp.root)
            }
            assertTrue(failure.message, failure.message.orEmpty().startsWith("backup_attachment_alias:"))
        }
        alias.save("abc".toByteArray())
        val zip = tmp.newFile()
        val summary = zip.outputStream().use {
            DataExport.exportTo(layout, it, "app", "engine", request = request, node = node, cacheDir = tmp.root)
        }
        assertEquals(2, summary.workspaceFiles)
        assertEquals(1, summary.sessionFiles)
        ZipFile(zip).use { archive ->
            val names = archive.entries().asSequence().map { it.name }.toList()
            assertEquals(1, names.count { it.endsWith("/one.txt") })
            assertFalse(names.any { it.endsWith("/excluded.txt") || "/other/session." in it })
        }
        val target = restored.home.parentFile!!.resolve("native-workspaces")
        repeat(2) {
            DataExport.importFrom(restored, zip, node = node, cacheDir = tmp.root)
            val doc = JSONObject(restored.registry.readText())
            WorkspaceRegistrySchema.validate(doc)
            val tables = doc.getJSONObject("tables")
            assertEquals(setOf("env-a"), tables.getJSONObject("environments").keys().asSequence().toSet())
            val workspaces = tables.getJSONObject("workspaces")
            assertEquals(1, workspaces.length())
            assertEquals(listOf(target.resolve("same").path, target.resolve("other/child").path),
                WorkspaceRegistrySchema.paths(doc, workspaces.getJSONObject("first")))
            assertEquals("1", target.resolve("same/one.txt").readText())
            assertEquals("2", target.resolve("other/child/two.txt").readText())
            assertFalse(target.resolve("other/excluded.txt").exists())
            assertTrue(restored.home.resolve(logPath(target.resolve("other/child"), "saved")).isFile)
            assertTrue(restored.home.resolve(title("saved")).readText().contains("Title saved"))
            assertFalse(restored.home.resolve(title("other")).exists())
        }
        // A resource reorder between the dialog and the system file picker invalidates the request.
        layout.registry.writeText(v3(b, a, c))
        assertThrows(java.io.IOException::class.java) {
            DataExport.exportTo(layout, java.io.ByteArrayOutputStream(), "app", "engine", request = request)
        }
    }

    @Test fun v3ExpiredSecondaryGrantIsCheckedOnlyForItsWorkspace() {
        val base = newLayout("grants")
        val a = base.home.parentFile!!.resolve("native-workspaces/common").apply { mkdirs() }
        val b = tmp.root.canonicalFile.resolve("storage/Documents/revoked")
        val c = a.resolve("project").apply { mkdirs() }
        val layout = BackupLayout(base.home, tmp.root.resolve("storage"), null, base.workspaces,
            BackupWorkspaceGrants(expired = setOf(b.path)))
        layout.registry.save(v3(a, b, c).toByteArray())
        val choices = DataExport.workspaceChoices(layout).associateBy { it.label }
        val registry = layout.registry.readText()
        assertThrows(java.io.IOException::class.java) { layout.exportRoots(registry) }
        assertThrows(java.io.IOException::class.java) {
            layout.exportRoots(registry, setOf(choices.getValue("First").id))
        }
        layout.exportRoots(registry, setOf(choices.getValue("Second").id))
    }

    @Test fun missingOrUngrantableV3DirectoryIsVisibleAndBlocksOnlySelectedRows() {
        val layout = newLayout("no-grant")
        val native = layout.home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("common").apply { mkdirs() }
        val c = native.resolve("accessible").apply { mkdirs() }
        val b = tmp.root.resolve("storage/Documents/secondary")
        b.resolve("ungranted").save(byteArrayOf(1))
        layout.registry.save(v3(a, b, c).toByteArray())
        val choices = DataExport.workspaceChoices(layout).associateBy { it.label }
        assertEquals(listOf(b.path), choices.getValue("First").unavailable)
        assertTrue(choices.getValue("First").path.contains(b.path))
        val ids = choices.values.map { it.id }.toSet()
        fun export(request: WorkspaceExportRequest?) = DataExport.exportTo(layout,
            java.io.ByteArrayOutputStream(), "test", "test", request = request)
        assertThrows(java.io.IOException::class.java) { export(null) }
        assertThrows(java.io.IOException::class.java) { export(WorkspaceExportRequest(ids, ids, true)) }
        assertEquals(0, export(WorkspaceExportRequest(setOf(choices.getValue("Second").id), ids, true)).workspaceFiles)
    }

    @Test fun directoryDisappearingAfterPickerOrDuringWritePreventsSuccess() {
        val layout = newLayout("disappearing")
        val native = layout.home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("main").apply { mkdirs() }
        val b = native.resolve("secondary").apply { mkdirs() }
        val c = native.resolve("third").apply { mkdirs() }
        layout.registry.save(v3(a, b, c).toByteArray())
        val ids = DataExport.workspaceChoices(layout).map { it.id }.toSet()
        val request = WorkspaceExportRequest(ids, ids, true)
        fun export() = DataExport.exportTo(layout, java.io.ByteArrayOutputStream(), "test", "test",
            request = request, onProgress = { done, _ -> if (done == 0) assertTrue(b.delete()) })
        assertThrows(java.io.IOException::class.java) { export() }
        assertThrows(java.io.IOException::class.java) { export() }
    }

    @Test fun fullExportRejectsNewMembershipAndLateLogChanges() {
        val layout = newLayout("concurrent")
        val native = layout.home.parentFile!!.resolve("native-workspaces")
        val a = native.resolve("main").apply { mkdirs() }
        val b = native.resolve("secondary").apply { mkdirs() }
        val c = native.resolve("third").apply { mkdirs() }
        val registry = v3(a, b, c)
        layout.registry.save(registry.toByteArray())
        val log = layout.home.resolve(logPath(a, "saved"))
        log.save(testSessionFrame("""{"type":"session","version":4,"id":"saved","createdAt":1,"isSeeded":false,"delegationDepth":0,"cwd":${JSONObject.quote(a.path)}}""" + "\n"))
        for (change in listOf("membership", "log")) {
            layout.registry.writeText(registry)
            assertThrows(DataExport.ExportException::class.java) {
                DataExport.exportTo(layout, java.io.ByteArrayOutputStream(), "app", "engine",
                    node = verificationNode(), cacheDir = tmp.root, onProgress = { done, total ->
                        if (change == "membership" && done == 0) {
                            layout.registry.writeText(registry.replace("[\"saved\"]", "[\"saved\",\"new\"]"))
                        } else if (change == "log" && done == total) {
                            log.appendBytes(testSessionFrame("updated"))
                        }
                    })
            }
        }
    }
}
