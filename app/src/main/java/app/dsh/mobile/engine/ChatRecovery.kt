package app.dsh.mobile.engine

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 对话恢复（v1.4.4，用户需求：「设置里直接添加对话恢复功能，自动检索并恢复之前的对话」）。
 *
 * ## 为什么需要
 * 引擎把「哪些会话归哪个工作区」记在 `$DSH_HOME/storages/workspace.json` 里
 * （每个工作区一个 `sessionIds` 数组）。而会话本体是磁盘上的
 * `sessions/<cwd-slug>/<session-id>/session.v4.jsonl.zstd`。
 *
 * 两处数据是**分开维护**的，一旦出现下面的情况，会话文件还在、但列表里看不到：
 *
 *   · 从旧版本升级 / 换机恢复 / 手动拷回 `dshdata` 目录；
 *   · 数据迁移搬到新位置后，注册表没跟着更新；
 *   · 某次异常退出导致注册表写了一半。
 *
 * 用户看到的就是「对话没了」。实际上文件都在，只是**没登记**。
 *
 * ## 本类做什么
 * [scan] 读取会话投影缓存，与注册表中的会话及归档记录比对。
 * [recover] 只补登记，不移动或改写日志。0.4 的工作区可以同名、同目录，
 * 有环境记录时按环境归位。旧会话只在主目录对应唯一工作区时才按路径归位。
 */
object ChatRecovery {

    private const val TAG = "ChatRecovery"
    private const val SESSION_FILE = "session.v4.jsonl.zstd"

    /** 磁盘上一个尚未登记的会话。 */
    data class Orphan(
        val sessionId: String,
        val cwd: String,
        val createdAt: Long,
        val file: File,
        val environmentId: String? = null,
    )

    /** 扫描结果。 */
    data class ScanResult(
        val orphans: List<Orphan>,
        /** 已在注册表里的会话数（用于 UI 展示「共找到 N 个，其中 M 个未登记」） */
        val registeredCount: Int,
        val totalOnDisk: Int,
    )

    /**
     * 扫描「磁盘上有、注册表里没有」的会话。
     *
     * 全部在调用线程同步执行，调用方负责放到后台线程（UI 侧用 Thread）。
     */
    fun scan(ctx: Context): ScanResult {
        val home = EngineConfig.dshHome(ctx)
        val result = scan(home) { logs ->
            SessionListRebuild.inspect(EngineConfig.nodeBin(ctx), home.canonicalFile, ctx.cacheDir, logs)
        }
        Log.i(TAG, "scan: onDisk=${result.totalOnDisk} registered=${result.registeredCount} orphans=${result.orphans.size}")
        return result
    }

