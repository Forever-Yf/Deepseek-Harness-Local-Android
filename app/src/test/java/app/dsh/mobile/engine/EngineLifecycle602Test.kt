package app.dsh.mobile.engine

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineLifecycle602Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun restartAndMaintenanceDoNotConfirmOrPenalizePendingInstall() {
        var marker = RuntimeTrial.pause("0")
        repeat(3) { index ->
            assertEquals(0, RuntimeTrial.failures(marker))
            val boot = "user-$index"
            marker = RuntimeTrial.arm(marker, boot)
            assertTrue(RuntimeTrial.owned(marker, boot))
            assertFalse(RuntimeTrial.owned(marker, "stale"))
            marker = RuntimeTrial.pause(marker)
            assertFalse(RuntimeTrial.owned(marker, boot))
            assertEquals(marker, RuntimeTrial.pause(marker))
        }
        // The next unconfirmed exit now spends exactly one attempt.
        marker = RuntimeTrial.arm(marker, "crash")
        assertEquals(1, RuntimeTrial.failures(marker))
        marker = RuntimeTrial.pause(RuntimeTrial.failures(marker).toString())
        marker = RuntimeTrial.pause(RuntimeTrial.arm(marker, "maintenance"))
        assertEquals(1, RuntimeTrial.failures(marker))
        assertEquals(2, RuntimeTrial.failures(RuntimeTrial.arm(marker, "second-crash")))
        // Plain legacy markers represented a boot already in flight.
        assertEquals(1, RuntimeTrial.failures("0"))
        assertEquals(2, RuntimeTrial.failures("1"))
    }

    @Test fun postReadyFailuresHaveACrossBootLimitEvenAfterHealthConfirmation() {
        val budget = ReadyExitWindow()
        var elapsed = 0L
        repeat(ReadyExitWindow.LIMIT) { i ->
            elapsed += 6_000 + 4_500 + 2_000L
            assertEquals(i + 1 == ReadyExitWindow.LIMIT, budget.exceeded(elapsed))
        }
        assertFalse(budget.exceeded(elapsed + ReadyExitWindow.WINDOW_MS))
        repeat(20) { i ->
            assertFalse(budget.exceeded(elapsed + (i + 2) * ReadyExitWindow.WINDOW_MS))
        }
    }

    @Test fun onlyThisPtyCanReportAPortConflictEvenWhenTheFileRolls() {
        val file = tmp.newFile()
        val old = EngineAttemptOutput()
        old.accept("EADDRINUSE\n")
        EngineLog.append(file, old.snapshot())
        val fresh = EngineAttemptOutput()
        assertFalse(EngineAttemptOutput.portConflict(fresh.snapshot()))
        EngineLog.append(file, "x".repeat(EngineLog.MAX_BYTES.toInt() - 20))
        val length = file.length()
        val chunks = listOf("listen failed: EAD", "DRINUSE on this boot\n")
        for (chunk in chunks) {
            fresh.accept(chunk)
            EngineLog.append(file, chunk)
        }
        assertTrue(file.length() < length)
        assertTrue(EngineAttemptOutput.portConflict(fresh.snapshot()))
        assertTrue(EngineAttemptOutput.portConflict("Address already in use"))
        repeat(30) { fresh.accept("y".repeat(4096)) }
        assertTrue(fresh.snapshot().length <= 16_384)
        assertFalse(EngineAttemptOutput.portConflict(fresh.snapshot()))
    }

    @Test fun upgradeAndRepairUseTheSameCustomRegistryAsBackup() {
        val home = tmp.newFolder("dsh-home")
        val marker = home.resolve(BackupStorage.MARKER)
        marker.writeText("""{"version":1,"path":"my-settings/json"}""")
        val active = home.resolve("my-settings/json/workspace.json")
        active.parentFile.mkdirs()
        active.writeText("""{"unit":{"version":3}}""")
        assertEquals(active.canonicalFile, BackupStorage.registry(home))
        val old = tmp.newFolder("old")
        val pkg = old.resolve("lib/node_modules/@deepseek-ai/dsh/package.json")
        pkg.parentFile.mkdirs()
        pkg.writeText("""{"version":"0.3.0-rc.4"}""")
        assertTrue(RuntimeRecovery.wouldDowngradeWorkspace(tmp.root, old))
        val stale = home.resolve("storages/workspace.json")
        stale.parentFile.mkdirs()
        stale.writeText("""{"unit":{"version":2}}""")
        assertTrue(RuntimeRecovery.wouldDowngradeWorkspace(tmp.root, old))
        active.writeText("""{"unit":{"version":2}}""")
        stale.writeText("""{"unit":{"version":3}}""")
        assertFalse(RuntimeRecovery.wouldDowngradeWorkspace(tmp.root, old))
        marker.writeText("""{"version":1,"path":null}""")
        assertTrue(RuntimeRecovery.wouldDowngradeWorkspace(tmp.root, old))
        pkg.writeText("""{"version":"0.4.0-alpha.1"}""")
        assertFalse(RuntimeRecovery.wouldDowngradeWorkspace(tmp.root, old))
    }
}
