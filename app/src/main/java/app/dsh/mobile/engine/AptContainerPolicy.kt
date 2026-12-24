package app.dsh.mobile.engine

internal object AptContainerPolicy {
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
