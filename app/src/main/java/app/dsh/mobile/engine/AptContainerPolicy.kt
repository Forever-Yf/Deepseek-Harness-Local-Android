package app.dsh.mobile.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal object AptContainerPolicy {
    // Only fixed ASCII and a UUID enter the guest shell. mkdir must still succeed exclusively.
    fun newArchivePath(): String = "/var/cache/apt/archives/dsh-" + java.util.UUID.randomUUID()

    // fontconfig-config creates this location and tries to give it to root:staff.
    // Create the directory in the app-owned root before dpkg runs, even during
    // recovery of an interrupted installation. Never change an existing owner.
    fun prepareFonts(root: File) {
        var dir = root.canonicalFile
        for (part in listOf("usr", "local", "share", "fonts")) {
            dir = File(dir, part)
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) dir.mkdir()
            check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                "Cannot prepare Ubuntu font directory: $dir"
            }
        }
    }

    fun useLegacyMetadata(sdk: Int, ubuntu: Boolean): Boolean = ubuntu && sdk < 30

    fun blocked(lines: Sequence<String>): Boolean {
        var init = false
        var incomplete = false
        for (line in lines) {
            when {
                line.isBlank() -> { init = false; incomplete = false }
                line.startsWith("Package: ") -> init = line.substringAfter(": ").trim() == "systemd"
                line.startsWith("Status: ") -> incomplete = line.trimEnd().substringAfterLast(' ') in
                    setOf("half-installed", "half-configured", "unpacked")
            }
            if (init && incomplete) return true
        }
        return false
    }

    fun plansSystemd(lines: Sequence<String>): Boolean = lines.any {
        (it.startsWith("Inst ") || it.startsWith("Conf ")) &&
            it.substringAfter(' ').substringBefore(' ').substringBefore(':') == "systemd"
    }
}
