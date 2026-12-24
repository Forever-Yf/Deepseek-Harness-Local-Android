package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/**
 * Extra project trees alongside the original workspaces/ tree. A ZIP path is never a
 * device path. Only this device's verified SAF grants can authorize a shared destination.
 * The root directory entry is significant: a workspace can be completely empty.
 */
internal class WorkspaceBackup(
    home: File,
    storage: File,
    private val legacy: File,
    private val shared: Set<String>,
    private val publicAvailable: Boolean = true,
) {
    companion object {
        const val PREFIX = "workspace-projects/"
        const val PUBLIC = "${PREFIX}default/"
        private const val PRIVATE = "${PREFIX}private/"
        private const val SHARED = "${PREFIX}shared/"
        private const val DEFAULT_PATH = "${BackupLayout.DOWNLOAD}/${BackupLayout.DEFAULT}"
        private val drive = Regex("^[A-Za-z]:")

        // A workspace id is an opaque string, not necessarily a UUID or a safe filename.
        private fun key(id: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray())

        // Keep the old key for the main directory. A dot is outside the Base64URL alphabet,
        // so extra resources cannot collide with any workspace id, even a caller-supplied one.
        fun resourceKey(id: String, index: Int) = key(id) + if (index == 0) "" else ".$index"

        private fun prefix(name: String): String? {
            if (name.startsWith(PUBLIC)) return PUBLIC
            if (!name.startsWith(PRIVATE) && !name.startsWith(SHARED)) return null
            val end = name.indexOf('/', name.indexOf('/', PREFIX.length) + 1)
            return if (end < 0) null else name.substring(0, end + 1)
        }

        private fun valid(relative: String): Boolean = !drive.containsMatchIn(relative) &&
            relative.split('/').none { it.isEmpty() || it == "." || it == ".." ||
                it.any { c -> c == '\\' || c.code < 32 || c.code == 127 } }

        private fun File.safe(): Boolean = generateSequence(this) { it.parentFile }
            .none { Files.isSymbolicLink(it.toPath()) } && canonicalFile == this

        private fun File.inside(root: File) = this == root || path.startsWith("${root.path}/")

        private data class Resource(
            val id: String, val index: Int, val row: JSONObject, val value: JSONObject, val dir: File?,
        ) {
            val key = resourceKey(id, index)
        }

        private fun resources(registry: JSONObject?): List<Resource> = buildList {
            val table = registry?.optJSONObject("tables")?.optJSONObject("workspaces") ?: return@buildList
            val pending = registry.optJSONObject("global")?.optJSONObject("pendingMutation")?.opt("workspaceId")
            for (id in table.keys()) {
                if (id == pending) continue
                val row = table.getJSONObject(id)
                WorkspaceRegistrySchema.resources(registry, row).forEachIndexed { index, value ->
                    add(Resource(id, index, row, value, value.directory()))
                }
            }
        }

        private fun JSONObject.directory(): File? {
            val path = opt("path") as? String ?: return null
            return if (path.startsWith("/") && valid(path.drop(1))) File(path) else null
        }
    }

    private val native = File(home.canonicalFile.parentFile, "native-workspaces")
    private val storageRoot = storage.canonicalFile
    private val publicDefault = storageRoot.resolve(DEFAULT_PATH)

    // Reject storage roots, the managed data tree and overlapping exports even for stale grants.
    private fun granted(dir: File): Boolean {
        if (dir.path !in shared || !dir.inside(storageRoot) || dir.inside(legacy) ||
            dir.inside(publicDefault) || publicDefault.inside(dir)) return false
        val relative = dir.relativeTo(storageRoot).invariantSeparatorsPath.lowercase()
        // The emulated storage volume can be case-insensitive even when java.io.File isn't.
        val default = DEFAULT_PATH.lowercase()
        return relative.substringBefore('/') != "android" && relative != "documents" &&
            relative != "documents/dshdata" && !relative.startsWith("documents/dshdata/") &&
            relative != default && !default.startsWith("$relative/") && !relative.startsWith("$default/")
    }

    /** Keys have no trailing slash. The caller writes "key/" before scanning each root. */
    fun exportRoots(registry: String?, includeDefault: Boolean): Map<String, File> {
        val projects = linkedMapOf<File, String>()
        if (includeDefault && publicDefault.exists()) {
            if (!publicDefault.safe()) throw IOException("Unexpected symbolic link in workspace: $publicDefault")
            projects[publicDefault] = PUBLIC.dropLast(1)
        }
        for (resource in resources(registry?.let(::JSONObject))) {
            val dir = resource.dir ?: continue
            val kind = when {
                dir.inside(native) -> PRIVATE
                dir.inside(legacy) || dir.inside(publicDefault) -> continue
                granted(dir) -> SHARED
                dir.path in shared -> throw IOException("Select a more specific workspace directory: $dir")
                else -> continue
            }
            if (!dir.safe()) throw IOException("Unexpected symbolic link in workspace: $dir")
            if (dir.exists()) projects.putIfAbsent(dir, kind + resource.key)
        }
        // A registered subproject already travels with its ancestor, including empty directories.
        return buildMap {
            for ((dir, name) in projects) {
                if (generateSequence(dir.parentFile) { it.parentFile }.none { it in projects }) put(name, dir)
            }
        }
    }

    // Give a selected child its own ZIP root when its registered parent is omitted.
    // Only rebase inside the already verified private/SAF roots. A grant on a parent
    // need not be duplicated on every child; no grant is transferred on restore.
    fun selectedRoots(roots: Map<String, File>, selected: Map<String, File>): Map<String, File> {
        val authorized = roots.filterKeys { it.startsWith(PRIVATE) || it.startsWith(SHARED) }
            .entries.associate { it.value to it.key }
        val byPath = linkedMapOf<File, String>()
        for ((key, dir) in selected) byPath.putIfAbsent(dir, key)
        return buildMap {
            putAll(roots.filterKeys { !it.startsWith(PRIVATE) && !it.startsWith(SHARED) })
            for ((dir, key) in byPath) {
                val chain = generateSequence(dir) { it.parentFile }
                val root = chain.firstOrNull { it in authorized } ?: continue
                if (chain.drop(1).any { it in byPath }) continue
                val kind = if (authorized.getValue(root).startsWith(PRIVATE)) PRIVATE else SHARED
                if (!dir.safe() || !dir.isDirectory) throw IOException("Workspace changed: $dir")
                put(kind + key, dir)
            }
        }
    }

    class Restore(
        val local: String?,
        val registry: String?,
        private val roots: Map<String, File>,
        val sessionMoves: Map<String, SessionHeaderMove.Move> = emptyMap(),
        val environments: Map<String, Map<String, String>> = emptyMap(),
    ) {
        fun sameDestinations(other: Restore): Boolean =
            roots == other.roots && sessionMoves == other.sessionMoves && environments == other.environments

        /** Pass raw ZIP names, preserving the trailing slash on directories. Recheck before writing. */
        fun resolve(name: String): File? {
            val prefix = prefix(name) ?: return null
            val root = roots[prefix] ?: return null
            if (name == prefix) return root.takeIf { it.safe() }
            val relative = name.removePrefix(prefix).removeSuffix("/")
            if (!valid(relative)) return null
            return root.resolve(relative).takeIf { it.safe() }
        }
    }

    private fun localTarget(dir: File): Boolean = dir.inside(native) || dir.inside(legacy) ||
        (publicAvailable && dir.inside(publicDefault)) || granted(dir)

    /** Strip the old application's files path. Only a relative path under our native root survives. */
    private fun privateDestination(source: File): File? {
        if (source.inside(native)) return source
        val marker = "/files/native-workspaces"
        if (source.path.endsWith(marker)) return native
        val relative = source.path.substringAfter("$marker/", "")
        return if (valid(relative)) native.resolve(relative) else null
    }

    // Resource positions change when directories are reordered. A source path
    // alone is not an identity either: two phones can both have Documents/Project.
    private fun token(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    fun restore(
        original: String?, incoming: String?, names: Sequence<String>, usePublicDefault: Boolean = false,
    ): Restore {
        var hasLegacyDefault = false
        val entries = names.mapNotNull { name ->
            if (name.startsWith("workspaces/${BackupLayout.DEFAULT}/")) hasLegacyDefault = true
            prefix(name)
        }.toSet()
        if (entries.isEmpty() && !hasLegacyDefault) return Restore(original, incoming, emptyMap())
        val local = original?.let(::JSONObject)
        val backup = incoming?.let(::JSONObject)
        val localProjects = resources(local)
        val current = localProjects.groupBy { it.id }
        val owners = localProjects.groupBy { it.dir }
        val projects = resources(backup)
        val aliases = projects.groupBy { it.dir }
        val restored = native.resolve("Restored")

        // A shared root has one ZIP entry even when multiple workspaces use it.
        // Reuse an existing mapping if any of those owners proves continuity.
        // This also recognizes path-only folders written by build 598. Never
        // adopt a path-only folder merely because another archive names it.
        fun sharedDestination(source: File): File {
            val members = aliases.getValue(source)
            val stem = "shared." + token(source.path)
            val previous = members.asSequence().flatMap { current[it.id].orEmpty().asSequence() }
                .mapNotNull { it.dir }
                .filter { it.parentFile == restored && (it.name == stem || it.name.startsWith("$stem.")) }
                .distinct().toList()
            if (previous.size > 1) throw IOException("Conflicting shared workspace copies")
            return previous.singleOrNull() ?: restored.resolve("$stem." + token(members.minOf { it.id }))
        }

        fun claimedByOthers(source: File, destination: File): Boolean {
            val localOwners = owners[destination] ?: return false
            val ids = aliases.getValue(source).mapTo(hashSetOf()) { it.id }
            return localOwners.none { it.id in ids }
        }

        // An environment can be reordered after a backup. Never route a file into an
        // unrelated directory solely because it now occupies the same slot.
        fun localResource(resource: Resource, destination: File?): Resource? {
            val existing = current[resource.id] ?: return null
            val dir = resource.dir ?: return null
            val matches = existing.filter { old ->
                old.dir != null && (old.dir == dir || old.dir == destination)
            }
            if (matches.size == 1) return matches.single()
            // Only v2 has the guarantee that a workspace id denotes a single, movable
            // project. Old ordinal fallbacks in Restored/ have no reliable source path.
            val legacy = existing.singleOrNull()?.takeIf { it.row.has("path") }
            if (legacy != null && resource.index > 0) return null
            if (legacy != null && resource.row.has("path") &&
                legacy.dir?.inside(native.resolve("Restored")) == false) return legacy
            throw IOException("Local workspace directories changed: ${resource.id} ($dir)")
        }
        val roots = mutableMapOf<String, File>()
        val moved = mutableMapOf<File, File>()
        if (PUBLIC in entries) {
            // A device may have two projects with the same relative default path. Do not
            // merge them simply because the new device lacks shared storage permission.
            roots[PUBLIC] = when {
                publicAvailable -> publicDefault
                hasLegacyDefault -> native.resolve("Restored/public.default")
                else -> legacy.resolve(BackupLayout.DEFAULT)
            }
        }
        for (resource in projects) {
            val source = resource.dir ?: continue
            val key = resource.key
            val privatePrefix = "$PRIVATE$key/"
            val sharedPrefix = "$SHARED$key/"
            if (privatePrefix !in entries && sharedPrefix !in entries) continue
            if (privatePrefix in entries && sharedPrefix in entries) {
                throw IOException("Ambiguous workspace backup directory: $source")
            }
            // Shared paths can also contain a literal "/files/native-workspaces/".
            // The archive's root kind decides which mapping is applicable.
            val isShared = sharedPrefix in entries
            val prefix = if (isShared) sharedPrefix else privatePrefix
            val fallback = if (isShared) sharedDestination(source) else privateDestination(source)
            val target = localResource(resource, fallback)?.dir?.takeIf(::localTarget)
            // A newly selected alias can be the first row in a later archive.
            // Keep its existing sibling's mapping even if a grant has since appeared.
            val prior = fallback?.takeIf { isShared && it in owners && !claimedByOthers(source, it) }
            val dest = target ?: prior
                ?: source.takeIf { isShared && granted(it) && !claimedByOthers(source, it) }
                ?: fallback ?: continue
            // A re-exported private copy can also collide with another registry.
            if (claimedByOthers(source, dest)) throw IOException("Conflicting workspace destination")
            if (!dest.safe()) throw IOException("Unexpected symbolic link in workspace: $dest")
            roots[prefix] = dest
            moved[source] = dest
        }
        val sessionMoves = mutableMapOf<String, SessionHeaderMove.Move>()
        // Share one path map per environment. A workspace can have many directories
        // and many conversations. Do not build their Cartesian product in memory.
        val environmentMoves = mutableMapOf<String, Map<String, String>>()
        val byWorkspace = mutableMapOf<String, MutableMap<String, String>>()
        // Map nested registrations too, even though only the outer project has a ZIP prefix.
        for (resource in projects) {
            val id = resource.id
            val row = resource.row
            val source = resource.dir ?: continue
            val ancestor = generateSequence(source) { it.parentFile }.firstOrNull { it in moved }
            val dest = if (ancestor != null) {
                moved.getValue(ancestor).resolve(source.relativeTo(ancestor))
            } else {
                val path = source.path + "/"
                val isPublic = "/$DEFAULT_PATH/" in path
                val marker = when {
                    isPublic -> "/$DEFAULT_PATH/"
                    !hasLegacyDefault -> continue
                    "/dshdata/workspaces/${BackupLayout.DEFAULT}/" in path -> "/dshdata/workspaces/${BackupLayout.DEFAULT}/"
                    "/dsh-home/workspaces/${BackupLayout.DEFAULT}/" in path -> "/dsh-home/workspaces/${BackupLayout.DEFAULT}/"
                    path.startsWith("/dsh/workspaces/${BackupLayout.DEFAULT}/") -> "/dsh/workspaces/${BackupLayout.DEFAULT}/"
                    else -> continue
                }
                val root = when {
                    isPublic && PUBLIC in roots -> roots.getValue(PUBLIC)
                    !hasLegacyDefault -> continue
                    usePublicDefault -> publicDefault
                    else -> legacy.resolve(BackupLayout.DEFAULT)
                }
                root.resolve(path.substringAfter(marker).removeSuffix("/"))
            }
            if (!dest.safe()) throw IOException("Unexpected symbolic link in workspace: $dest")
            val old = localResource(resource, dest)
            if (old != null && old.dir != source && old.dir != dest) {
                throw IOException("Local workspace has a different inaccessible directory: $id")
            }
            if (source == dest) continue
            resource.value.put("path", dest.path)
            val sessions = row.getJSONArray("sessionIds")
            if (row.has("defaultEnvironmentId")) {
                val paths = byWorkspace.getOrPut(id) {
                    val mapping = mutableMapOf<String, String>()
                    for (i in 0 until sessions.length()) environmentMoves[sessions.getString(i)] = mapping
                    mapping
                }
                paths[source.path] = dest.path
            } else {
                for (i in 0 until sessions.length()) {
                    val session = sessions.getString(i)
                    sessionMoves[session] = SessionHeaderMove.Move(session, source.path, dest.path)
                }
            }
            // A stale local grant would otherwise win the merge over the private fallback.
            if (old?.dir == source) old.value.put("path", dest.path)
        }
        return Restore(local?.toString(), backup?.toString(), roots, sessionMoves, environmentMoves)
    }
}
