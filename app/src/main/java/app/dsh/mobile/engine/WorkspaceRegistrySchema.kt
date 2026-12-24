package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** DSH 0.4 stores ordered directories on an environment owned by one workspace. */
internal object WorkspaceRegistrySchema {
    fun version(root: JSONObject): Int {
        // Older Android restores sometimes omitted the v2 unit header.
        if (!root.has("unit")) return 2
        val unit = root.getJSONObject("unit")
        val version = (unit.opt("version") as? Number)?.toDouble()
        require(unit.opt("name") == "workspace" && (version == 2.0 || version == 3.0)) {
            "Unsupported workspace registry"
        }
        return version.toInt()
    }

    /** Live path holders in main-directory-first order, including v2 rows during a v3 rewrite. */
    fun resources(root: JSONObject, row: JSONObject): List<JSONObject> {
        val current = version(root) == 3
        if (!row.has("defaultEnvironmentId")) {
            path(row, current)
            return listOf(row)
        }
        require(current && !row.has("path")) { "Invalid workspace environment reference" }
        val id = row.opt("defaultEnvironmentId")
        require(id is String && id.isNotBlank()) { "Invalid workspace environment ID" }
        val environment = root.getJSONObject("tables").getJSONObject("environments").getJSONObject(id)
        return directories(environment)
    }

    fun paths(root: JSONObject, row: JSONObject): List<String> =
        resources(root, row).map { it.getString("path") }

    private fun path(resource: JSONObject, current: Boolean): String {
        val value = resource.opt("path")
        require(value is String && value.isNotBlank() && '\u0000' !in value &&
            (!current || GuestPaths.absolute(value) != null)) { "Invalid workspace directory" }
        return value
    }

    private fun directories(environment: JSONObject): List<JSONObject> {
        require(environment.opt("createdAt") is String && environment.opt("updatedAt") is String) {
            "Invalid environment timestamps"
        }
        val array = environment.getJSONArray("resources")
        require(array.length() > 0) { "Empty workspace environment" }
        val seen = hashSetOf<String>()
        return List(array.length()) { i ->
            val resource = array.getJSONObject(i)
            require(resource.opt("kind") == "dir" && seen.add(path(resource, true))) {
                "Invalid or repeated workspace resource"
            }
            resource
        }
    }

    /** Check ownership before any path mapping. Two different environments can share every path. */
    fun validate(root: JSONObject) {
        val current = version(root) == 3
        val tables = root.getJSONObject("tables")
        val rows = if (tables.has("workspaces")) tables.getJSONObject("workspaces") else JSONObject()
        val environments = if (tables.has("environments")) tables.getJSONObject("environments") else null
        require(current || environments == null || environments.length() == 0) { "Unexpected v2 environments" }

        val state = if (current && !root.isNull("global")) root.getJSONObject("global") else null
        val order = state?.let { ids(it, "workspaceIds") }.orEmpty()
        val ordered = order.toSet()
        require(ordered.size == order.size && ordered.all { rows.has(it) }) { "Invalid workspace order" }
        if (state != null) {
            require(state.opt("initialized") is Boolean) { "Invalid workspace initialization state" }
            if (state.has("defaultWorkspaceId")) require(state.opt("defaultWorkspaceId") is String)
            if (state.has("archivedSessionIds")) ids(state, "archivedSessionIds")
            if (state.has("pinnedSessionIds")) ids(state, "pinnedSessionIds")
        }
        val pending = state?.let { pendingId(it, ordered) }
        val owners = hashSetOf<String>()
        val claimed = hashSetOf<String>()
        for (id in rows.keys()) {
            val row = rows.getJSONObject(id)
            require(id.isNotBlank()) { "Invalid workspace ID" }
            resources(root, row)
            if (!current) continue
            require(row.opt("title") is String && row.opt("createdAt") is String &&
                row.opt("updatedAt") is String) { "Invalid workspace record" }
            val sessions = ids(row, "sessionIds")
            if (id == pending) continue
            require(state?.opt("initialized") != true || id in ordered) { "Workspace missing from order" }
            if (row.has("defaultEnvironmentId")) {
                require(owners.add(row.getString("defaultEnvironmentId"))) { "Shared workspace environment" }
            }
            require(sessions.all { claimed.add(it) }) { "Duplicate workspace session" }
        }
        // An interrupted creation or migration can leave valid, unowned environments.
        if (environments != null) for (id in environments.keys()) {
            if (id in owners) continue
            require(id.isNotBlank()) { "Invalid environment ID" }
            directories(environments.getJSONObject(id))
        }
    }

    fun pendingId(state: JSONObject, ordered: Set<String>): String? {
        if (!state.has("pendingMutation")) return null
        val marker = state.getJSONObject("pendingMutation")
        val id = marker.opt("workspaceId")
        require(id is String && id.isNotBlank() && id !in ordered &&
            marker.opt("operation") in listOf("create", "delete")) { "Invalid pending workspace mutation" }
        return id
    }

    fun ids(record: JSONObject, key: String): List<String> {
        val array = record.getJSONArray(key)
        return List(array.length()) { i ->
            val id = array.get(i)
            require(id is String && id.isNotBlank()) { "Invalid ID in $key" }
            id
        }
    }

    /** Match WorkspaceRegistry.rewriteDirectoryRecords, including both environment timestamps. */
    fun addDirectory(root: JSONObject, row: JSONObject, path: String) {
        require(!row.has("defaultEnvironmentId")) { "Workspace already has an environment" }
        require(GuestPaths.absolute(path) != null) { "Invalid workspace directory" }
        if (version(root) == 2) {
            row.put("path", path)
            return
        }
        val created = row.get("createdAt")
        require(created is String) { "Invalid workspace timestamp" }
        val tables = root.getJSONObject("tables")
        if (!tables.has("environments")) tables.put("environments", JSONObject())
        val environments = tables.getJSONObject("environments")
        val id = UUID.randomUUID().toString()
        val dir = JSONObject().put("kind", "dir").put("path", path)
        environments.put(id, JSONObject().put("resources", JSONArray().put(dir))
            .put("createdAt", created).put("updatedAt", created))
        row.remove("path")
        row.put("defaultEnvironmentId", id)
    }

    fun pruneEnvironments(root: JSONObject) {
        val tables = root.getJSONObject("tables")
        if (!tables.has("environments")) return
        val environments = tables.getJSONObject("environments")
        val rows = tables.getJSONObject("workspaces")
        val kept = rows.keys().asSequence().mapNotNull {
            rows.getJSONObject(it).opt("defaultEnvironmentId") as? String
        }.toSet()
        environments.keys().asSequence().filter { it !in kept }.toList().forEach { environments.remove(it) }
    }
}
