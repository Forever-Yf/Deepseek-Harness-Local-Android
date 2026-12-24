package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkspaceRegistryMergeTest {
    private fun registry(vararg entries: Pair<String, List<String>>): JSONObject {
        val rows = JSONObject()
        for ((id, sessions) in entries) {
            rows.put(id, JSONObject()
                .put("title", id).put("path", "/$id")
                .put("sessionIds", JSONArray(sessions))
                .put("createdAt", "2026-12-16T00:00:00.000Z")
                .put("updatedAt", "2026-12-17T00:00:00.000Z"))
        }
        return JSONObject()
            .put("unit", JSONObject().put("name", "workspace").put("version", 2))
            .put("global", JSONObject().put("initialized", true)
                .put("workspaceIds", JSONArray(entries.map { it.first })))
            .put("tables", JSONObject().put("workspaces", rows))
    }

    private val JSONObject.global get() = getJSONObject("global")
    private val JSONObject.rows get() = getJSONObject("tables").getJSONObject("workspaces")
    private fun JSONObject.ids(field: String) = getJSONArray(field).let { a -> List(a.length(), a::getString) }
    private fun JSONObject.sessions(id: String) = rows.getJSONObject(id).ids("sessionIds")

    @Test fun missingRegistryGetsCompleteUnitAndGlobalState() {
        val backup = registry("project" to listOf("a", "b"))
        backup.global.put("defaultWorkspaceId", "project")
        val result = WorkspaceRegistryMerge.merge(null, backup.toString())
        assertEquals("workspace", result.getJSONObject("unit").getString("name"))
        assertEquals(2, result.getJSONObject("unit").getInt("version"))
        assertTrue(result.global.getBoolean("initialized"))
        assertEquals("project", result.global.getString("defaultWorkspaceId"))
        assertEquals(listOf("a", "b"), result.sessions("project"))
        assertTrue(result.global.ids("archivedSessionIds").isEmpty())
        assertTrue(result.global.ids("pinnedSessionIds").isEmpty())
    }

    @Test fun uninitializedSnapshotUsesDshDefaultsAndKeepsAnyExistingRows() {
        val local = registry("preexisting" to listOf("current")).put("global", JSONObject.NULL)
        val backup = registry("other" to listOf("a", "b"))
        backup.global.put("archivedSessionIds", JSONArray(listOf("a")))
            .put("pinnedSessionIds", JSONArray(listOf("b")))
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        assertTrue(result.global.getBoolean("initialized"))
        assertEquals(listOf("preexisting", "other"), result.global.ids("workspaceIds"))
        assertEquals(listOf("current"), result.sessions("preexisting"))
        assertEquals(listOf("a"), result.global.ids("archivedSessionIds"))
        assertEquals(listOf("b"), result.global.ids("pinnedSessionIds"))
    }

    @Test fun oldAndroidPartialRegistryIsRepairedWithoutDiscardingLocalHistory() {
        val local = registry("project" to listOf("current"))
        local.remove("unit")
        local.global.remove("initialized")
        val backup = registry("project" to listOf("previous"))
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        assertTrue(result.global.getBoolean("initialized"))
        assertEquals("workspace", result.getJSONObject("unit").getString("name"))
        assertEquals(listOf("current", "previous"), result.sessions("project"))
    }

    @Test fun localOwnershipAndOrderingWinOverConflictingOrRepeatedSessions() {
        val local = registry("project" to listOf("current"), "other" to listOf("moved"))
        local.rows.getJSONObject("project").put("title", "Local title")
        val backup = registry("project" to listOf("a", "b", "current", "moved"), "more" to listOf("a", "c"))
        backup.rows.getJSONObject("project").put("path", "/older")
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        val repeated = WorkspaceRegistryMerge.merge(result.toString(), backup.toString())
        for (r in listOf(result, repeated)) {
            assertEquals(listOf("project", "other", "more"), r.global.ids("workspaceIds"))
            assertEquals("Local title", r.rows.getJSONObject("project").getString("title"))
            assertEquals("/project", r.rows.getJSONObject("project").getString("path"))
            assertEquals(listOf("current", "a", "b"), r.sessions("project"))
            assertEquals(listOf("moved"), r.sessions("other"))
            assertEquals(listOf("c"), r.sessions("more"))
        }
    }

    @Test fun archiveAndPinAreImportedWithoutOverridingAnOppositeLocalFlag() {
        val local = registry("local" to listOf("p", "q"))
        local.global.put("pinnedSessionIds", JSONArray(listOf("p")))
            .put("archivedSessionIds", JSONArray(listOf("q")))
        val backup = registry("old" to listOf("a", "b", "c"))
        backup.global.put("pinnedSessionIds", JSONArray(listOf("a", "q", "c")))
            .put("archivedSessionIds", JSONArray(listOf("b", "p")))
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        val repeated = WorkspaceRegistryMerge.merge(result.toString(), backup.toString())
        assertEquals(listOf("p", "a", "c"), repeated.global.ids("pinnedSessionIds"))
        assertEquals(listOf("q", "b"), repeated.global.ids("archivedSessionIds"))
        assertEquals(listOf("a", "b", "c"), repeated.sessions("old"))
    }

    @Test fun samePathDifferentIdsAreMergedBeforeAnyStartupRepair() {
        val local = registry("project" to listOf("current"))
        val backup = registry("other" to listOf("old"))
        backup.rows.getJSONObject("other").put("path", "/project")
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        assertEquals(listOf("project"), result.global.ids("workspaceIds"))
        assertFalse(result.rows.has("other"))
        assertEquals(listOf("current", "old"), result.sessions("project"))
    }

    @Test fun interruptedBackupCannotRemoveLocalWorkspaceOfTheSameId() {
        val local = registry("project" to listOf("current"))
        val backup = registry("project" to listOf("deleted"))
        backup.global.put("workspaceIds", JSONArray())
            .put("pendingMutation", JSONObject().put("operation", "delete").put("workspaceId", "project"))
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        assertEquals(listOf("current"), result.sessions("project"))
        assertFalse(result.global.has("pendingMutation"))
    }

    @Test fun malformedOrIncompatibleInputIsRejectedInsteadOfReplacingTheRegistry() {
        val good = registry("project" to listOf("current")).toString()
        val foreign = registry().also { it.getJSONObject("unit").put("name", "other") }
        val future = registry().also { it.getJSONObject("unit").put("version", 4) }
        val broken = registry("old" to listOf("a")).also { it.rows.getJSONObject("old").remove("path") }
        val dangling = registry().also { it.global.put("workspaceIds", JSONArray(listOf("missing"))) }
        for (invalid in listOf(foreign.toString(), future.toString(), broken.toString(), dangling.toString(), "{")) {
            assertThrows(Exception::class.java) { WorkspaceRegistryMerge.merge(good, invalid) }
            assertThrows(Exception::class.java) { WorkspaceRegistryMerge.merge(invalid, good) }
        }
    }

    private val JSONObject.environments get() = getJSONObject("tables").getJSONObject("environments")

    private fun JSONObject.environment(id: String, key: String, vararg paths: String): JSONObject {
        getJSONObject("unit").put("version", 3)
        val tables = getJSONObject("tables")
        if (!tables.has("environments")) tables.put("environments", JSONObject())
        rows.getJSONObject(id).remove("path")
        rows.getJSONObject(id).put("defaultEnvironmentId", key)
        val dirs = JSONArray()
        for (path in paths) dirs.put(JSONObject().put("kind", "dir").put("path", path))
        environments.put(key, JSONObject().put("resources", dirs).put("createdAt", "c").put("updatedAt", "u"))
        return this
    }

    @Test fun v3KeepsSharedDirectoriesWithIndependentOwnersOnEveryRestore() {
        val local = registry("a" to listOf("recent"), "b" to listOf("moved"))
            .environment("a", "ea", "/main", "/a").environment("b", "eb", "/main", "/a")
        val backup = registry("a" to listOf("old"), "c" to listOf("third", "moved"))
            .environment("a", "ea", "/old").environment("c", "ec", "/main", "/c")
        backup.global.put("defaultWorkspaceId", "c").put("pinnedSessionIds", JSONArray().put("third"))
        val result = WorkspaceRegistryMerge.merge(local.toString(), backup.toString())
        for (doc in listOf(result, WorkspaceRegistryMerge.merge(result.toString(), backup.toString()))) {
            assertEquals(3, doc.getJSONObject("unit").getInt("version"))
            assertEquals(listOf("a", "b", "c"), doc.global.ids("workspaceIds"))
            assertEquals("c", doc.global.getString("defaultWorkspaceId"))
            assertEquals(listOf("third"), doc.global.ids("pinnedSessionIds"))
            assertEquals(listOf("recent", "old"), doc.sessions("a"))
            assertEquals(listOf("moved"), doc.sessions("b"))
            assertEquals(listOf("third"), doc.sessions("c"))
            assertEquals(setOf("ea", "eb", "ec"), doc.environments.keys().asSequence().toSet())
            assertEquals(listOf("/main", "/a"), WorkspaceRegistrySchema.paths(doc, doc.rows.getJSONObject("a")))
            assertEquals(listOf("/main", "/c"), WorkspaceRegistrySchema.paths(doc, doc.rows.getJSONObject("c")))
        }
    }

    @Test fun independentlyMigratedCopiesCannotDropAnEnvironmentUsedByNewSessions() {
        val current = registry("same" to listOf("kept")).environment("same", "local", "/main")
        val different = registry("same" to listOf("kept", "new")).environment("same", "backup", "/main", "/extra")
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceRegistryMerge.merge(current.toString(), different.toString())
        }
        different.rows.getJSONObject("same").put("sessionIds", JSONArray().put("kept"))
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceRegistryMerge.merge(current.toString(), different.toString(), newLogs = setOf("kept"))
        }
        val again = WorkspaceRegistryMerge.merge(current.toString(), different.toString())
        assertEquals(listOf("kept"), again.sessions("same"))
        assertEquals("local", again.rows.getJSONObject("same").getString("defaultEnvironmentId"))
        assertEquals(setOf("local"), again.environments.keys().asSequence().toSet())
    }

    @Test fun mixedVersionRestoreMigratesLegacyRowsOnceAndReusesTheIncomingEnvironmentForMatchingIds() {
        val legacy = registry("first" to listOf("one"), "both" to listOf("here"))
        legacy.remove("unit")
        val current = registry("both" to listOf("there"), "third" to listOf("three"))
            .environment("both", "history", "/original", "/extra")
            .environment("third", "different", "/first")
        val merged = WorkspaceRegistryMerge.merge(legacy.toString(), current.toString())
        val envId = merged.rows.getJSONObject("first").getString("defaultEnvironmentId")
        assertNotEquals("first", envId)
        for (doc in listOf(merged, WorkspaceRegistryMerge.merge(merged.toString(), legacy.toString()))) {
            assertEquals(listOf("first", "both", "third"), doc.global.ids("workspaceIds"))
            assertEquals(listOf("here", "there"), doc.sessions("both"))
            assertEquals("history", doc.rows.getJSONObject("both").getString("defaultEnvironmentId"))
            assertEquals(listOf("/both", "/extra"), WorkspaceRegistrySchema.paths(doc, doc.rows.getJSONObject("both")))
            assertFalse(doc.rows.getJSONObject("first").has("path"))
            assertEquals(envId, doc.rows.getJSONObject("first").getString("defaultEnvironmentId"))
            val env = doc.environments.getJSONObject(envId)
            assertEquals(legacy.rows.getJSONObject("first").getString("createdAt"), env.getString("createdAt"))
            assertEquals(env.getString("createdAt"), env.getString("updatedAt"))
            assertEquals("dir", env.getJSONArray("resources").getJSONObject(0).getString("kind"))
            assertEquals(listOf("/first"), WorkspaceRegistrySchema.paths(doc, doc.rows.getJSONObject("first")))
        }
    }

    @Test fun interruptedV3RewriteRetainsLegacyRowsAndPrunesOnlyUnownedEnvironments() {
        val backup = registry("done" to listOf("x"), "legacy" to listOf("y"), "pending" to emptyList())
            .environment("done", "kept", "/legacy").environment("pending", "provisional", "/temp")
        backup.global.put("workspaceIds", JSONArray(listOf("legacy", "done")))
            .put("pendingMutation", JSONObject().put("operation", "create").put("workspaceId", "pending"))
        backup.environments.put("stale", backup.environments.getJSONObject("provisional"))
        val result = WorkspaceRegistryMerge.merge(null, backup.toString())
        assertEquals(listOf("legacy", "done"), result.global.ids("workspaceIds"))
        assertFalse(result.global.has("pendingMutation"))
        assertFalse(result.rows.has("pending"))
        assertEquals(2, result.environments.length())
        assertTrue(result.environments.has("kept"))
        assertFalse(result.environments.has("stale"))
        assertFalse(result.environments.has("provisional"))
        assertFalse(result.rows.getJSONObject("legacy").has("path"))
        assertEquals(listOf("/legacy"), WorkspaceRegistrySchema.paths(result, result.rows.getJSONObject("legacy")))
    }

    @Test fun invalidV3ReferencesAndCrossRegistryEnvironmentIdCollisionsAreRejected() {
        val local = registry("local" to listOf("x")).environment("local", "local-env", "/main").toString()
        fun example() = registry("a" to listOf("one"), "b" to listOf("two"))
            .environment("a", "ea", "/a").environment("b", "eb", "/b")
        val invalid = listOf(
            example().environment("a", "local-env", "/overwrite"),
            example().environment("b", "ea", "/a"),
            example().environment("b", "eb"),
            example().environment("b", "eb", "/b", "/b"),
            example().environment("b", "eb", "relative"),
            example().environment("b", "eb", "/unsafe/../target"),
            example().also { it.environments.remove("ea") },
            example().also { it.environments.getJSONObject("ea").remove("updatedAt") },
            example().also { it.environments.getJSONObject("ea").getJSONArray("resources")
                .getJSONObject(0).put("kind", "url") },
            example().also { it.rows.getJSONObject("a").put("path", "/ambiguous") },
            example().also { it.rows.getJSONObject("a").put("sessionIds", JSONArray().put("two")) },
            example().also { it.global.put("workspaceIds", JSONArray().put("a").put("a")) },
        )
        for (doc in invalid) {
            assertThrows(Exception::class.java) { WorkspaceRegistryMerge.merge(local, doc.toString()) }
            assertThrows(Exception::class.java) { WorkspaceRegistryMerge.merge(doc.toString(), local) }
        }
    }
}
