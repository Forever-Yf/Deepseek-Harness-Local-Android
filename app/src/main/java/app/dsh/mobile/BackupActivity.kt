package app.dsh.mobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.dsh.mobile.engine.BackupLimits
import app.dsh.mobile.engine.BackupSizeException
import app.dsh.mobile.engine.ChatImportLayer
import app.dsh.mobile.engine.ChatRecovery
import app.dsh.mobile.engine.EngineConfig
import app.dsh.mobile.engine.RuntimePatchArchive
import app.dsh.mobile.engine.WorkspaceExportRequest
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.CompletableFuture

/** Separate, explicit document export. Never put engine code in the normal data ZIP. */
internal fun android.content.Context.exportRuntimePatches(uri: Uri) {
    require(uri.scheme == "content")
    try {
        checkNotNull(contentResolver.openOutputStream(uri)).use { stream ->
            RuntimePatchArchive.export(noBackupFilesDir, stream)
        }
    } catch (error: Exception) {
        runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
        throw error
    }
}

/** Only display bounded identifiers produced by backup validation, never a log row. */
internal fun android.content.Context.backupDiagnostic(message: String?): String? {
    val parts = message?.split(':', limit = 3) ?: return null
    val label = when (parts.first()) {
        "backup_no_content" -> R.string.backup_no_content
        "backup_flat_log" -> R.string.backup_flat_log
        "backup_session_invalid" -> R.string.backup_bad_session
        "backup_session_tail" -> R.string.backup_truncated_session
        "backup_attachment_missing" -> R.string.backup_missing_attachment
        "backup_attachment_alias" -> R.string.backup_missing_alias
        "backup_crc" -> R.string.backup_bad_crc
        else -> return null
    }
    val details = mutableListOf<String>()
    val key = parts.getOrNull(1).orEmpty()
    if (parts.first() == "backup_crc") {
        val name = key.substringAfterLast('/').substringAfterLast('\\')
        if (name.matches(Regex("""[\p{L}\p{M}\p{N} ._~()\-]{1,128}"""))) details.add(name)
    } else {
        if (key.matches(Regex("[A-Za-z0-9_.~-]{1,255}"))) details.add(key)
        parts.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 }?.let {
            details.add(getString(R.string.backup_error_line, it))
        }
    }
    return (listOf(getString(label)) + details).joinToString(" · ")
}

/** Both restore entry points run on a worker. Never keep the engine stopped after the host closes. */
internal class RestorePrompt(private val activity: android.app.Activity) {
    // Accessed only on the main thread.
    private var closed = false
    private var cancelPending: (() -> Unit)? = null

    fun confirm(code: String): Boolean {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        val (question, action) = when (code.substringBefore(':')) {
            "backup_session_tail" -> R.string.backup_tail_question to R.string.backup_restore_prefix
            "backup_attachment_missing", "backup_attachment_alias" ->
                R.string.backup_attachment_question to R.string.backup_restore_rest
            else -> return false
        }
        val answer = CompletableFuture<Boolean>()
        activity.runOnUiThread {
            val diagnostic = activity.backupDiagnostic(code)
            if (closed || activity.isFinishing || activity.isDestroyed || diagnostic == null || cancelPending != null) {
                answer.complete(false)
                return@runOnUiThread
            }
            runCatching {
                var approved = false
                val dialog = app.dsh.mobile.ui.DshDialog(activity)
                    .title(R.string.setting_import_data)
                    .message(diagnostic + "\n\n" + activity.getString(question))
                    .negative(R.string.action_cancel)
                    .positive(action) { approved = true }
                    .onDismiss {
                        cancelPending = null
                        answer.complete(approved)
                    }
                    .show()
                cancelPending = {
                    answer.complete(false)
                    dialog.dismiss()
                }
            }.onFailure { answer.complete(false) }
        }
        return answer.get()
    }

    fun close() {
        closed = true
        cancelPending?.invoke()
        cancelPending = null
    }
}

