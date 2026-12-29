package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * One snapshot per operation. The first restored file can change EngineConfig.workspaces(),
 * so never ask it to choose a directory again in the middle of an import.
 */
internal class BackupLayout(
    home: File,
    storage: File,
    appExternal: File?,
    activeWorkspaceRoot: File,
    private val grants: BackupWorkspaceGrants = BackupWorkspaceGrants(),
    publicAvailable: Boolean = activeWorkspaceRoot == File(storage, DOWNLOAD),
    val validateRegistry: (String) -> Unit = {},
) {
    companion object {
        const val REGISTRY = "storages/workspace.json"
        const val DEFAULT = "deepseek-harness/default-workspace"
        const val DOWNLOAD = "Download/DSH MOBILE"
        private val drive = Regex("^[A-Za-z]:")
    }

    val home = home.canonicalFile
    private val storageRoot = storage.canonicalFile
    private val externalRoots = listOfNotNull(
        File(storageRoot, "Documents/dshdata"),
        appExternal?.canonicalFile?.resolve("dshdata"),
    )
    val sessions = managedRoot("sessions")
    val workspaces = managedRoot("workspaces")
    val activeWorkspaces = if (activeWorkspaceRoot == File(storage, DOWNLOAD)) storageRoot.resolve(DOWNLOAD) else workspaces
    val projects = WorkspaceBackup(this.home, storageRoot, workspaces, grants.valid, publicAvailable)

    // WebView downloads also live in DSH MOBILE. Only the default project belongs in the ZIP.
    private val publicDefault = if (activeWorkspaceRoot == File(storage, DOWNLOAD)) {
        checked(File(storageRoot, "$DOWNLOAD/$DEFAULT"))
    } else null

    private val storageLocation = BackupStorage.root(this.home)
    val registry: File get() {
        val file = BackupStorage.registry(home)
        if (file.parentFile != storageLocation) throw IOException("Workspace storage changed; retry")
        return file
    }

    fun checkExportRegistry(text: String?) {
        if (text == null && storageLocation != home.resolve("storages")) throw IOException(BackupStorage.UNAVAILABLE)
    }
    val expiredWorkspaces get() = grants.expired

    fun exportRoots(registryText: String?, selected: Set<String>? = null): Map<String, File> = buildMap {
        if (registryText != null && grants.expired.isNotEmpty()) {
            val doc = JSONObject(registryText)
            val rows = doc.optJSONObject("tables")?.optJSONObject("workspaces")
            if (rows != null) for (id in rows.keys()) {
                val row = rows.getJSONObject(id)
                val paths = WorkspaceRegistrySchema.paths(doc, row)
                val expired = paths.firstOrNull { it in grants.expired } ?: continue
                val choice = if (WorkspaceRegistrySchema.version(doc) == 3) WorkspaceChoice.environment(id, row, paths) else expired
                if (selected == null || choice in selected) throw IOException("Select this workspace again to grant access: $expired")
            }
        }
        put("sessions", sessions)
        if (publicDefault != null) put("workspaces/$DEFAULT", publicDefault) else put("workspaces", workspaces)
        putAll(projects.exportRoots(registryText, includeDefault = publicDefault == null))
        for (prefix in BackupAttachments.roots) put(prefix, checked(File(home, prefix)))
    }

    /** Only the two links installed by EngineConfig are allowed to cross the private boundary. */
    private fun managedRoot(name: String): File {
        val local = File(home, name)
        if (!Files.isSymbolicLink(local.toPath())) return checked(local)
        val target = local.canonicalFile
        if (!target.isDirectory || externalRoots.none { File(it, name) == target }) {
            throw IOException("Missing or untrusted backup root: $name")
        }
        return target
    }

    private fun checked(file: File): File {
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file) {
            throw IOException("Unexpected symbolic link in backup path: $file")
        }
        return file
    }

    // When a legacy ZIP contains other projects keep the entire tree together, since DSH
    // switches back to the legacy root as soon as it has content.
    // Empty sibling projects count too. Only literal ancestors of the default
    // are structural entries (e.g. "workspaces/deepseek-harness/").
    fun usePublicDefault(names: Sequence<String>): Boolean {
        if (publicDefault == null) return false
        val prefix = "workspaces/$DEFAULT/"
        return names.none {
            it.startsWith("workspaces/") && !it.startsWith(prefix) &&
                !(it.endsWith('/') && prefix.startsWith(it))
        }
    }

    fun resolveInside(name: String, usePublicDefault: Boolean): File? {
        if ('\u0000' in name || '\\' in name) return null
        if (name.startsWith("sessions/${SessionTrash.LEGACY_PREFIX}")) return null
        if (name == REGISTRY) return registry
        if (name == "workspaces/$DEFAULT/" && usePublicDefault) return publicDefault?.let(::checked)
        val prefix = when {
            name.startsWith("sessions/") -> "sessions/"
            BackupAttachments.digest(name) != null -> ""
            usePublicDefault && name.startsWith("workspaces/$DEFAULT/") -> "workspaces/$DEFAULT/"
            name.startsWith("workspaces/") -> "workspaces/"
            else -> return null
        }
        val root = when (prefix) {
            "" -> home
            "sessions/" -> sessions
            "workspaces/" -> workspaces
            else -> publicDefault ?: return null
        }
        val relative = name.substring(prefix.length)
        if (relative.isEmpty() || drive.containsMatchIn(relative)) return null
        var dest = root
        for (part in relative.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") return null
            dest = File(dest, part)
            // canonicalFile alone does not identify dangling links.
            if (Files.isSymbolicLink(dest.toPath())) return null
        }
        return dest.takeIf { it.canonicalFile == it }
    }
}
