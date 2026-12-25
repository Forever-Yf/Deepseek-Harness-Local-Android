package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val home get() = temp.root

    private fun orphan(id: String, cwd: String, environmentId: String? = null) =
        ChatRecovery.Orphan(id, cwd, 1, File(home, id), environmentId)

    private fun add(root: JSONObject, id: String, path: String): JSONObject {
        val now = "2026-12-13T00:00:00Z"
        val row = JSONObject().put("title", "shared").put("sessionIds", JSONArray())
            .put("createdAt", now).put("updatedAt", now)
        WorkspaceRegistrySchema.addDirectory(root, row, path)
        root.getJSONObject("global").getJSONArray("workspaceIds").put(id)
        root.getJSONObject("tables").getJSONObject("workspaces").put(id, row)
        return row
    }

    @Test fun projectionScanReadsV7AndSkipsStandaloneArchivedAndTrashedSessions() {
        fun write(id: String, json: String, slug: String = "slug") {
            home.resolve("sessions/$slug/$id/session.v4.jsonl.zstd").apply {
                parentFile!!.mkdirs()
                writeText("untouched")
            }
            home.resolve("storages/session_projcache/sessions/$id.json").apply {
                parentFile!!.mkdirs()
                writeText(json)
            }
        }
        val json = """{"version":7,"record":{
            "identity":{"formatVersion":4,"createdAt":123,"cwd":"/old"},
            "rows":{"title":{"ver":1,"seq":3,"val":"A Title"},"environment":{"ver":1,"seq":3,"val":{"id":"env-b"}}}
        }}"""
        write("owned", json)
        write("home", json.replace("""{"id":"env-b"}""", "null"))
        write("trashed", json, ".trash-old")
        write("archived", json)
        write("legacy", """{"name":"Earlier","cwd":"/legacy"}""")
        val root = ChatRecovery.newRegistry()
        root.getJSONObject("global").getJSONArray("archivedSessionIds").put("archived")
        home.resolve("storages/workspace.json").writeText(root.toString())
        val scan = ChatRecovery.scan(home)
        assertEquals(setOf("owned", "legacy"), scan.orphans.map { it.sessionId }.toSet())
        val owned = scan.orphans.single { it.sessionId == "owned" }
        assertEquals("/old", owned.cwd)
        assertEquals("env-b", owned.environmentId)
        assertEquals(123L, owned.createdAt)
        val cache = home.resolve("storages/session_projcache/sessions")
        assertEquals("A Title", ChatProjectionMetadata.read(cache, "owned")?.title)
        assertEquals("Earlier", ChatProjectionMetadata.read(cache, "legacy")?.title)
    }

    @Test fun restoredTitleOnlyAndMissingCachesUseLatestLoggedOwnerWithoutPathGuessing() {
        val root = ChatRecovery.newRegistry()
        val external = home.resolve("storage/Documents/dshdata/sessions").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(home.resolve("sessions").toPath(), external.toPath())
        val wrong = add(root, "wrong", "/shared")
        val right = add(root, "right", "/moved")
        val env = right.getString("defaultEnvironmentId")
        home.resolve("storages/workspace.json").apply { parentFile!!.mkdirs(); writeText(root.toString()) }
        val cache = home.resolve("storages/session_projcache/sessions")
        fun write(id: String, owner: String?, title: Boolean) {
            val log = home.resolve("sessions/--shared--/${BackupSessionFormat.segment(id)}/session.v4.jsonl.zstd")
            log.parentFile!!.mkdirs()
            val header = """{"type":"session","version":4,"id":"$id","createdAt":1,"cwd":"/shared","isSeeded":false,"delegationDepth":0}"""
            val events = mutableListOf("""{"type":"turn/start","seq":0,"time":2,"data":{"turn":1}}""")
            if (owner != null) {
                events += """{"type":"environment/change","seq":1,"time":3,"data":{"id":"stale"}}"""
                events += """{"type":"environment/change","seq":2,"time":4,"data":{"id":"$owner"}}"""
            }
            log.writeBytes(testSessionFrame("$header\n") + testSessionFrame(events.joinToString("\n", postfix = "\n")))
            if (title) assertTrue(SessionListCache.put(home, id, """{"version":7,
                "record":{"identity":{"formatVersion":4,"createdAt":1,"cwd":"/shared"},
                "rows":{"title":{"ver":1,"seq":0,"val":"Saved"},
                "environment":{"ver":1,"seq":0,"val":{"id":"untrusted"}}}}}"""))
        }
        write("moved", env, true)
        write("removed", "gone", false)
        write("中文:/测试", env, false)
        write("standalone", null, true)
        val title = cache.resolve("moved.json").readText()
        assertFalse(title.contains("untrusted"))
        assertTrue(ChatRecovery.scan(home).orphans.isEmpty())
        val node = verificationNode()
        val scan = ChatRecovery.scan(home) { logs ->
            SessionListRebuild.inspect(node, home.canonicalFile, home, logs)
        }
        assertEquals(setOf("moved", "removed", "中文:/测试"), scan.orphans.map { it.sessionId }.toSet())
        assertEquals(2, ChatRecovery.attachOrphans(root, scan.orphans) { null })
        assertEquals(setOf("moved", "中文:/测试"), WorkspaceRegistrySchema.ids(right, "sessionIds").toSet())
        home.resolve("storages/workspace.json").writeText(root.toString())
        assertEquals(0, ChatWiper.list(home).ghosts)
        assertEquals(1, ChatWiper.list(home).items.count { it.sessionId == "中文:/测试" })
        assertEquals(0, wrong.getJSONArray("sessionIds").length())
        assertEquals(title, cache.resolve("moved.json").readText())
        assertFalse(cache.resolve("removed.json").exists())
    }

    @Test fun recoveryUsesEnvironmentOverCwdAndNeverGuessesBetweenSharedPaths() {
        val root = ChatRecovery.newRegistry()
        val a = add(root, "a", "/shared")
        val b = add(root, "b", "/shared")
        val environment = b.getString("defaultEnvironmentId")
        a.getJSONArray("sessionIds").put("already")
        val input = listOf(orphan("old-path", "/old", environment), orphan("ambiguous", "/shared"),
            orphan("already", "/old", environment), orphan("removed", "/shared", "gone"))
        assertEquals(1, ChatRecovery.attachOrphans(root, input) { null })
        assertEquals(0, ChatRecovery.attachOrphans(root, input) { null })
        assertEquals(listOf("already"), WorkspaceRegistrySchema.ids(a, "sessionIds"))
        assertEquals(listOf("old-path"), WorkspaceRegistrySchema.ids(b, "sessionIds"))
        assertEquals(2, root.getJSONObject("tables").getJSONObject("environments").length())
    }

    @Test fun previewsOnlyConfirmedOwnersWithoutEditingRegistry() {
        val root = ChatRecovery.newRegistry()
        val known = add(root, "known", "/shared")
        add(root, "other", "/shared")
        val matching = orphan("good", "/shared", known.getString("defaultEnvironmentId"))
        val removed = orphan("removed", "/shared", "removed-owner")
        val ambiguous = orphan("ambiguous", "/shared")
        val before = root.toString()
        val preview = ChatRecovery.preview(root, listOf(removed, matching, ambiguous)) { null }
        assertEquals(listOf(matching), preview.eligible)
        assertEquals(2, preview.skipped)
        assertEquals(before, root.toString())
        val missing = ChatRecovery.preview(ChatRecovery.newRegistry(), listOf(matching)) { null }
        assertTrue(missing.eligible.isEmpty())
        assertEquals(1, missing.skipped)
    }

    @Test fun changesWhileConfirmingCannotExpandOrRedirectRecovery() {
        val a = orphan("a", "/a", "ea")
        val b = orphan("b", "/b", "eb")
        val c = orphan("c", "/c", "ec")
        val found = listOf(a, b, c)
        val afterStop = listOf(a, b.copy(environmentId = "other"), orphan("new", "/c", "ec"))
        assertEquals(listOf(a), ChatRecovery.stillEligible(found, afterStop))
        assertTrue(ChatRecovery.stillEligible(found, emptyList()).isEmpty())
    }

    @Test fun recoveryAddsDirectoriesInTheExistingRegistryFormat() {
        for (version in listOf(2, 3)) {
            val root = ChatRecovery.newRegistry()
            root.getJSONObject("unit").put("version", version)
            if (version == 2) root.getJSONObject("tables").remove("environments")
            val input = listOf(orphan("first", "/ws"), orphan("second", home.path), orphan("bad", "/ws/../root"))
            assertEquals(2, ChatRecovery.attachOrphans(root, input) { if (it == "/ws") home.path else null })
            val id = WorkspaceRegistrySchema.ids(root.getJSONObject("global"), "workspaceIds").single()
            val row = root.getJSONObject("tables").getJSONObject("workspaces").getJSONObject(id)
            assertEquals(version == 2, row.has("path"))
            assertEquals(version == 3, row.has("defaultEnvironmentId"))
            assertEquals(listOf(home.path), WorkspaceRegistrySchema.paths(root, row))
            assertEquals(listOf("second", "first"), WorkspaceRegistrySchema.ids(row, "sessionIds"))
        }
    }

    @Test fun selfCheckInspectsEveryDirectoryAndAllowsSharedV3Paths() {
        val root = ChatRecovery.newRegistry()
        add(root, "a", home.path)
        val b = add(root, "b", home.path)
        val registry = home.resolve("workspace.json")
        registry.writeText(root.toString())
        fun check() = SelfCheck.checkWorkspaceRegistry(registry) { null }.single()
        assertEquals(SelfCheck.Item.Status.OK, check().status)
        val env = root.getJSONObject("tables").getJSONObject("environments")
            .getJSONObject(b.getString("defaultEnvironmentId"))
        env.getJSONArray("resources").put(JSONObject().put("kind", "dir").put("path", home.resolve("missing").path))
        registry.writeText(root.toString())
        val result = check()
        assertEquals(SelfCheck.Item.Status.WARN, result.status)
        assertTrue(result.detail.contains("1 of 3"))
        assertFalse(result.detail.contains("1 duplicate"))
        assertEquals(root.toString(), registry.readText())
    }
}