/**
 * 备份与恢复（v1.4.46）：从设置主页数据区收拢的低频数据操作子页。
 *
 * 四个条目：导出数据（系统文件选择器）、导入数据（合并式恢复，不覆盖现有）、
 * 恢复对话（扫描未登记的会话）、配置文件（常用配置直接编辑）。
 * 原来的交互与线程语义全部原样迁移 —— 只是换了个入口页。
 */
class BackupActivity : ThemedActivity() {
    /** 属于设置体系：启用「设置页背景图」（见 ThemedActivity.usesSettingsBackground）。 */
    override val usesSettingsBackground: Boolean get() = true


    /** 导出行的副标题（进度 / 结果都写在这里，与「对话恢复」行同一交互） */
    private var exportSub: TextView? = null

    /** 导入行的副标题（v1.4.29） */
    private var importSub: TextView? = null
    @Volatile private var importing = false
    @Volatile private var exporting = false
    private var recovering = false
    private val workspacePicker = WorkspaceExportPicker(this)
    private val restorePrompt = RestorePrompt(this)
    private var pendingWorkspaces: WorkspaceExportRequest? = null

    override fun onSaveInstanceState(outState: Bundle) {
        pendingWorkspaces?.let { request ->
            outState.putStringArrayList(PENDING_WORKSPACES, ArrayList(request.selected))
            outState.putStringArrayList(PENDING_EXCLUDED, ArrayList(request.candidates - request.selected))
            outState.putBoolean(PENDING_ALL_CHATS, request.allChats)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        restorePrompt.close()
        workspacePicker.close()
        super.onDestroy()
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OrientationPrefs.applyToSettingsPage(this)
        setContentView(R.layout.activity_backup)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        pendingWorkspaces = savedInstanceState?.let { state ->
            val selected = state.getStringArrayList(PENDING_WORKSPACES)?.toSet() ?: return@let null
            val excluded = state.getStringArrayList(PENDING_EXCLUDED) ?: return@let null
            if (!state.containsKey(PENDING_ALL_CHATS)) return@let null
            WorkspaceExportRequest(selected, selected + excluded, state.getBoolean(PENDING_ALL_CHATS))
        }
        exportSub = findViewById(R.id.txtExportSub)
        findViewById<LinearLayout>(R.id.rowExportData).setOnClickListener {
            if (recovering || exporting || importing || pendingWorkspaces != null || workspacePicker.busy) return@setOnClickListener
            fun failed(error: Throwable) {
                pendingWorkspaces = null
                exportSub?.text = getString(R.string.export_failed, sizeError(error) ?: error.message ?: error.javaClass.simpleName)
            }
            workspacePicker.show(onFailure = ::failed) { selected ->
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                val pick = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip")
                    .putExtra(Intent.EXTRA_TITLE, "dsh-backup-$stamp.zip")
                pendingWorkspaces = selected
                runCatching { startActivityForResult(pick, REQ_EXPORT) }.onFailure(::failed)
            }
        }

        // —— 数据导入（v1.4.29，issue #31 第二步）：合并式恢复，不覆盖现有数据 ——
        importSub = findViewById(R.id.txtImportSub)
        findViewById<LinearLayout>(R.id.rowImportData).setOnClickListener {
            if (recovering || importing || exporting || pendingWorkspaces != null || workspacePicker.busy) return@setOnClickListener
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
            runCatching { startActivityForResult(pick, REQ_IMPORT) }.onFailure {
                importSub?.text = getString(R.string.import_failed, it.message ?: it.javaClass.simpleName)
            }
        }

        findViewById<LinearLayout>(R.id.rowRuntimePatches).apply {
            if (RuntimePatchArchive.list(noBackupFilesDir).isNotEmpty()) {
                visibility = android.view.View.VISIBLE
                setOnClickListener {
                    if (recovering || exporting || importing || pendingWorkspaces != null || workspacePicker.busy) {
                        return@setOnClickListener
                    }
                    val pick = Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/zip")
                        .putExtra(Intent.EXTRA_TITLE, "dsh-engine-changes.zip")
                    runCatching { startActivityForResult(pick, REQ_PATCHES) }.onFailure {
                        Toast.makeText(this@BackupActivity, R.string.runtime_patches_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        // —— 配置文件（v1.4.29，issue #25）：列出常用配置，点哪个开哪个 ——
        findViewById<LinearLayout>(R.id.rowConfigFiles).setOnClickListener {
            showConfigFilePicker()
        }
        // 还没有配置文件（引擎没启动过）：行先显示为不可用态，点了弹窗说明原因
        SettingUi.setRowAvailable(findViewById(R.id.rowConfigFiles), configCandidates().isNotEmpty())

        // —— 对话恢复（v1.4.4）：扫描未登记进工作区的会话，确认后登记回去 ——
        val recoverSub = findViewById<TextView>(R.id.txtRecoverSub)
        findViewById<LinearLayout>(R.id.rowRecoverChats).setOnClickListener {
            if (recovering || exporting || importing || pendingWorkspaces != null || workspacePicker.busy) {
                return@setOnClickListener
            }
            recovering = true
            recoverSub.text = getString(R.string.recover_scanning)
            fun failure() = getString(R.string.recover_failed, getString(R.string.file_editor_read_failed))
            Thread({
                val plan = runCatching { ChatRecovery.preview(this) }.getOrNull()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    recovering = false
                    if (plan == null) {
                        recoverSub.text = failure()
                        return@runOnUiThread
                    }
                    val count = plan.eligible.size
                    val skipped = if (plan.skipped > 0) getString(R.string.recover_skip_unmapped, plan.skipped) else ""
                    if (count == 0) {
                        recoverSub.text = skipped.ifEmpty { getString(R.string.recover_none) }
                        return@runOnUiThread
                    }
                    val prompt = listOf(getString(R.string.recover_confirm, count), skipped)
                        .filter { it.isNotBlank() }.joinToString("\n")
                    recoverSub.text = prompt
                    app.dsh.mobile.ui.DshDialog(this)
                        .title(R.string.setting_recover_chats)
                        .message(prompt)
                        .positive(R.string.recover_confirm_yes) {
                            if (recovering || importing || exporting) return@positive
                            recovering = true
                            recoverSub.text = getString(R.string.recover_scanning)
                            Thread({
                                val result = runCatching {
                                    (application as DshApp).withEngineStopped {
                                        ChatRecovery.recover(this, plan.eligible)
                                    }
                                }
                                runOnUiThread finish@{
                                    if (isFinishing || isDestroyed) return@finish
                                    recovering = false
                                    recoverSub.text = result.fold({ added ->
                                        buildList {
                                            add(getString(R.string.recover_done, added))
                                            if (skipped.isNotEmpty()) add(skipped)
                                            if (count > added) add(getString(R.string.recover_skip_changed, count - added))
                                            if (added > 0) add(getString(R.string.recover_restart_hint))
                                        }.joinToString("\n")
                                    }, { error ->
                                        if (error is app.dsh.mobile.engine.EngineSupervisor.MaintenanceStopException) {
                                            getString(R.string.recover_engine_busy)
                                        } else failure()
                                    })
                                }
                            }, "chat-recover-write").start()
                        }
                        .negative(R.string.action_cancel)
                        .show()
                }
            }, "chat-recover-scan").start()
        }
    }

    /** 回到本页时重新对齐朝向：外观页可能刚改过开关/偏好。 */
    override fun onResume() {
        super.onResume()
        refreshChatImport()
        // 从外观页返回时偏好可能已变（开关/朝向），重新对齐一次；值未变时是空操作
        OrientationPrefs.applyToSettingsPage(this)
    }

    private fun refreshChatImport() {
        val mode = ChatImportLayer.detect(EngineConfig.engineRoot(this))
        val runtimeHasPlugin = mode != ChatImportLayer.Mode.MISSING
        val row = findViewById<LinearLayout>(R.id.rowChatImport)
        val swChatImport = findViewById<MaterialSwitch>(R.id.swChatImport)
        // 从升级页返回时同步控件，不改写用户偏好，也不触发重启对话框。
        swChatImport.setOnCheckedChangeListener(null)
        swChatImport.isChecked = runtimeHasPlugin && DshApp.chatImportEnabled(this)
        swChatImport.isEnabled = runtimeHasPlugin
        swChatImport.visibility = if (runtimeHasPlugin) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<ImageView>(R.id.chatImportUpgrade).visibility =
            if (runtimeHasPlugin) android.view.View.GONE else android.view.View.VISIBLE
        findViewById<TextView>(R.id.txtChatImportSub).setText(when (mode) {
            ChatImportLayer.Mode.MISSING -> R.string.setting_chat_import_update
            ChatImportLayer.Mode.OPTIONAL -> R.string.setting_chat_import_sub
            ChatImportLayer.Mode.BUNDLED -> R.string.setting_chat_import_general
        })
        row.setOnClickListener {
            if (runtimeHasPlugin) swChatImport.toggle()
            else startActivity(Intent(this, UpdateSettingsActivity::class.java))
        }
        swChatImport.setOnCheckedChangeListener { _, checked ->
            DshApp.setChatImportEnabled(this, checked)
            runCatching { EngineConfig.ensureChatImportLayer(this) }
            app.dsh.mobile.ui.DshDialog(this@BackupActivity)
                .title(R.string.setting_chat_import)
                .message(R.string.setting_chat_import_restart_hint)
                .positive(R.string.action_restart_now) {
                    (application as DshApp).supervisor.restart()
                    notice(getString(R.string.engine_restarting))
                }
                .negative(R.string.action_cancel)
                .show()
        }
    }

    /**
     * 常用配置文件选择器（v1.4.29，issue #25）。
     *
     * 只列「改坏了能恢复 / 有意义」的文件 —— 全部在应用私有目录内，
     * FileEditorActivity 的路径检查天然放行：
     *  · 工作区注册表      workspace.json（列表里看不到会话时排查）
     *  · 插件 profile      profiles/web/package.json（加错插件起不来时手改）
     *
     * ⚠️ **刻意不列 AGENTS.md**（v1.7.6，用户要求）：那是系统提示词的全文，
     * 原先在这里能整份改。两个理由：
     *  1. 界面上没有任何护栏 —— 一个误删、少个空行，AI 的人设与全部规矩就没了，
     *     而用户根本不知道刚才改的是「系统提示词」，以为在编辑一个配置文件；
     *  2. 想改自定义指令有专门的入口（设置 → 自定义指令），那里只编辑用户自己
     *     追加的那一段，不会碰到随版本更新变化的内置提示词。
     * 保留这两个「结构文件」是因为它们出问题时正好需要手改，且改坏了不涉及
     * AI 行为约定（workspace.json 只是目录登记，package.json 是插件清单）。
     */
    /** 能打开的配置文件（引擎至少启动过一次才会生成）。 */
    private fun configCandidates(): List<Triple<String, java.io.File, String>> {
        val home = app.dsh.mobile.engine.EngineConfig.dshHome(this)
        return listOf(
            Triple("workspace.json", java.io.File(home, "storages/workspace.json"), "Workspace registry"),
            Triple("profile package.json", java.io.File(home, "profiles/web/package.json"), "Installed plugin list"),
        ).filter { it.second.isFile }
    }

    private fun showConfigFilePicker() {
        val candidates = configCandidates()

        if (candidates.isEmpty()) {
            app.dsh.mobile.ui.DshDialog(this)
                .icon(R.drawable.ic_note)
                .title(R.string.setting_config_files)
                .message(R.string.config_files_none)
                .positive(R.string.ob_got_it)
                .show()
            return
        }
        val labels: List<CharSequence> = candidates.map { it.first + " · " + it.third }
        app.dsh.mobile.ui.DshDialog(this)
            .title(R.string.setting_config_files)
            .choices(labels, -1) { which ->
                val f = candidates[which].second
                runCatching {
                    startActivity(
                        android.content.Intent(this, FileEditorActivity::class.java)
                            .putExtra(FileEditorActivity.EXTRA_PATH, f.absolutePath),
                    )
                }.onFailure {
                    android.widget.Toast.makeText(
                        this, getString(R.string.config_files_failed, it.message ?: "?"),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
            .negative(R.string.action_cancel)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PATCHES) {
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) return
            exporting = true
            Thread({
                val success = runCatching { exportRuntimePatches(uri) }.isSuccess
                runOnUiThread {
                    exporting = false
                    val message = if (success) R.string.runtime_patches_saved else R.string.runtime_patches_failed
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }, "runtime-patch-export").start()
            return
        }
        if (requestCode == REQ_IMPORT) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) runImport(uri)
            return
        }
        if (requestCode != REQ_EXPORT) return
        val uri = data?.data
        // Never fall back to all files if the pending selection was lost during recreation.
        val selected = pendingWorkspaces
        pendingWorkspaces = null
        if (resultCode == RESULT_OK && uri != null && selected != null) runExport(uri, selected)
    }

    // One attachment may occupy several files in the engine's content store.
    private fun extraFileCounts(attachmentFiles: Int, titleFiles: Int) = buildString {
        if (attachmentFiles > 0) append("\n").append(getString(R.string.backup_attachment_files, attachmentFiles))
        if (titleFiles > 0) append("\n").append(getString(R.string.backup_title_files, titleFiles))
    }

    /**
     * 后台导入（v1.4.29，issue #31）。合并式：不覆盖现有文件，只补缺失的。
     *
     * 先把 URI 复制到私有缓存再解包 —— ContentResolver 的流不可 seek，
     * 而 ZipFile 需要随机访问。
     */
    private fun runImport(uri: Uri) {
        importing = true
        importSub?.text = getString(R.string.import_preparing)
        Thread({
            val result = runCatching {
                val cache = java.io.File.createTempFile("restore-", ".zip", cacheDir)
                try {
                    contentResolver.openInputStream(uri)?.use { ins ->
                        BackupLimits.cache(ins, cache)
                    } ?: throw java.io.IOException("cannot open $uri")
                    var lastShown = 0L
                    (application as DshApp).restoreBackup(cache, { done, total ->
                        val now = System.currentTimeMillis()
                        if (done == total || now - lastShown >= 200) {
                            lastShown = now
                            runOnUiThread {
                                importSub?.text = getString(R.string.import_progress, done, total)
                            }
                        }
                    }, confirm = restorePrompt::confirm)
                } finally {
                    runCatching { cache.delete() }
                }
            }
            runOnUiThread {
                importing = false
                result.onSuccess { s ->
                    val restored = s.sessionFiles + s.workspaceFiles + s.attachmentFiles + s.titleFiles
                    val details = buildString {
                        append(extraFileCounts(s.attachmentFiles, s.titleFiles))
                        if (s.preservedAttachments > 0) {
                            append("\n").append(getString(R.string.backup_preserved_attachments, s.preservedAttachments))
                        }
                        if (s.preferenceCount > 0) append("\n").append(getString(R.string.import_preferences_done, s.preferenceCount))
                        if (s.skipped.isNotEmpty()) append("\n").append(getString(R.string.import_skipped, s.skipped.size))
                    }
                    importSub?.text = getString(
                        R.string.import_done, s.sessionFiles, s.workspaceFiles, s.overwritten,
                    ) + details
                    if (restored > 0 || s.registryChanged) {
                        val body = if (restored == 0) getString(R.string.import_registry_changed)
                            else getString(R.string.import_done_body, restored)
                        app.dsh.mobile.ui.DshDialog(this)
                            .title(R.string.import_done_title)
                            .message(body + details)
                            .positive(R.string.ob_got_it)
                            .show()
                    }
                }.onFailure { e ->
                    val msg = e.message.orEmpty()
                    val text = sizeError(e) ?: backupDiagnostic(msg) ?: when (msg) {
                        "not_a_zip" -> getString(R.string.import_err_not_zip)
                        "encrypted_zip" -> getString(R.string.import_err_encrypted)
                        app.dsh.mobile.engine.BackupSessionFormat.ERROR -> getString(R.string.import_err_session_format)
                        else -> msg.ifBlank { e.javaClass.simpleName }
                    }
                    importSub?.text = getString(R.string.import_failed, text)
                }
            }
        }, "data-import").apply { isDaemon = true }.start()
    }

    private fun sizeError(error: Throwable): String? = when ((error as? BackupSizeException)?.reason) {
        "backup_memory" -> getString(R.string.backup_memory)
        "backup_space" -> getString(R.string.backup_space)
        else -> null
    }

    /**
     * 后台导出到 [uri]。失败时删掉已创建的半成品文件，避免用户误以为备份可用。
     * 详细过程与失败原因见 engine.log 的 `[export]` 行（DataExport 负责写）。
     */
    private fun runExport(uri: Uri, selected: WorkspaceExportRequest) {
        exporting = true
        exportSub?.text = getString(R.string.export_preparing)
        Thread({
            var lastShown = 0L
            val result = runCatching {
                app.dsh.mobile.engine.DataExport.exportDocument(this, uri, selected) { done, total ->
                    // 节流：最多每 200ms 刷新一次文字，最后一个文件必刷
                    val now = System.currentTimeMillis()
                    if (done == total || now - lastShown >= 200) {
                        lastShown = now
                        runOnUiThread { exportSub?.text = getString(R.string.export_progress, done, total) }
                    }
                }
            }
            if (result.isFailure) {
                runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
            }
            runOnUiThread {
                exporting = false
                result.onSuccess { s ->
                    val done = getString(R.string.export_done, s.sessionFiles, s.workspaceFiles) +
                        extraFileCounts(s.attachmentFiles, s.titleFiles)
                    exportSub?.text = done
                    val msg = buildString {
                        append(done).append("\n\n").append(getString(R.string.export_no_creds))
                        if (!s.hasRegistry) append("\n\n").append(getString(R.string.export_no_registry))
                    }
                    if (!isFinishing && !isDestroyed) {
                        app.dsh.mobile.ui.DshDialog(this)
                            .title(R.string.setting_export_data)
                            .message(msg)
                            .positive(R.string.ob_got_it)
                            .show()
                    }
                }.onFailure { e ->
                    val failed = getString(R.string.export_failed, sizeError(e) ?: backupDiagnostic(e.message) ?: e.message ?: e.javaClass.simpleName)
                    exportSub?.text = failed
                    // 失败也弹窗：只改行内小字很容易看漏（真机实测反馈）
                    if (!isFinishing && !isDestroyed) {
                        app.dsh.mobile.ui.DshDialog(this)
                            .title(R.string.setting_export_data)
                            .message(failed + "\n\n" + getString(R.string.export_log_hint))
                            .positive(R.string.ob_got_it)
                            .show()
                    }
                }
            }
        }, "data-export").start()
    }

    private companion object {
        const val PENDING_WORKSPACES = "backup.pendingWorkspaces"
        const val PENDING_EXCLUDED = "backup.pendingExcluded"
        const val PENDING_ALL_CHATS = "backup.pendingAllChats"
        const val REQ_EXPORT = 4204
        const val REQ_IMPORT = 4205
        const val REQ_PATCHES = 4206
    }
}
