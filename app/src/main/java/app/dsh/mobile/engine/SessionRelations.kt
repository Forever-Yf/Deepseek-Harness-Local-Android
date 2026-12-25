package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** A child belongs to a selected conversation only with evidence in BOTH logs.
 * The registry deliberately does not contain subagents. Do not add them to it.
 * Only active generation facts count; a fork's inherited catalog isn't its own. */
internal class SessionRelations {
    data class Edge(val parent: String, val createdAt: Long)
    private class Header(
        val source: String, val generation: Long, val createdAt: Long, val parent: String?,
        val children: MutableMap<String, Edge> = linkedMapOf(),
    )

    private val headers = mutableMapOf<String, Header>()

    fun add(source: String, fields: JSONArray) {
        val id = fields.getString(3)
        val old = headers[id]
        when (fields.getString(2)) {
            "header" -> {
                val generation = source.substringAfterLast('/').substringAfter("session.v", "")
                    .substringBefore('.').toLongOrNull() ?: 0L
                if (old != null) {
                    if (old.source.substringBeforeLast('/') != source.substringBeforeLast('/')) {
                        throw DataExport.ImportException("Duplicate session location")
                    }
                    if (generation <= old.generation) return
                }
                headers[id] = Header(source, generation, fields.optLong(4, -1), fields.opt(5) as? String)
            }
            "catalog" -> if (old != null && old.source == source) {
                val child = fields.getString(4)
                old.children[child] = Edge(id, fields.getLong(5))
            }
            else -> throw DataExport.ImportException(BackupSessionFormat.ERROR)
        }
    }

    fun children(id: String): Map<String, Edge> = headers[id]?.children.orEmpty()

    fun matches(child: String, edge: Edge): Boolean {
        val header = headers[child] ?: return false
        return header.parent == edge.parent && header.createdAt == edge.createdAt
    }

    /** Discover by inventory, not by appending IDs from catalog events to a path. */
    fun expand(
        roots: Set<String>, registry: String?, candidates: Map<String, List<File>>,
        inspect: (List<File>) -> Unit,
    ) {
        if (roots.none { children(it).isNotEmpty() }) return
        val registered = mutableSetOf<String>()
        val workspaces = registry?.let { JSONObject(it).getJSONObject("tables").optJSONObject("workspaces") }
        if (workspaces != null) for (id in workspaces.keys()) {
            val row = workspaces.getJSONObject(id).getJSONArray("sessionIds")
            for (i in 0 until row.length()) registered.add(row.getString(i))
        }
        val included = registered.apply { addAll(roots) }
        var current = roots
        while (current.isNotEmpty()) {
            val next = linkedMapOf<String, Edge>()
            val batch = mutableListOf<File>()
            for (parent in current) for ((child, edge) in children(parent)) {
                if (child in included) continue
                val dirs = candidates[BackupSessionFormat.segment(child)] ?: continue // A deleted child need not exist anymore.
                val dir = dirs.singleOrNull() ?: throw DataExport.ExportException("Ambiguous subagent session")
                if (dir.canonicalFile != dir || !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                    throw DataExport.ExportException("Subagent directory changed during export")
                }
                val files = dir.listFiles() ?: throw DataExport.ExportException("Cannot list subagent session")
                val logs = files.filter { BackupSessionFormat.isGeneration(it.name) }
                if (logs.isEmpty()) continue
                if (logs.any { it.canonicalFile != it || !Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }) {
                    throw DataExport.ExportException("Invalid subagent log")
                }
                if (next.put(child, edge) != null) throw DataExport.ExportException("Ambiguous subagent parent")
                batch.addAll(logs)
            }
            if (batch.isEmpty()) break
            inspect(batch)
            for ((child, edge) in next) {
                if (!matches(child, edge)) throw DataExport.ExportException("Inconsistent subagent relationship")
            }
            included.addAll(next.keys)
            current = next.keys
        }
    }
}