    internal fun scan(
        home: File,
        replay: ((List<File>) -> Map<File, ChatProjectionMetadata>)? = null,
    ): ScanResult {
        val root = readRegistry(home)
        val registered = root?.let(::registeredSessionIds).orEmpty()
        val legacy = root != null && WorkspaceRegistrySchema.version(root) == 2
        val pending = linkedMapOf<File, String>()
        // EngineConfig can externalise sessions/ through an app-managed link.
        // Resolve that root once and never follow links within the project tree.
        val sessionsRoot = File(home, "sessions").canonicalFile
        val cache = BackupStorage.root(home).resolve("session_projcache/sessions")
        val orphans = mutableListOf<Orphan>()
        var total = 0

        fun collect(id: String, file: File, meta: ChatProjectionMetadata) {
            if (meta.standalone || GuestPaths.absolute(meta.cwd) == null) return
            orphans += Orphan(id, meta.cwd, meta.createdAt ?: file.lastModified(), file, meta.environmentId)
        }

        fun inspect(id: String, file: File) {
            total++
            if (id in registered) return
            val meta = ChatProjectionMetadata.read(cache, id)
            // A v7 title-only checkpoint (including old Android backups) says
            // nothing about ownership. Never infer a v3 environment from its cwd.
            if (replay != null && file.name == SESSION_FILE && !legacy && meta?.legacy != true) {
                // A fresh environment checkpoint still cannot identify a hidden
                // subagent. Re-read the header before offering a conversation.
                pending[file] = id
            } else if (!legacy && meta?.legacy != true && file.name == SESSION_FILE &&
                ((meta?.environmentId == null && meta?.standalone != true) ||
                    File(cache, "$id.json").lastModified() < file.lastModified())) {
                pending[file] = id
            } else if (meta != null) collect(id, file, meta)
        }

        // 布局一：sessions/<slug>/<session-id>/session.v4.jsonl.zstd（当前版本）
        // 布局二：sessions/<session-id>.jsonl（极早期版本，也一并认）
        sessionsRoot.listFiles()?.forEach { top ->
            if (Files.isSymbolicLink(top.toPath())) return@forEach
            if (!top.isDirectory) {
                if (top.isFile && top.name.endsWith(".jsonl")) {
                    inspect(top.name.removeSuffix(".jsonl"), top)
                }
                return@forEach
            }
            if (top.name.startsWith(SessionTrash.LEGACY_PREFIX)) return@forEach
            val nested = top.listFiles()?.filter { !Files.isSymbolicLink(it.toPath()) && it.isDirectory } ?: emptyList()
            if (nested.isEmpty()) return@forEach
            for (dir in nested) {
                val f = File(dir, SESSION_FILE)
                if (Files.isSymbolicLink(f.toPath()) || !f.isFile) continue
                inspect(BackupSessionFormat.sessionId(dir.name) ?: continue, f)
            }
        }

        if (pending.isNotEmpty() && replay != null) {
            val verified = replay(pending.keys.toList())
            for ((file, id) in pending) {
                val meta = verified[file] ?: continue
                if (meta.environmentId != null) collect(id, file, meta)
            }
        }
        return ScanResult(orphans.sortedByDescending { it.createdAt }, registered.size, total)
    }

    internal data class Preview(val eligible: List<Orphan>, val skipped: Int)

    internal fun preview(ctx: Context): Preview {
        val found = scan(ctx).orphans
        val file = BackupStorage.registry(EngineConfig.dshHome(ctx))
        val root = if (file.exists()) JSONObject(file.readText()) else newRegistry()
        return preview(root, found) { EngineConfig.guestToHost(ctx, it) }
    }

    // Use the write path on an isolated snapshot so missing environment owners,
    // ambiguous directories and already registered conversations do not inflate
    // the number offered for recovery.
    internal fun preview(root: JSONObject, found: List<Orphan>, mapGuest: (String) -> String?): Preview {
        val eligible = mutableListOf<Orphan>()
        attachOrphans(JSONObject(root.toString()), found, { eligible.add(it) }, mapGuest)
        return Preview(eligible, found.size - eligible.size)
    }

    internal fun stillEligible(confirmed: List<Orphan>, latest: List<Orphan>): List<Orphan> {
        val remaining = latest.toHashSet()
        return confirmed.filter { remaining.remove(it) }
    }

