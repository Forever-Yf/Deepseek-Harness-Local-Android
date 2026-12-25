package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal data class WorkspaceChoice(val id: String, val label: String, val path: String, val unavailable: List<String> = emptyList()) {
    companion object {
        // Bind the selection to the exact ordered resources shown in the picker.
        // Identical directories can belong to different v3 workspaces.
        fun environment(id: String, row: JSONObject, paths: List<String>) =
            "environment:" + JSONArray().put(id).put(row.opt("defaultEnvironmentId") ?: JSONObject.NULL).put(JSONArray(paths))
    }
}

internal data class WorkspaceExportRequest(
    val selected: Set<String>,
    val candidates: Set<String>,
    val allChats: Boolean,
) {
    val partial get() = selected != candidates
    val scoped get() = partial && !allChats
}

/**
 * The picker returns IDs, never additional filesystem roots. A nested workspace owns its
 * own files regardless of the parent checkbox. Do not descend into excluded directories.
 */
internal class WorkspaceSelection(
    layout: BackupLayout,
    roots: Map<String, File>,
    registry: String?,
    selected: Set<String>?,
) {
    private val candidates = linkedMapOf<File, String>()
    private val legacy = roots["workspaces"]
    private val enabled = hashSetOf<File>()
    private val ancestors = hashSetOf<File>()
    private val loose = legacy?.let { "${it.path}/*" }
    private var hasLoose = false
    private val includeLoose = selected == null || (loose != null && loose in selected)
    private val kept = linkedSetOf<String>()
    private val directories = linkedMapOf<String, File>()
    private val unavailable = linkedMapOf<String, List<String>>()
    val choices: List<WorkspaceChoice>

    fun requireAvailable(selected: Set<String>?) {
        for ((key, paths) in unavailable) {
            if (selected == null || key in selected) {
                throw IOException("Workspace missing or not granted. Select the directory again: " + paths.joinToString())
            }
        }
    }

    init {
        val projectDirs = roots.filterKeys {
            it.startsWith(WorkspaceBackup.PREFIX) || it.startsWith("workspaces/")
        }.values
        for (dir in projectDirs) if (dir.isDirectory) candidates[dir] = dir.name
        // Legacy projects often have no registry row. Group loose files separately.
        if (legacy != null && legacy.exists()) {
            val children = legacy.listFiles() ?: throw IOException("Cannot list workspaces")
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (child.name != "node_modules") candidates[child] = child.name
                } else if (child.isFile) hasLoose = true
            }
        }
        val doc = registry?.let(::JSONObject)
        val rows = doc?.optJSONObject("tables")?.optJSONObject("workspaces")
        val pending = doc?.optJSONObject("global")?.optJSONObject("pendingMutation")?.opt("workspaceId")
        fun authorized(path: String): File? {
            val dir = when {
                path.startsWith("/ws/") -> layout.activeWorkspaces.resolve(path.removePrefix("/ws/"))
                path.startsWith("/dsh/workspaces/") -> layout.workspaces.resolve(path.removePrefix("/dsh/workspaces/"))
                path.startsWith("${layout.home}/workspaces/") -> layout.workspaces.resolve(path.removePrefix("${layout.home}/workspaces/"))
                else -> File(path)
            }
            if (!dir.isAbsolute || dir.toPath().normalize() != dir.toPath()) return null
            if (path in layout.expiredWorkspaces) return dir
            // Registry paths are never grants. Inspect descendants only after finding
            // an authorized parent, and check each component before following it.
            val parent = generateSequence(dir) { it.parentFile }.firstOrNull { it in candidates } ?: return null
            if (dir != parent) {
                val chain = generateSequence(dir) { it.parentFile }.takeWhile { it != parent }.toList()
                if (chain.asReversed().any { it.name == "node_modules" || Files.isSymbolicLink(it.toPath()) }) return null
                if (!dir.isDirectory) return null
            }
            return dir
        }
        fun enable(dir: File) {
            enabled.add(dir)
            ancestors.addAll(generateSequence(dir.parentFile) { it.parentFile })
        }
        val grouped = hashSetOf<File>()
        choices = buildList {
            if (rows != null) for (id in rows.keys()) {
                if (id == pending) continue
                val row = rows.getJSONObject(id)
                val paths = WorkspaceRegistrySchema.paths(doc, row)
                val dirs = paths.mapIndexedNotNull { i, path -> authorized(path)?.let { i to it } }
                val v3 = WorkspaceRegistrySchema.version(doc) == 3
                if (dirs.isEmpty() && (!v3 || paths.isEmpty())) continue
                val primary = dirs.firstOrNull()?.second ?: File(paths.first())
                val title = row.optString("title").ifBlank { primary.name }
                val choice = if (v3) {
                    val key = WorkspaceChoice.environment(id, row, paths)
                    // Display all requested paths, without probing or granting access to unknown roots.
                    val resolved = dirs.toMap()
                    val missing = paths.filterIndexed { i, path -> i !in resolved || path in layout.expiredWorkspaces }
                    if (missing.isNotEmpty()) unavailable[key] = missing
                    add(WorkspaceChoice(key, title, paths.mapIndexed { i, path ->
                        resolved[i]?.path ?: path
                    }.joinToString("\n"), missing))
                    dirs.mapTo(grouped) { it.second }
                    key
                } else primary.path
                val include = selected == null || choice in selected
                if (include) kept.add(id)
                for ((index, dir) in dirs) {
                    candidates[dir] = title
                    if (include) {
                        enable(dir)
                        directories[WorkspaceBackup.resourceKey(id, index)] = dir
                    }
                }
            }
            for ((dir, label) in candidates) {
                if (dir in grouped) continue
                add(WorkspaceChoice(dir.path, label, dir.path))
                if (selected == null || dir.path in selected) enable(dir)
            }
            if (hasLoose && loose != null) add(WorkspaceChoice(loose, "workspaces/*", loose))
        }.sortedBy { it.path }
        if (selected != null && !choices.map { it.id }.toSet().containsAll(selected)) {
            throw IOException("Workspace selection changed before export; retry")
        }
    }

    // Retain workspace membership and order, without carrying over global references
    // to an excluded chat. No registry means no reliable ownership information.
    fun snapshot(text: String?): Snapshot {
        if (text == null) return Snapshot(null, emptySet(), emptyMap())
        val doc = JSONObject(text)
        val tables = doc.getJSONObject("tables")
        val rows = tables.optJSONObject("workspaces") ?: JSONObject()
        val selectedRows = JSONObject()
        val ids = linkedSetOf<String>()
        for (id in kept) {
            val row = rows.getJSONObject(id)
            val sessions = row.getJSONArray("sessionIds")
            for (i in 0 until sessions.length()) ids.add(sessions.getString(i))
            selectedRows.put(id, row)
        }
        tables.put("workspaces", selectedRows)
        val global = doc.optJSONObject("global") ?: JSONObject().put("initialized", false)
        fun restrict(key: String, allowed: Set<String>) {
            val source = global.optJSONArray(key) ?: JSONArray()
            val result = JSONArray()
            for (i in 0 until source.length()) {
                val id = source.getString(i)
                if (id in allowed) result.put(id)
            }
            global.put(key, result)
        }
        restrict("workspaceIds", kept)
        restrict("archivedSessionIds", ids)
        restrict("pinnedSessionIds", ids)
        global.remove("pendingMutation")
        if (global.optString("defaultWorkspaceId") !in kept) global.remove("defaultWorkspaceId")
        doc.put("global", global)
        WorkspaceRegistrySchema.pruneEnvironments(doc)
        return Snapshot(doc.toString(), ids, directories)
    }

    data class Snapshot(val registry: String?, val sessions: Set<String>, val projects: Map<String, File>) {
        val folders = sessions.mapTo(hashSetOf(), BackupSessionFormat::segment)

        // Session files live under <project>/<id>/. Do not export unrelated sidecars,
        // empty project names, or conversations whose membership is unknown.
        fun includeSession(relative: String): Boolean {
            val parts = relative.split('/', limit = 3)
            return parts.size == 3 && parts[1] in folders
        }
    }

    fun include(file: File): Boolean {
        if (file == legacy) return hasLoose && includeLoose
        if (file.parentFile == legacy && file !in candidates) return hasLoose && includeLoose && !file.isDirectory
        val owner = generateSequence(file) { it.parentFile }.firstOrNull { it in candidates }
        return owner != null && owner in enabled
    }

    fun traverse(dir: File): Boolean = dir in ancestors || include(dir)
}
