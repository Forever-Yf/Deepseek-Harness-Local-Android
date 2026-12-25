package app.dsh.mobile.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * DSH checks both the header's working directory and the enclosing project key.
 * Redirect only session IDs actually assigned to a relocated workspace.
 */
internal class BackupSessionPaths(
    legacyMoves: Map<String, SessionHeaderMove.Move>,
    private val environments: Map<String, Map<String, String>> = emptyMap(),
) {
    val moves = legacyMoves.toMutableMap()
    private val prefixes = mutableMapOf<String, String>()
    private val log = Regex("""sessions/[^/]+/([A-Za-z0-9_.~-]+)/session\.v4\.jsonl(?:\.zstd)?""")
    private val keys = mutableMapOf<String, String>()

    private data class Target(val source: String, val destination: File)
    private val targets = mutableMapOf<String, Target>()
    private val escaped = Regex("~([0-9A-F]{4})")
    private fun decode(folder: String): String = escaped.replace(folder) {
        it.groupValues[1].toInt(16).toChar().toString()
    }

    val newLogs = mutableSetOf<String>()

    // Same UTF-16 escaping and 255-byte component limit as DSH's projectKey().
    private fun key(path: String): String = keys.getOrPut(path) {
        val value = buildString {
            var separator = false
            for (c in path) {
                if (c == '/' || c == '\\' || c == ':') {
                    if (!separator) append('-')
                    separator = true
                } else {
                    separator = false
                    if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._-") append(c)
                    else append('~').append(c.code.toString(16).uppercase().padStart(4, '0'))
                }
            }
        }.trimStart('-').ifEmpty { "root" }
        "--${value.take(251)}--"
    }

    fun inherit(relations: SessionRelations, names: Set<String>) {
        val queue = ArrayDeque(moves.keys)
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            val move = moves.getValue(parent)
            for ((child, edge) in relations.children(parent)) {
                if (child in moves || child in environments || !relations.matches(child, edge)) continue
                val folder = BackupSessionFormat.segment(child)
                val prefix = "sessions/${key(move.from)}/$folder/"
                if (prefix + "session.v4.jsonl.zstd" !in names) continue
                moves[child] = move.copy(id = child)
                prefixes[prefix] = "sessions/${key(move.to)}/$folder/"
                queue.addLast(child)
            }
        }
    }

    fun index(names: Set<String>) {
        if (moves.isEmpty() && environments.isEmpty()) return
        val indices = java.util.IdentityHashMap<Map<String, String>, Map<String, List<String>>>()
        for (name in names) {
            val folder = log.matchEntire(name)?.groupValues?.get(1) ?: continue
            val id = decode(folder)
            if (BackupSessionFormat.segment(id) != folder) continue
            // v3 sessions keep their original cwd even if the main resource changes.
            // Leave a previous cwd (or _no-cwd) alone. v2 still requires an exact match.
            val candidates = environments[id]
            val move = if (candidates == null) moves[id] ?: continue else {
                val index = indices.getOrPut(candidates) { candidates.keys.groupBy(::key) }
                val matches = index[name.substringAfter('/').substringBefore('/')] ?: continue
                val from = matches.singleOrNull() ?: throw IOException("Ambiguous workspace for session: $id")
                SessionHeaderMove.Move(id, from, candidates.getValue(from)).also { moves[id] = it }
            }
            val source = "sessions/${key(move.from)}/$folder/"
            val target = "sessions/${key(move.to)}/$folder/"
            if (!name.startsWith(source)) throw IOException("Unexpected session location: $id")
            prefixes[source] = target
        }
    }

    // A JSONL id is global. Test the physical session directory, not only the
    // old/new v4 filenames: other generations and old cwd slugs count as well.
    fun register(root: File, name: String, dest: File, repairing: Boolean = false) {
        if (!name.startsWith("sessions/") || !BackupSessionFormat.isGeneration(dest.name)) return
        val dir = dest.parentFile ?: return
        if (dir.parentFile?.parentFile != root) return
        val target = Target(name.substringBeforeLast('/'), dir)
        val other = targets.putIfAbsent(dir.name, target)
        if (other != null && other != target) {
            throw DataExport.ImportException("Duplicate session in backup: ${dir.name}")
        }
        // Registry membership uses the unescaped id. Never use this value as a path.
        if (repairing || !dest.exists()) newLogs += decode(dir.name)
    }

    fun resetTargets() {
        targets.clear()
        newLogs.clear()
    }

    fun checkLocal(root: File) {
        if (targets.isEmpty() || Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid session directory")
        Files.newDirectoryStream(root.toPath()).use { projects ->
            for (project in projects) {
                if (!Files.isDirectory(project, NOFOLLOW_LINKS)) continue
                Files.newDirectoryStream(project).use { children ->
                    for (dir in children) {
                        val id = dir.fileName.toString()
                        val target = targets[id] ?: continue
                        if (dir == target.destination.toPath() || !Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
                        val conflict = Files.newDirectoryStream(dir).use { entries ->
                            entries.any { BackupSessionFormat.isGeneration(it.fileName.toString()) &&
                                Files.isRegularFile(it, NOFOLLOW_LINKS) }
                        }
                        if (conflict) throw DataExport.ImportException("Session already exists in another project: $id")
                    }
                }
            }
        }
    }

    fun destination(name: String): String {
        if (prefixes.isEmpty() || !name.startsWith("sessions/")) return name
        val parts = name.split('/', limit = 4)
        if (parts.size < 4) return name
        val dest = prefixes[name.dropLast(parts[3].length)] ?: return name
        return dest + parts[3]
    }

    fun move(name: String): SessionHeaderMove.Move? =
        if (moves.isEmpty()) null else log.matchEntire(name)?.let { moves[decode(it.groupValues[1])] }
}
