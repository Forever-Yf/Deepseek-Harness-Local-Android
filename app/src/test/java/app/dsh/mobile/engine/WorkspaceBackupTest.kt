package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile

class WorkspaceBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val home get() = tmp.root.resolve("files/dsh-home")
    private val native get() = home.parentFile.resolve("native-workspaces")
    private val storage get() = tmp.root.resolve("sdcard")
    private val legacy get() = home.resolve("workspaces")
    private val downloads get() = storage.resolve(BackupLayout.DOWNLOAD)
    private val default get() = downloads.resolve(BackupLayout.DEFAULT)
    private fun plan(vararg granted: File) = WorkspaceBackup(home, storage, legacy, granted.map { it.path }.toSet())
    private fun File.dir() = apply { mkdirs() }

    private fun registry(vararg paths: Pair<String, File>): String {
        val table = JSONObject()
        for ((id, dir) in paths) {
            table.put(id, JSONObject().put("title", id).put("path", dir.path).put("createdAt", "c")
                .put("updatedAt", "u").put("sessionIds", JSONArray()))
        }
        return JSONObject().put("tables", JSONObject().put("workspaces", table))
            .put("global", JSONObject().put("workspaceIds", JSONArray(paths.map { it.first }))).toString()
    }

    private fun String?.path(id: String) = JSONObject(requireNotNull(this)).getJSONObject("tables")
        .getJSONObject("workspaces").getJSONObject(id).getString("path")

    @Test fun privateAndNestedProjectsMoveTogetherWithoutPackingSiblingDirectories() {
        val src = native.resolve("原生 项目").dir()
        val nested = src.resolve("nested/empty").dir()
        native.resolve("unregistered").dir()
        val text = registry("nested" to nested, "outer" to src, "alias" to src)
        val roots = plan().exportRoots(text, false)
        assertEquals(listOf(src), roots.values.toList())
        val prefix = roots.keys.single() + "/"
        val other = tmp.root.resolve("other/files")
        val newHome = other.resolve("dsh-home")
        val moved = WorkspaceBackup(newHome, storage, newHome.resolve("workspaces"), emptySet())
            .restore(null, text, sequenceOf(prefix, prefix + "nested/empty/"))
        val expected = other.resolve("native-workspaces/原生 项目")
        assertEquals(expected, moved.resolve(prefix))
        assertEquals(expected.path, moved.registry.path("outer"))
        assertEquals(expected.path, moved.registry.path("alias"))
        assertEquals(expected.resolve("nested/empty").path, moved.registry.path("nested"))
    }

    @Test fun sharedRestoreRequiresLocalGrantAndKeepsProjectsWithTheSameNameDistinct() {
        val a = storage.resolve("Documents/code").dir()
        val b = storage.resolve("Download/DSH MOBILE/deepseek-harness/code").dir()
        val text = registry("a" to a, "b" to b)
        assertTrue(plan().exportRoots(text, false).isEmpty())
        val roots = plan(a, b).exportRoots(text, false)
        val names = roots.keys.map { "$it/" }
        val sameDevice = plan(a, b).restore(text, text, names.asSequence())
        for ((prefix, source) in roots) assertEquals(source, sameDevice.resolve("$prefix/"))
        val restored = plan().restore(text, text, names.asSequence())
        val merged = WorkspaceRegistryMerge.merge(restored.local, restored.registry!!).toString()
        val again = plan().restore(merged, text, names.asSequence())
        assertEquals(2, names.map { restored.resolve(it) }.distinct().size)
        for ((id, dir) in listOf("a" to a, "b" to b)) {
            val prefix = roots.entries.single { it.value == dir }.key + "/"
            val fallback = requireNotNull(restored.resolve(prefix))
            assertTrue(fallback.toPath().startsWith(native.toPath()))
            assertEquals(fallback.path, merged.path(id))
            assertEquals(fallback, again.resolve(prefix))
            fallback.dir()
        }
        assertEquals(2, plan().exportRoots(merged, false).size)
    }

    @Test fun reorderedSharedDirectoriesKeepTheirOriginalPrivateCopies() {
        val a = storage.resolve("Documents/A").dir()
        val b = storage.resolve("Documents/B").dir()
        fun registryOf(vararg dirs: File): String {
            val doc = JSONObject(registry("project" to a))
            val tables = doc.getJSONObject("tables")
            val row = tables.getJSONObject("workspaces").getJSONObject("project")
            row.remove("path")
            row.put("defaultEnvironmentId", "e")
            doc.put("unit", JSONObject().put("name", "workspace").put("version", 3))
            val resources = JSONArray()
            for (dir in dirs) resources.put(JSONObject().put("kind", "dir").put("path", dir.path))
            tables.put("environments", JSONObject().put("e", JSONObject()
                .put("createdAt", "c").put("updatedAt", "u").put("resources", resources)))
            doc.getJSONObject("global").put("initialized", true)
            return doc.toString()
        }
        val source = BackupLayout(home, storage, null, legacy, BackupWorkspaceGrants(setOf(a.path, b.path)))
        val other = tmp.root.canonicalFile.resolve("new/files/dsh-home")
        val target = BackupLayout(other, tmp.root.resolve("new/storage"), null, other.resolve("workspaces"))
        fun transfer(vararg dirs: File) {
            source.registry.parentFile!!.mkdirs()
            source.registry.writeText(registryOf(*dirs))
            val zip = tmp.newFile()
            zip.outputStream().use { DataExport.exportTo(source, it, "app", "engine") }
            DataExport.importFrom(target, zip)
        }
        a.resolve("initial").writeText("A")
        b.resolve("initial").writeText("B")
        transfer(a, b)
        val doc = JSONObject(target.registry.readText())
        val row = doc.getJSONObject("tables").getJSONObject("workspaces").getJSONObject("project")
        val (first, second) = WorkspaceRegistrySchema.paths(doc, row).map(::File)
        assertEquals("A", first.resolve("initial").readText())
        assertEquals("B", second.resolve("initial").readText())
        a.resolve("new-a").writeText("A")
        b.resolve("new-b").writeText("B")
        transfer(b, a)
        assertEquals("A", first.resolve("new-a").readText())
        assertEquals("B", second.resolve("new-b").readText())
        assertFalse(second.resolve("new-a").exists() || first.resolve("new-b").exists())

        // A literal suffix of a shared path can resemble an unrelated local private project.
        val similar = storage.resolve("Documents/files/native-workspaces/unrelated").dir()
        val privateDir = other.parentFile!!.resolve("native-workspaces/unrelated")
        val archive = registryOf(similar)
        val key = plan(similar).exportRoots(archive, false).keys.single() + "/"
        assertThrows(IOException::class.java) {
            target.projects.restore(registryOf(privateDir), archive, sequenceOf(key))
        }

        // A 597 ordinal-only private copy cannot be identified after a reorder.
        target.registry.writeText(registryOf(other.parentFile!!.resolve("native-workspaces/Restored/cHJvamVjdA"),
            other.parentFile!!.resolve("native-workspaces/Restored/cHJvamVjdA.1")))
        val original = target.registry.readText()
        assertThrows(IOException::class.java) { transfer(b, a) }
        assertEquals(original, target.registry.readText())
        assertFalse(other.parentFile!!.resolve("native-workspaces/Restored/cHJvamVjdA").exists())
    }

    @Test fun independentSharedBackupsCannotMergeByPathAnd598CanStillBeUpdated() {
        val dir = storage.resolve("Documents/project").dir()
        val source = BackupLayout(home, storage, null, legacy, BackupWorkspaceGrants(setOf(dir.path)))
        val other = tmp.root.canonicalFile.resolve("receiving/files/dsh-home")
        val target = BackupLayout(other, tmp.root.resolve("receiving/storage"), null, other.resolve("workspaces"))
        fun transfer(id: String, label: String) {
            source.registry.parentFile!!.mkdirs()
            source.registry.writeText(registry(id to dir))
            dir.resolve("readme").writeText(label)
            val note = dir.resolve(label).apply { writeText(id) }
            val zip = tmp.newFile()
            zip.outputStream().use { DataExport.exportTo(source, it, "app", "engine") }
            assertTrue(note.delete())
            val result = DataExport.importFrom(target, zip)
            assertTrue(result.skipped.isEmpty())
        }
        // A signed 598 import used just the path digest. Only the matching owner
        // can keep that destination when it returns, even if it arrives last.
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(dir.path.toByteArray())
        val old = other.parentFile!!.resolve("native-workspaces/Restored/shared." +
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash)).dir()
        old.resolve("readme").writeText("local edit")
        target.registry.parentFile!!.mkdirs()
        target.registry.writeText(registry("old" to old))
        transfer("a", "A")
        transfer("b", "B")
        transfer("old", "legacy")
        transfer("a", "A2")
        val restored = target.registry.readText()
        val first = File(restored.path("a"))
        val second = File(restored.path("b"))
        assertEquals(3, setOf(first, second, old).size)
        assertEquals("A", first.resolve("readme").readText())
        assertEquals("B", second.resolve("readme").readText())
        assertEquals("local edit", old.resolve("readme").readText())
        assertEquals("old", old.resolve("legacy").readText())
        assertEquals("a", first.resolve("A2").readText())
        assertFalse(first.resolve("B").exists() || second.resolve("A").exists() || old.resolve("A").exists())
    }

    @Test fun sharedAliasesStayTogetherAcrossReorderingAndPartialTransfers() {
        val source = storage.resolve("Documents/Project").dir()
        fun transfer(local: String?, vararg ids: String): String {
            val doc = JSONObject(registry(*ids.map { it to source }.toTypedArray()))
            doc.put("unit", JSONObject().put("name", "workspace").put("version", 3))
            doc.getJSONObject("global").put("initialized", true)
            val rows = doc.getJSONObject("tables").getJSONObject("workspaces")
            for (id in ids) {
                val row = rows.getJSONObject(id)
                WorkspaceRegistrySchema.addDirectory(doc, row, source.path)
            }
            val text = doc.toString()
            val prefix = plan(source).exportRoots(text, false).keys.single() + "/"
            val target = if (local == null) plan() else plan(source)
            val mapped = target.restore(local, text, sequenceOf(prefix, prefix + "note"))
            assertNotNull(mapped.resolve(prefix + "note"))
            val result = JSONObject(requireNotNull(mapped.registry))
            // Return the mapped v3 document, including intentional directory aliases.
            assertEquals(ids.size, result.getJSONObject("tables").getJSONObject("workspaces").length())
            return result.toString()
        }
        fun directory(text: String, id: String): String {
            val doc = JSONObject(text)
            val row = doc.getJSONObject("tables").getJSONObject("workspaces").getJSONObject(id)
            return WorkspaceRegistrySchema.paths(doc, row).single()
        }
        val first = transfer(null, "a", "b")
        val alias = directory(first, "b")
        assertEquals(directory(first, "a"), alias)
        assertEquals(alias, directory(transfer(first, "b", "a"), "a"))
        assertEquals(alias, directory(transfer(first, "b"), "b"))
        assertEquals(alias, directory(transfer(first, "new", "b"), "new"))
        assertNotEquals(alias, directory(transfer(first, "c"), "c"))
    }

    @Test fun unrelatedLocalGrantDoesNotCaptureAnotherProjectsFiles() {
        val source = storage.resolve("Documents/Project").dir()
        val text = registry("incoming" to source)
        val prefix = plan(source).exportRoots(text, false).keys.single() + "/"
        val mapped = plan(source).restore(registry("local" to source), text, sequenceOf(prefix))
        val fallback = requireNotNull(mapped.resolve(prefix))
        assertTrue(fallback.toPath().startsWith(native.toPath()))
        assertEquals(fallback.path, mapped.registry.path("incoming"))
        assertEquals(source.path, mapped.local.path("local"))
    }

    @Test fun movedLocalWorkspaceOfTheSameIdReceivesItsFiles() {
        val old = native.resolve("old").dir()
        val local = native.resolve("renamed").dir()
        val incoming = registry("project" to old)
        val prefix = plan().exportRoots(incoming, false).keys.single() + "/"
        val mapped = plan().restore(registry("project" to local), incoming, sequenceOf(prefix))
        assertEquals(local.resolve("note"), mapped.resolve(prefix + "note"))
        assertEquals(local.path, mapped.registry.path("project"))
    }

    @Test fun protectsStorageContainersAndRejectsTraversalUnknownProjectsAndLinks() {
        val rejected = listOf(storage, downloads, storage.resolve("Android/data/app"),
            storage.resolve("download/dsh mobile"), storage.resolve("DOWNLOAD"),
            storage.resolve("Documents"), storage.resolve("Documents/dshdata/sessions"), home.resolve("profiles"))
        val dirs = rejected.mapIndexed { i, file -> i.toString() to file.dir() }
        assertTrue(plan().exportRoots(registry(*dirs.toTypedArray()), false).isEmpty())
        for (entry in dirs) {
            assertThrows(IOException::class.java) { plan(entry.second).exportRoots(registry(entry), false) }
        }
        val project = native.resolve("my-project").dir()
        val text = registry("../../untrusted" to project)
        val prefix = plan().exportRoots(text, false).keys.single() + "/"
        assertFalse(prefix.contains(".."))
        val restored = plan().restore(null, text, sequenceOf(prefix))
        assertNull(plan().restore(null, null, sequenceOf(prefix)).resolve(prefix + "file"))
        assertNull(restored.resolve(prefix.dropLast(1)))
        for (s in listOf("C:/locked", "../secret", "/absolute", "x/../y", "x\\y", "x//y", "x\u0000y")) {
            assertNull(s, restored.resolve(prefix + s))
        }
        val outside = tmp.newFolder()
        assertEquals(project.resolve("dir/file"), restored.resolve(prefix + "dir/file"))
        Files.createSymbolicLink(project.resolve("dir").toPath(), outside.toPath())
        assertNull(restored.resolve(prefix + "dir/file"))
        val broken = native.resolve("broken")
        Files.createSymbolicLink(broken.toPath(), outside.resolve("dangling").toPath())
        assertThrows(IOException::class.java) { plan().exportRoots(registry("bad" to broken), false) }
    }

    @Test fun publicDefaultCanCoexistWithLegacyEvenWithoutARegistry() {
        legacy.resolve("empty").dir()
        default.dir()
        val roots = plan().exportRoots(null, true)
        assertEquals(default, roots.getValue(WorkspaceBackup.PUBLIC.dropLast(1)))
        val restored = plan().restore(null, null, sequenceOf(WorkspaceBackup.PUBLIC))
        assertEquals(default, restored.resolve(WorkspaceBackup.PUBLIC))
        assertNull(restored.registry)
        assertTrue(plan().exportRoots(null, false).isEmpty())
    }

    @Test fun twoDefaultsStayDistinctWhenSharedStorageIsUnavailable() {
        val other = legacy.resolve(BackupLayout.DEFAULT)
        val text = registry("public" to default, "old" to other)
        val names = sequenceOf("workspaces/${BackupLayout.DEFAULT}/note", WorkspaceBackup.PUBLIC + "note")
        val mapped = WorkspaceBackup(home, storage, legacy, emptySet(), publicAvailable = false)
            .restore(null, text, names)
        val publicCopy = requireNotNull(mapped.resolve(WorkspaceBackup.PUBLIC + "note"))
        assertTrue(publicCopy.toPath().startsWith(native.toPath()))
        assertEquals(publicCopy.parent, mapped.registry.path("public"))
        assertEquals(other.path, mapped.registry.path("old"))
    }

    @Test fun expiredGrantBlocksExportOnlyForSelectedWorkspaces() {
        val selected = storage.resolve("Documents/UserProject").dir()
        val layout = BackupLayout(home, storage, null, legacy,
            BackupWorkspaceGrants(expired = setOf(selected.path)))
        assertThrows(IOException::class.java) { layout.exportRoots(registry("shared" to selected)) }
        layout.exportRoots(registry("other" to native.resolve("private").dir()))
    }

    @Test fun olderDefaultArchiveMovesToPublicWithTheRegisteredPath() {
        val src = File("/old/files/dsh-home/workspaces/${BackupLayout.DEFAULT}")
        val text = registry("old" to src)
        val restored = plan().restore(null, text,
            sequenceOf("workspaces/${BackupLayout.DEFAULT}/test.txt"), usePublicDefault = true)
        assertEquals(default.path, restored.registry.path("old"))
    }

    @Test fun sameIdWithAnotherUnapprovedLocalDirectoryFailsBeforeMerging() {
        val source = storage.resolve("Documents/Project").dir()
        val text = registry("p" to source)
        val entry = plan(source).exportRoots(text, false).keys.single() + "/note"
        val local = registry("p" to storage.resolve("Documents/LocalProject").dir())
        assertThrows(IOException::class.java) { plan().restore(local, text, sequenceOf(entry)) }
    }

    @Test fun exportInsideGrantedProjectExcludesOnlyTheOutputZip() {
        val project = storage.resolve("Documents/Project").dir()
        val layout = BackupLayout(home, storage, null, legacy, BackupWorkspaceGrants(setOf(project.path)))
        layout.registry.parentFile.mkdirs()
        layout.registry.writeText(registry("p" to project))
        val zip = project.resolve("backup.zip")
        project.resolve("other").dir().resolve(zip.name).writeText("keep me")
        val summary = zip.outputStream().use {
            DataExport.exportTo(layout, it, "app", "engine", outputFile = zip)
        }
        assertEquals(1, summary.workspaceFiles)
        ZipFile(zip).use { z ->
            val copy = z.entries().asSequence().single { it.name.endsWith("/backup.zip") }
            assertTrue(copy.name.endsWith("/other/backup.zip"))
            assertEquals("keep me", z.getInputStream(copy).bufferedReader().use { it.readText() })
        }
    }

    @Test fun changedWorkspaceDestinationAbortsBeforeRegistryAndTitleWritesAndAllowsRetry() {
        val layout = BackupLayout(home, storage, null, legacy)
        val source = native.resolve("source").dir()
        source.resolve("note").writeText("saved")
        layout.registry.parentFile.mkdirs()
        layout.registry.writeText(registry("p" to source))
        // An unrelated session supplies a real title checkpoint without requiring Node to move a header.
        layout.sessions.resolve("_no-cwd/s").dir().resolve("session.v4.jsonl.zstd").writeBytes(testSessionFrame(
            """{"type":"session","id":"s","version":4,"createdAt":1,"isSeeded":false,"delegationDepth":0}""" + "\n"))
        val title = home.resolve("storages/session_projcache/sessions/s.json")
        assertTrue(SessionListCache.put(home, "s", """{"version":7,"record":{
            "identity":{"formatVersion":4,"createdAt":1},"rows":{"title":{"ver":1,"seq":0,"val":"Saved"}}}}"""))
        val zip = tmp.newFile()
        assertEquals(1, zip.outputStream().use { DataExport.exportTo(layout, it, "app", "engine", node = verificationNode(), cacheDir = tmp.root) }.titleFiles)
        assertTrue(title.delete())

        val a = native.resolve("A").dir()
        val b = native.resolve("B").dir()
        val latest = registry("p" to b)
        layout.registry.writeText(registry("p" to a))
        assertThrows(IOException::class.java) {
            DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root, onProgress = { done, _ ->
                if (done == 1) layout.registry.writeText(latest)
            })
        }
        assertEquals(latest, layout.registry.readText())
        assertFalse(a.resolve("note").exists())
        assertFalse(b.resolve("note").exists())
        assertFalse(title.exists())
        val retry = DataExport.importFrom(layout, zip, node = verificationNode(), cacheDir = tmp.root)
        assertEquals(b.path, layout.registry.readText().path("p"))
        assertEquals("saved", b.resolve("note").readText())
        assertEquals(1, retry.titleFiles)
    }

    @Test fun mixedArchiveRoundTripIncludesAllRootsAndEmptyProjectsOnce() {
        val selected = storage.resolve("Documents/UserProject").dir()
        val privateDir = native.resolve("MyProject").dir()
        val empty = native.resolve("Empty").dir()
        val old = legacy.resolve("old").dir()
        val dirs = listOf(default.dir(), old, privateDir, selected)
        val files = dirs.map { it.resolve("note.txt").apply { writeText(it.name) } }
        val nested = privateDir.resolve("nested").dir()
        selected.resolve("empty").dir()
        downloads.resolve("unrelated.txt").writeText("outside")
        val layout = BackupLayout(home, storage, null, legacy, BackupWorkspaceGrants(setOf(selected.path)),
            publicAvailable = true)
        layout.registry.parentFile.mkdirs()
        layout.registry.writeText(registry("pub" to default, "private" to privateDir, "shared" to selected,
            "old" to old, "sub" to nested, "empty" to empty))
        val zip = tmp.newFile()
        val summary = zip.outputStream().use { DataExport.exportTo(layout, it, "app", "engine") }
        assertEquals(4, summary.workspaceFiles)
        ZipFile(zip).use { z ->
            val entries = z.entries().asSequence().map { it.name }.toList()
            assertEquals(4, entries.count { it.endsWith("/note.txt") })
            assertFalse(entries.any { it.endsWith("unrelated.txt") })
        }
        for (file in files) assertTrue(file.delete())
        assertTrue(empty.delete() && nested.delete() && selected.resolve("empty").delete())
        assertTrue(layout.registry.delete())
        val result = DataExport.importFrom(layout, zip)
        assertEquals(4, result.workspaceFiles)
        assertTrue(result.skipped.isEmpty())
        for (file in files) assertEquals(file.parentFile.name, file.readText())
        assertTrue(empty.isDirectory && nested.isDirectory && selected.resolve("empty").isDirectory)
        files.last().writeText("new content")
        assertEquals(4, DataExport.importFrom(layout, zip).overwritten)
        assertEquals("new content", files.last().readText())
    }
}
