package app.dsh.mobile.engine

/** Decode EngineProcess's waitpid status only for a pre-health Linux exit. */
internal object LinuxStartupFault {
    const val reason = "Linux startup failed (SIGSEGV, rc=139)"

    fun shouldFallback(mode: EngineModeSelector.Mode, waitStatus: Int): Boolean {
        if (mode != EngineModeSelector.Mode.LINUX || waitStatus < 0) return false
        val signal = waitStatus and 0x7f
        val exitCode = (waitStatus shr 8) and 0xff
        return signal == 11 || (signal == 0 && exitCode == 139)
    }
}
