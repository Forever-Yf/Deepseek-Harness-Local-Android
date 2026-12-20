package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal data class WorkspaceChoice(val id: String, val label: String, val path: String)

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
    val choices: List<WorkspaceChoice>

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
        if (rows != null) for (id in rows.keys()) {
            if (id == pending) continue
            val row = rows.getJSONObject(id)
            val path = row.opt("path") as? String ?: continue
            val dir = when {
                path.startsWith("/dsh/workspaces/") -> layout.workspaces.resolve(path.removePrefix("/dsh/workspaces/"))
                path.startsWith("${layout.home}/workspaces/") -> layout.workspaces.resolve(path.removePrefix("${layout.home}/workspaces/"))
                else -> File(path)
            }
            if (!dir.isAbsolute || dir.toPath().normalize() != dir.toPath()) continue
            val title = row.optString("title").ifBlank { dir.name }
            if (path in layout.expiredWorkspaces) {
                candidates[dir] = title
                continue
            }
            // Only recognize descendants of already authorized roots. Never follow
            // a registry path into a different directory to discover more projects.
            val parent = generateSequence(dir) { it.parentFile }.firstOrNull { it in candidates } ?: continue
            if (dir != parent) {
                val chain = generateSequence(dir) { it.parentFile }.takeWhile { it != parent }.toList()
                if (chain.asReversed().any { it.name == "node_modules" || Files.isSymbolicLink(it.toPath()) }) continue
                if (!dir.isDirectory) continue
            }
            candidates[dir] = title
        }
        choices = buildList {
            for ((dir, label) in candidates) {
                add(WorkspaceChoice(dir.path, label, dir.path))
                if (selected == null || dir.path in selected) {
                    enabled.add(dir)
                    ancestors.addAll(generateSequence(dir.parentFile) { it.parentFile })
                }
            }
            if (hasLoose && loose != null) add(WorkspaceChoice(loose, "workspaces/*", loose))
        }.sortedBy { it.path }
        if (selected != null && !choices.map { it.id }.toSet().containsAll(selected)) {
            throw IOException("Workspace selection changed before export; retry")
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
