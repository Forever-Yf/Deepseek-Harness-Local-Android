package app.dsh.mobile.engine

import java.io.IOException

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
    private val log = Regex("""sessions/[^/]+/([A-Za-z0-9_-]+)/session\.v4\.jsonl(?:\.zstd)?""")
    private val keys = mutableMapOf<String, String>()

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

    fun index(names: Set<String>) {
        if (moves.isEmpty() && environments.isEmpty()) return
        val indices = java.util.IdentityHashMap<Map<String, String>, Map<String, List<String>>>()
        for (name in names) {
            val id = log.matchEntire(name)?.groupValues?.get(1) ?: continue
            // v3 sessions keep their original cwd even if the main resource changes.
            // Leave a previous cwd (or _no-cwd) alone. v2 still requires an exact match.
            val candidates = environments[id]
            val move = if (candidates == null) moves[id] ?: continue else {
                val index = indices.getOrPut(candidates) { candidates.keys.groupBy(::key) }
                val matches = index[name.substringAfter('/').substringBefore('/')] ?: continue
                val from = matches.singleOrNull() ?: throw IOException("Ambiguous workspace for session: $id")
                SessionHeaderMove.Move(id, from, candidates.getValue(from)).also { moves[id] = it }
            }
            val source = "sessions/${key(move.from)}/$id/"
            val target = "sessions/${key(move.to)}/$id/"
            if (!name.startsWith(source)) throw IOException("Unexpected session location: $id")
            prefixes[source] = target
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
        if (moves.isEmpty()) null else log.matchEntire(name)?.let { moves[it.groupValues[1]] }
}
