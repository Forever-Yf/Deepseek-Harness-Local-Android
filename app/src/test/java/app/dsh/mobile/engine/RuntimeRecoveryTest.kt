package app.dsh.mobile.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rejectionOnlyAppliesToTheSameBundle() {
        val failed = RuntimeInstaller.RuntimeInfo("build", 123L, true, null, emptyList(), "abc", 100, 200)
        assertFalse(RuntimeRecovery.rejected(temp.root, failed))
        RuntimeRecovery.reject(temp.root, failed)
        assertTrue(RuntimeRecovery.rejected(temp.root, failed))
        assertFalse(RuntimeRecovery.rejected(temp.root, failed.copy(sha256 = "def")))
        assertFalse(RuntimeRecovery.rejected(temp.root, failed.copy(bundled = false)))
    }

    @Test fun migratedWorkspacePreventsLegacyFallback() {
        val old = temp.newFolder()
        val pkg = old.resolve("lib/node_modules/@deepseek-ai/dsh/package.json")
        val registry = temp.root.resolve("dsh-home/storages/workspace.json")
        pkg.parentFile.mkdirs()
        registry.parentFile.mkdirs()
        pkg.writeText("""{"version":"0.3.0-rc.4"}""")
        registry.writeText("""{"unit":{"version":2}}""")
        assertFalse(RuntimeRecovery.wouldDowngradeWorkspace(temp.root, old))
        registry.writeText("""{"unit":{"version":3}}""")
        assertTrue(RuntimeRecovery.wouldDowngradeWorkspace(temp.root, old))
        pkg.writeText("""{"version":"0.4.0-alpha.1"}""")
        assertFalse(RuntimeRecovery.wouldDowngradeWorkspace(temp.root, old))
    }
}
