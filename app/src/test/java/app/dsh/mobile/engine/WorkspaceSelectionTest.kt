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
}
