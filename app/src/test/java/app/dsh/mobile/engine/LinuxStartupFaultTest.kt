package app.dsh.mobile.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxStartupFaultTest {
    @Test
    fun detectsDirectCrashAndShellWrappedExit() {
        for (status in listOf(11, 11 or 0x80, 139 shl 8)) {
            assertTrue(LinuxStartupFault.shouldFallback(EngineModeSelector.Mode.LINUX, status))
        }
    }

    @Test
    fun ignoresOtherSignalsAndOrdinaryFailures() {
        for (status in listOf(-1, 0, 1 shl 8, 11 shl 8, 9, 15, 137 shl 8, 143 shl 8)) {
            assertFalse(LinuxStartupFault.shouldFallback(EngineModeSelector.Mode.LINUX, status))
        }
    }

    @Test
    fun neverRetriesNativeCrashesAsLinuxFailures() {
        for (mode in listOf(EngineModeSelector.Mode.NATIVE, EngineModeSelector.Mode.NATIVE_FALLBACK)) {
            assertFalse(LinuxStartupFault.shouldFallback(mode, 11))
            assertFalse(LinuxStartupFault.shouldFallback(mode, 139 shl 8))
        }
    }
}
