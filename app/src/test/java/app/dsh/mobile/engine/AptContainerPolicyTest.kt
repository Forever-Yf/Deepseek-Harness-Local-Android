package app.dsh.mobile.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