    /**
     * 恢复：把扫描到的会话登记回工作区注册表。
     *
     * @returns 实际新增的会话数
     */
    fun recover(ctx: Context, orphans: List<Orphan>): Int {
        if (orphans.isEmpty()) return 0
        // The engine is stopped now. A session can have changed owners or
        // disappeared while confirmation was visible. Never expand that consent.
        val confirmed = stillEligible(orphans, scan(ctx).orphans)
        if (confirmed.isEmpty()) return 0
        val home = EngineConfig.dshHome(ctx)
        val registryFile = BackupStorage.registry(home)
        val root: JSONObject
        if (registryFile.isFile) {
            root = runCatching { JSONObject(registryFile.readText()) }.getOrElse {
                throw java.io.IOException("Cannot read workspace registry")
            }
        } else {
            // 注册表不存在：按引擎的最小结构新建
            root = newRegistry()
            registryFile.parentFile!!.mkdirs()
        }

        val added = runCatching {
            attachOrphans(root, confirmed) { EngineConfig.guestToHost(ctx, it) }
        }.getOrElse {
            throw java.io.IOException("Cannot update workspace registry")
        }
        if (added == 0) return 0

        // Both screens use DshApp.withEngineStopped. Leave the original intact
        // if the backup or the atomic replacement fails.
        if (registryFile.isFile) {
            registryFile.copyTo(File(registryFile.parentFile, "workspace.json.before-recover"), overwrite = true)
        }
        val tmp = File.createTempFile(".workspace-recover-", ".tmp", registryFile.parentFile)
        try {
            tmp.writeText(root.toString(2) + "\n", StandardCharsets.UTF_8)
            Files.move(tmp.toPath(), registryFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Log.i(TAG, "recovered $added session(s)")
            // 记下写入后的状态，供 verifyNotOverwritten() 在重启前确认引擎没抢写
            runCatching {
                File(registryFile.parentFile, ".workspace.json.recover-stamp")
                    .writeText(registryFile.length().toString() + "|" + registryFile.lastModified().toString())
            }
        } finally {
            tmp.delete()
        }
        return added
    }

    /**
     * 恢复是否仍然存在（未被运行中的引擎覆盖）。
     *
     * ## 为什么需要
     * 引擎把 `workspace.json` 当独占文件：启动时读一次进内存，之后每次变更整份
     * 写回。所以**在引擎运行期间改这个文件，改动很快会被抹掉** —— 用户实测
     * 13:04 写进 7 个工作区，13:07 就被回落到 1 个，日志里没有任何记录。
     *
     * 因此正确流程是：**先停引擎 → 恢复 → 再启动引擎**。调用方在恢复后如果
     * 发现引擎仍在运行，应当提示用户重启；本方法用于恢复完成后再确认一次。
     *
     * @returns true 表示恢复的内容还在；false 表示已被覆盖（需要重做并重启引擎）
     */
    fun verifyStillPresent(ctx: Context, expectedSessions: Int): Boolean = runCatching {
        val home = EngineConfig.dshHome(ctx)
        val registered = registeredSessionIds(home)
        registered.size >= expectedSessions
    }.getOrDefault(false)

    // ── 内部 ────────────────────────────────────────────────────────────────

    internal fun newRegistry() = JSONObject().apply {
        put("unit", JSONObject().put("name", "workspace").put("version", 3))
        put("global", JSONObject().put("initialized", true).put("workspaceIds", JSONArray())
            .put("archivedSessionIds", JSONArray()).put("pinnedSessionIds", JSONArray()))
        put("tables", JSONObject().put("workspaces", JSONObject()).put("environments", JSONObject()))
    }

    // Only the stopped engine's latest registry can establish whether a scanned
    // session is still unowned. An in-progress mutation belongs to the engine.
    internal fun attachOrphans(
        root: JSONObject,
        orphans: List<Orphan>,
        onAttach: (Orphan) -> Unit = {},
        mapGuest: (String) -> String?,
    ): Int {
        WorkspaceRegistrySchema.validate(root)
        val legacy = WorkspaceRegistrySchema.version(root) == 2
        val global = root.getJSONObject("global")
        if (global.has("pendingMutation") || (!legacy && !global.getBoolean("initialized"))) return 0
        val tables = root.getJSONObject("tables")
        val rows = tables.optJSONObject("workspaces") ?: JSONObject().also { tables.put("workspaces", it) }
        val ids = global.optJSONArray("workspaceIds") ?: JSONArray().also { global.put("workspaceIds", it) }
        if (legacy) {
            // Older Android restores could omit the order, which the Host requires.
            val known = (0 until ids.length()).map { ids.optString(it) }.toMutableSet()
            for (id in rows.keys()) if (known.add(id)) ids.put(id)
        }
        val registered = registeredSessionIds(root).toMutableSet()
        val byEnvironment = mutableMapOf<String, String>()
        val byCwd = mutableMapOf<String, MutableList<String>>()
        for (id in rows.keys()) {
            val row = rows.getJSONObject(id)
            val path = WorkspaceRegistrySchema.paths(root, row).first()
            byCwd.getOrPut(norm(mapGuest(path) ?: path)) { mutableListOf() }.add(id)
            (row.opt("defaultEnvironmentId") as? String)?.let { byEnvironment[it] = id }
        }

        val now = isoNow()
        var added = 0
        for (orphan in orphans) {
            if (orphan.sessionId.isBlank() || orphan.sessionId in registered) continue
            val cwd = mapGuest(orphan.cwd) ?: orphan.cwd
            if (GuestPaths.absolute(cwd) == null) continue
            val key = norm(cwd)
            val environmentId = orphan.environmentId
            val id = if (environmentId != null) {
                // A moved workspace retains its id. Do not reassign a removed
                // environment's session to a different owner at the old path.
                byEnvironment[environmentId] ?: continue
            } else {
                val candidates = byCwd[key]
                if (candidates != null) candidates.singleOrNull() ?: continue
                else {
                    val newId = java.util.UUID.randomUUID().toString()
                    val row = JSONObject().put("title", File(cwd).name.ifBlank { cwd })
                        .put("sessionIds", JSONArray()).put("createdAt", now).put("updatedAt", now)
                    WorkspaceRegistrySchema.addDirectory(root, row, cwd)
                    rows.put(newId, row)
                    ids.put(newId)
                    byCwd[key] = mutableListOf(newId)
                    newId
                }
            }
            val row = rows.getJSONObject(id)
            val current = row.getJSONArray("sessionIds")
            val updated = JSONArray().put(orphan.sessionId)
            for (i in 0 until current.length()) updated.put(current.getString(i))
            row.put("sessionIds", updated).put("updatedAt", now)
            registered.add(orphan.sessionId)
            onAttach(orphan)
            added++
        }
        WorkspaceRegistrySchema.validate(root)
        return added
    }

    private fun readRegistry(home: File): JSONObject? {
        val f = BackupStorage.registry(home)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    /** 注册表里已登记的所有 session id（含归档的）。 */
    private fun registeredSessionIds(home: File): Set<String> =
        readRegistry(home)?.let(::registeredSessionIds).orEmpty()

    private fun registeredSessionIds(root: JSONObject): Set<String> {
        val out = HashSet<String>()
        val tables = root.optJSONObject("tables")?.optJSONObject("workspaces") ?: return out
        for (wid in tables.keys().asSequence().toList()) {
            val ws = tables.optJSONObject(wid) ?: continue
            val arr = ws.optJSONArray("sessionIds") ?: continue
            for (i in 0 until arr.length()) arr.optString(i).takeIf(String::isNotBlank)?.let(out::add)
        }
        root.optJSONObject("global")?.optJSONArray("archivedSessionIds")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf(String::isNotBlank)?.let(out::add)
        }
        return out
    }

    /** 路径规整：统一分隔符、去尾斜杠、忽略大小写差异（POSIX 上大小写敏感，但这里只做等值判断）。 */
    private fun norm(p: String): String {
        // 引擎的 workspace path 是 fs.realpath 规范化后的值；会话 header 的 cwd
        // 是 process.cwd()（软链下二者字符串不同）。必须 realpath 后才能比较，
        // 否则同一个工作区会被判成两个，进而新建重复工作区（审查第 9 条）。
        val resolved = runCatching { File(p).canonicalPath }.getOrNull()
        return (resolved ?: p).trim().replace(File.separatorChar, '/').trimEnd('/')
    }

    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(Date())
}
