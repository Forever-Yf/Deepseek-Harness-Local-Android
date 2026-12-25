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
        val pkg = backup.resolve("lib/node_modules/@deepseek-ai/dsh/package.json")
        if (!pkg.isFile) return false
        return runCatching {
            val version = JSONObject(pkg.readText()).getString("version")
            val old = version.substringBefore('.').toInt() == 0 &&
                version.substringAfter('.').substringBefore('.').toInt() < 4
            if (!old) return@runCatching false
            // The runtime marker survives an engine stop. When its location is unknown,
            // don't assume a stale default registry is the one a legacy runtime would see.
            val registry = BackupStorage.registry(files.resolve("dsh-home"))
            if (java.nio.file.Files.notExists(registry.toPath())) return@runCatching false
            if (!registry.isFile || registry.length() > 8L * 1024 * 1024) return@runCatching true
            JSONObject(registry.readText()).getJSONObject("unit").getInt("version") >= 3
        }.getOrDefault(true)
    }
}


/**
 * Plain integers remain readable from older installs: N failed starts and
 * one unconfirmed launch in flight. "idle:N" keeps the same failure count
 * between installation and launch, or after an intentional stop. Neither
 * transition releases the rollback copy. Only markHealthy does that.
 */
internal object RuntimeTrial {
    private const val IDLE = "idle:"

    private fun count(value: String): Int =
        value.substringAfterLast(':').toIntOrNull()?.coerceIn(0, 2) ?: 0

    fun pause(value: String): String = IDLE + count(value)
    fun arm(value: String, bootId: String): String = "run:$bootId:${count(value)}"
    fun owned(value: String, bootId: String): Boolean = value.startsWith("run:$bootId:")
    fun failures(value: String): Int =
        if (value.startsWith(IDLE)) count(value) else count(value) + 1
}
