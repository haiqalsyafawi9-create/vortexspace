package com.example.vortex.runtime

import android.app.Activity
import android.os.Bundle
import com.example.vortex.model.ProfilePreset
import java.io.File

/**
 * Coordinates guest session launch metadata, crash report detection on host resume,
 * and clean termination/resource cleanup for the isolated :guest_p0 process.
 */
object GuestSessionBridge {
    const val EXTRA_PACKAGE_NAME = "extra_pkg_name"
    const val EXTRA_DISPLAY_NAME = "extra_display_name"
    const val EXTRA_APK_PATH = "extra_apk_path"
    const val EXTRA_VIRTUAL_SPACE_NAME = "extra_virtual_space_name"
    const val EXTRA_PROFILE_NAME = "extra_profile_name"
    const val EXTRA_PREFERRED_ABI = "extra_preferred_abi"
    const val EXTRA_IO_REDIRECT = "extra_io_redirect"
    const val EXTRA_MEMORY_SCANNER_ENABLED = "extra_memscan_enabled"

    const val ACTION_GUEST_CRASH = "com.aistudio.vortexspace.ACTION_GUEST_CRASH"
    const val ACTION_GUEST_CLEAN_EXIT = "com.aistudio.vortexspace.ACTION_GUEST_CLEAN_EXIT"
}

/**
 * Stub Proxy Activity running in :guest_p0 used for AndroidManifest component virtualization
 * when dispatching guest internal Activities without registering them in the host OS.
 */
class StubProxyActivityP0 : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Delegates lifecycle to virtualized guest Activity class loaded via DexClassLoader
        finish()
    }
}

object CrashLogParser {
    fun parseCrashFile(
        file: File,
        packageName: String,
        displayName: String
    ): com.example.vortex.model.CrashReport? {
        if (!file.exists()) return null
        val content = runCatching { file.readText() }.getOrNull().orEmpty()
        if (content.isBlank()) return null

        val lines = content.lines()
        val signalLine = lines.firstOrNull { it.startsWith("SIGNAL=") }?.substringAfter("SIGNAL=")
        val crashType = when {
            signalLine != null -> "Native Signal ($signalLine)"
            content.contains("CRASH_TYPE=") -> lines.first { it.startsWith("CRASH_TYPE=") }.substringAfter("CRASH_TYPE=")
            else -> "Isolated Guest Exception"
        }
        val summary = lines.firstOrNull { it.startsWith("SUMMARY=") }?.substringAfter("SUMMARY=")
            ?: signalLine
            ?: "Proses tamu :guest_p0 berhenti terisolasi"

        return com.example.vortex.model.CrashReport(
            packageName = packageName,
            displayName = displayName,
            processName = ":guest_p0",
            crashType = crashType,
            summary = summary,
            details = content,
            hostSurvived = true
        )
    }

    fun profileFromExtra(raw: String?): ProfilePreset =
        runCatching { ProfilePreset.valueOf(raw ?: "") }.getOrDefault(ProfilePreset.CLEAN_DEFAULT)
}
