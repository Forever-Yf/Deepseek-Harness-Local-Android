package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject

/** Combine the two DSH workspace snapshots entirely in memory before the importer writes anything. */
internal object WorkspaceRegistryMerge {
    fun merge(localText: String?, backupText: String, newLogs: Set<String> = emptySet()): JSONObject {
        val sources = listOfNotNull(localText, backupText).map { text ->
            val input = org.json.JSONTokener(text)
            val root = input.nextValue() as? JSONObject ?: error("Invalid workspace registry")
            require('\u0000' !in text && input.nextClean() == '\u0000') { "Trailing data in workspace registry" }
            // dsh-storage-json may persist rows before initializing the global slot.
            if (root.has("unit") && root.isNull("global")) {
                root.put("global", JSONObject().put("initialized", false).put("workspaceIds", JSONArray()))
            }
            WorkspaceRegistrySchema.validate(root)
            root
        }
        val current = sources.first()
        val useEnvironments = sources.any { WorkspaceRegistrySchema.version(it) == 3 }
        val environments = JSONObject()
        val environmentOwners = mutableMapOf<String, String>()
        val global = current.getJSONObject("global")
        val workspaces = JSONObject()
        val order = linkedSetOf<String>()
        val claimed = hashSetOf<String>()
        val archived = linkedSetOf<String>()
        val pinned = linkedSetOf<String>()
        var initialized = false

        for (root in sources) {
            val state = root.getJSONObject("global")
            val ready = if (state.has("initialized")) state.get("initialized") else true
            require(ready is Boolean) { "Invalid workspace initialization state" }
            initialized = initialized || ready
            if (state.has("defaultWorkspaceId")) {
                val id = state.get("defaultWorkspaceId")
                require(id is String) { "Invalid default workspace" }
                if (!global.has("defaultWorkspaceId")) global.put("defaultWorkspaceId", id)
            }

            val tables = root.getJSONObject("tables")
            val records = if (tables.has("workspaces")) tables.getJSONObject("workspaces") else JSONObject()
            val ids = state.ids("workspaceIds").toMutableSet()
            // A snapshot taken between DSH's two writes may contain a provisional row.
            // Follow WorkspaceRegistry.recoverPendingMutation before combining the two orders.
            WorkspaceRegistrySchema.pendingId(state, ids)?.let { id ->
                records.remove(id)
                state.remove("pendingMutation")
            }
            ids.addAll(records.keys().asSequence())
            for (id in ids) {
                val row = records.getJSONObject(id)
                require(id.isNotBlank() && row.opt("title") is String &&
                    row.opt("createdAt") is String && row.opt("updatedAt") is String
                ) { "Invalid workspace record" }
                // Local metadata and display order win. Each session may belong to only
                // one workspace, even if it moved between the backup and the restore.
                val sessions = row.ids("sessionIds")
                if (order.add(id)) workspaces.put(id, row.put("sessionIds", JSONArray()))
                val kept = workspaces.getJSONObject(id)
                if (row.has("defaultEnvironmentId")) {
                    val envId = row.getString("defaultEnvironmentId")
                    // Session logs refer to these IDs. Renaming one could silently redirect a chat.
                    val owner = environmentOwners.put(envId, id)
                    require(owner == null || owner == id) { "Conflicting workspace environment owners" }
                    val environment = tables.getJSONObject("environments").getJSONObject(envId)
                    if (kept === row) {
                        environments.put(envId, environment)
                    } else if (kept.has("path")) {
                        // Our copy still has a v2 main directory. Keep it while adopting the
                        // incoming environment identity and its ordered extra directories.
                        environment.getJSONArray("resources").getJSONObject(0).put("path", kept.getString("path"))
                        kept.remove("path")
                        kept.put("defaultEnvironmentId", envId)
                        environments.put(envId, environment)
                    } else if (kept.getString("defaultEnvironmentId") != envId) {
                        // Independently upgraded v2 copies can have different IDs. DSH drops
                        // unowned environments, and a recorded environment/change never rebinds.
                        // A local membership without a physical log is insufficient: restoring
                        // the incoming log would strand it in the discarded environment.
                        require(sessions.all { it in claimed && it !in newLogs }) {
                            "Conflicting environment for restored sessions"
                        }
                    }
                }
                val destination = kept.getJSONArray("sessionIds")
                for (session in sessions) if (claimed.add(session)) destination.put(session)
            }

            // The archive keeps its membership slot. Pins and archive are mutually exclusive.
            if (state.has("archivedSessionIds")) {
                for (id in state.ids("archivedSessionIds")) if (id !in pinned) archived.add(id)
            }
            if (state.has("pinnedSessionIds")) {
                for (id in state.ids("pinnedSessionIds")) if (id !in archived) pinned.add(id)
            }
        }

        if (!current.has("unit")) current.put("unit", JSONObject().put("name", "workspace").put("version", 2))
        val tables = current.getJSONObject("tables").put("workspaces", workspaces)
        if (useEnvironments) {
            current.getJSONObject("unit").put("version", 3)
            tables.put("environments", environments)
            for (id in order) {
                val row = workspaces.getJSONObject(id)
                if (row.has("path")) WorkspaceRegistrySchema.addDirectory(current, row, row.getString("path"))
            }
        }
        global.put("initialized", initialized)
        global.put("workspaceIds", JSONArray(order))
        global.put("archivedSessionIds", JSONArray(archived))
        global.put("pinnedSessionIds", JSONArray(pinned))
        WorkspaceRegistryDedupe.apply(current)
        return current
    }

    private fun JSONObject.ids(key: String) = WorkspaceRegistrySchema.ids(this, key)
}
