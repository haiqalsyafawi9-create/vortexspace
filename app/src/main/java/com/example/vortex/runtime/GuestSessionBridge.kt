package com.example.vortex.runtime

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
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
    const val EXTRA_SOURCE_TYPE = "extra_source_type"
    const val EXTRA_VIRTUAL_SPACE_NAME = "extra_virtual_space_name"
    const val EXTRA_PROFILE_NAME = "extra_profile_name"
    const val EXTRA_PREFERRED_ABI = "extra_preferred_abi"
    const val EXTRA_IO_REDIRECT = "extra_io_redirect"
    const val EXTRA_MEMORY_SCANNER_ENABLED = "extra_memscan_enabled"

    const val ACTION_GUEST_CRASH = "com.aistudio.vortexspace.ACTION_GUEST_CRASH"
    const val ACTION_GUEST_CLEAN_EXIT = "com.aistudio.vortexspace.ACTION_GUEST_CLEAN_EXIT"
}

/**
 * Stub Proxy Activity running in :guest_p0 used for AndroidManifest component virtualization.
 * Normally VirtualInstrumentation swaps this class in newActivity() for the real guest Activity.
 * If instantiation fell back here, route cleanly to GuestSandboxActivity with diagnostic info.
 */
class StubProxyActivityP0 : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = VirtualRuntimeEngine.activeRuntime
        val reason = intent?.getStringExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON)
            ?: VirtualRuntimeEngine.lastActivityLaunchError
            ?: "Instrumentation proxy tidak aktif untuk Activity tamu."

        val fallback = Intent(this, GuestSandboxActivity::class.java).apply {
            if (runtime != null) {
                putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, runtime.request.packageName)
                putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, runtime.request.displayName)
                putExtra(GuestSessionBridge.EXTRA_APK_PATH, runtime.request.apkPath)
                putExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE, runtime.request.sourceType.name)
                putExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME, runtime.request.virtualSpaceName)
                putExtra(GuestSessionBridge.EXTRA_PROFILE_NAME, runtime.request.profile.name)
                putExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI, runtime.request.preferredAbi)
                putExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, runtime.request.ioRedirectEnabled)
                putExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, runtime.request.memoryScannerEnabled)
            }
            putExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON, reason)
        }
        startActivity(fallback)
        finish()
    }
}

class StubServiceP0 : Service() {
    private val localBinder = Binder()
    override fun onBind(intent: Intent?): IBinder = localBinder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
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
