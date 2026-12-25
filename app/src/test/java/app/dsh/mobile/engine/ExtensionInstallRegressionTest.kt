package app.dsh.mobile.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionInstallRegressionTest {
    private val ubuntu = LinuxRootfsCatalog.Family.UBUNTU
    private fun extension(default: String, vararg choices: String) = ExtensionManager.Extension(
        id = default, name = default, category = "", desc = "", bins = emptyList(),
        packages = listOf(default),
        versions = choices.map { ExtensionManager.ExtVersion(it, it, listOf(it)) },
    )

    @Test fun advertisedUbuntuChoicesMatchInstallablePackages() {
        val php = extension("php", "php82", "php83", "php84")
        assertEquals(listOf("php83"), LinuxExtensionBridge.availableVersions(php, ubuntu).map { it.id })
        assertTrue(LinuxExtensionBridge.availableVersions(php.copy(apkUrl = "example.apk"), ubuntu).isEmpty())
        val jdk = extension("openjdk-17", "openjdk17", "openjdk21")
        assertEquals(listOf("openjdk-21-jdk"), LinuxExtensionBridge.resolvePackages(jdk, "openjdk21", ubuntu))
        assertEquals(listOf("openjdk-17-jdk"), LinuxExtensionBridge.resolvePackages(jdk, null, ubuntu))
        assertNull(LinuxExtensionBridge.resolvePackages(jdk, "unknown", ubuntu))
    }

    @Test fun interruptedDownloadCannotReuseNextInstallDirectory() {
        val first = AptContainerPolicy.newArchivePath()
        val retry = AptContainerPolicy.newArchivePath()
        assertNotEquals(first, retry)
        assertTrue(Regex("/var/cache/apt/archives/dsh-[a-f0-9-]{36}").matches(retry))
    }

    @Test fun oldExpiryCannotRemoveQueuedRunningOrIdenticalTerminalRetry() {
        val failed = ExtensionManager.ExtTask("jdk", "JDK", 0f, "timeout", ExtensionManager.TaskState.FAILED)
        val other = failed.copy(id = "php")
        for (state in ExtensionManager.TaskState.values()) {
            val retry = failed.copy(state = state)
            val tasks = mapOf(other.id to other, retry.id to retry)
            assertSame(retry, expireTask(tasks, failed)[retry.id])
        }
        assertEquals(mapOf(other.id to other), expireTask(mapOf(other.id to other, failed.id to failed), failed))
    }
}
