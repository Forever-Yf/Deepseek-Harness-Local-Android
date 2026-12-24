package app.dsh.mobile.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteHubStatusTest {
    private val host = JSONObject("""{"phase":"running","instanceId":"old","network":"lan",
        "guard":{"port":8443},"devices":3}""")

    @Test fun previousInstanceDoesNotSurviveRestart() {
        val stale = RemoteHubStatus.snapshot("0.5.5", true, false, false, true, "old", host)
        assertEquals(false, stale["running"])
        assertEquals(0, stale["port"])
        assertEquals(false, stale["lan"])
        assertEquals(0, stale["devices"])
    }

    @Test fun liveAndDisabledStatesAreDistinct() {
        val current = RemoteHubStatus.snapshot("0.5.5", true, false, false, true, null, host)
        assertEquals(true, current["running"])
        assertEquals(8443, current["port"])
        assertEquals(3, current["devices"])
        val installing = RemoteHubStatus.snapshot("", true, true, false, false, null, null)
        assertEquals(true, installing["pending"])
        assertEquals(false, installing["installed"])
        assertEquals(false, installing["running"])
        val blocked = RemoteHubStatus.snapshot("0.5.5", true, false, true, true, null, host)
        assertEquals(false, blocked["running"])
    }

    @Test fun incompatiblePinsDoNotBlockNewerOrUserManagedReleases() {
        val plugins = ProfilePluginProvisioner
        val engine = "0.4.0-alpha.1"
        assertEquals(true, plugins.incompatible(plugins.REMOTE_HUB_PKG, "0.5.5", engine))
        assertEquals(true, plugins.incompatible(plugins.SOLUTION_EXPLORER_PKG, "1.1.0", engine))
        assertEquals(false, plugins.incompatible(plugins.REMOTE_HUB_PKG, "0.5.6", engine))
        assertEquals(false, plugins.incompatible(plugins.REMOTE_HUB_PKG, "0.5.5", "0.3.0-rc.4"))
        assertEquals(false, plugins.incompatible(plugins.MOBILE_LAYOUT_PKG, "0.4.12", engine))
    }
}
