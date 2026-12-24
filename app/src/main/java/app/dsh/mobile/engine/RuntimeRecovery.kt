package app.dsh.mobile.engine

import org.json.JSONObject
import java.io.File

/** Applies to automatic rollback only. Never rewrite the user's workspace or profile. */
internal object RuntimeRecovery {
    private fun marker(files: File) = File(files, ".failed-bundled-runtime")

    private fun identity(runtime: RuntimeInstaller.RuntimeInfo) =
        "${runtime.version}/${runtime.builtAt}/${runtime.sha256.orEmpty()}"

    fun rejected(files: File, runtime: RuntimeInstaller.RuntimeInfo): Boolean {
        val file = marker(files)
        return runtime.bundled && file.isFile && file.readText() == identity(runtime)
    }

    fun reject(files: File, runtime: RuntimeInstaller.RuntimeInfo) {
        if (runtime.bundled) marker(files).writeText(identity(runtime))
    }

    fun wouldDowngradeWorkspace(files: File, backup: File): Boolean {
        val registry = files.resolve("dsh-home/storages/workspace.json")
        val pkg = backup.resolve("lib/node_modules/@deepseek-ai/dsh/package.json")
        if (!registry.isFile || !pkg.isFile) return false
        return runCatching {
            val version = JSONObject(pkg.readText()).getString("version")
            val old = version.substringBefore('.').toInt() == 0 &&
                version.substringAfter('.').substringBefore('.').toInt() < 4
            if (!old) return@runCatching false
            if (registry.length() > 8L * 1024 * 1024) return@runCatching true
            JSONObject(registry.readText()).optJSONObject("unit")?.optInt("version") == 3
        }.getOrDefault(true)
    }
}
