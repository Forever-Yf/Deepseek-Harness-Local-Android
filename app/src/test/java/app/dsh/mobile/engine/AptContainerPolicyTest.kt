package app.dsh.mobile.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertEquals
import java.nio.file.Files

class AptContainerPolicyTest {
    @Test fun DebianStatusIsScopedToOnePackage() {
        val status = "Package: systemd\nStatus: install ok installed\n\nPackage: example\nStatus: install ok half-configured"
        assertFalse(AptContainerPolicy.blocked(status.lineSequence()))
        assertTrue(AptContainerPolicy.blocked(status.replace("ok installed", "ok half-configured").lineSequence()))
        assertFalse(AptContainerPolicy.blocked(status.replace("systemd", "libsystemd0").lineSequence()))
    }

    @Test fun runtimeLibrariesAreNotTheInitPackage() {
        assertFalse(AptContainerPolicy.plansSystemd(sequenceOf("Inst libsystemd0", "Inst systemd-dev")))
        assertTrue(AptContainerPolicy.plansSystemd(sequenceOf("Inst systemd:arm64 (255 ...)")))
        assertTrue(AptContainerPolicy.plansSystemd(sequenceOf("Conf systemd (255)")))
    }

    @Test fun fontDirectoryPreparationIsRepeatableAndPreservesExistingFiles() {
        val root = Files.createTempDirectory("apt-fonts").toFile()
        try {
            val fonts = root.resolve("usr/local/share/fonts")
            AptContainerPolicy.prepareFonts(root)
            assertTrue(fonts.isDirectory)
            val sentinel = fonts.resolve("existing.ttf")
            sentinel.writeText("user font")
            AptContainerPolicy.prepareFonts(root)
            assertEquals("user font", sentinel.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun onlyLegacyUbuntuUsesPortableFileMetadata() {
        assertTrue(AptContainerPolicy.useLegacyMetadata(29, true))
        assertFalse(AptContainerPolicy.useLegacyMetadata(30, true))
        assertFalse(AptContainerPolicy.useLegacyMetadata(29, false))
    }

    @Test fun catalogVersionNamesAreTranslatedForUbuntuOnly() {
        val ubuntu = LinuxRootfsCatalog.Family.UBUNTU
        val names = listOf("openjdk8", "openjdk11", "openjdk17", "openjdk21", "php83", "clang18")
        assertEquals(listOf("openjdk-8-jdk","openjdk-11-jdk","openjdk-17-jdk","openjdk-21-jdk",
            "php8.3-cli","clang-18"), LinuxExtensionBridge.packagesOf(names, ubuntu))
        val unavailable = listOf("php82", "php84", "clang19", "clang20")
        assertTrue(LinuxExtensionBridge.packagesOf(unavailable, ubuntu).isEmpty())
        assertEquals(unavailable, LinuxExtensionBridge.packagesOf(unavailable, LinuxRootfsCatalog.Family.ALPINE))
        assertEquals(names, LinuxExtensionBridge.packagesOf(names, LinuxRootfsCatalog.Family.ALPINE))
        assertEquals(listOf("openjdk-17-jdk"), LinuxExtensionBridge.packagesOf(listOf("openjdk-17"), ubuntu))
    }
}
