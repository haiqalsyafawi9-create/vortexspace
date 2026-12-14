package com.example.vortex.runtime

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.VortexSpaceTheme
import com.example.vortex.model.ImportSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bootstrap Activity running inside isolated `:guest_p0`.
 * Prepares VirtualRuntimeEngine off the UI thread and immediately dispatches
 * StubProxyActivityP0 to run the guest app's real MAIN/LAUNCHER Activity.
 * Falls back cleanly to GuestSandboxActivity diagnostics if user-space boot fails.
 */
class GuestBootActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appendVortexTrace("Boot", "onCreate start")
        enableEdgeToEdge()

        val req = extractRequest(intent)

        setContent {
            VortexSpaceTheme {
                Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { pad ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Memuat ${req.displayName}...",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = ":guest_p0 • Android_${req.virtualSpaceName}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        lifecycleScope.launch {
            appendVortexTrace("Boot", "prepareSession start pkg=${req.packageName}")
            val prepResult = withContext(Dispatchers.IO) {
                VirtualRuntimeEngine.prepareSession(applicationContext, req)
            }
            appendVortexTrace("Boot", "prepareSession done ok=${prepResult.isSuccess}")

            prepResult.onSuccess { prepared ->
                if (!prepared.instrumentationHooked) {
                    openSandboxFallback(req, "Hook Instrumentation ActivityThread diblokir oleh kebijakan OS pada perangkat ini.")
                    return@onSuccess
                }

                // Run ContentProviders, Application.onCreate(), and Activity attachBaseContext probe on Main Thread
                appendVortexTrace("Boot", "preflight start hooked=${prepared.instrumentationHooked}")
                    val mainThreadResult = VirtualRuntimeEngine.initializeGuestMainThreadAndPreflight(prepared)
                    appendVortexTrace("Boot", "preflight done ok=${mainThreadResult.isSuccess}")
                mainThreadResult.onSuccess { readyRuntime ->
                    val targetActivity = readyRuntime.launcherActivityClass
                    if (!targetActivity.isNullOrBlank()) {
                        val launchIntent = Intent(this@GuestBootActivity, StubProxyActivityP0::class.java).apply {
                            putExtra(VirtualRuntimeEngine.EXTRA_TARGET_GUEST_ACTIVITY, targetActivity)
                        }
                        appendVortexTrace("Boot", "startActivity StubProxy target=$targetActivity")
                        startActivity(launchIntent)
                        finish()
                    } else {
                        openSandboxFallback(
                            req,
                            "Activity peluncur (MAIN/LAUNCHER) tidak ditemukan di dalam AndroidManifest.xml APK."
                        )
                    }
                }.onFailure { err ->
                    openSandboxFallback(req, err.message ?: "Gagal memulai Activity tamu di ruang virtual.")
                }
            }.onFailure { err ->
                openSandboxFallback(
                    req,
                    "Gagal menyiapkan runtime virtual: ${err.javaClass.simpleName}: ${err.message}"
                )
            }
        }
    }

    private fun openSandboxFallback(req: GuestLaunchRequest, reason: String) {
        val fallback = Intent(this, GuestSandboxActivity::class.java).apply {
            putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, req.packageName)
            putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, req.displayName)
            putExtra(GuestSessionBridge.EXTRA_APK_PATH, req.apkPath)
            putExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE, req.sourceType.name)
            putExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME, req.virtualSpaceName)
            putExtra(GuestSessionBridge.EXTRA_PROFILE_NAME, req.profile.name)
            putExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI, req.preferredAbi)
            putExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, req.ioRedirectEnabled)
            putExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, req.memoryScannerEnabled)
            putExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON, reason)
        }
        startActivity(fallback)
        finish()
    }

    private fun extractRequest(intent: Intent): GuestLaunchRequest {
        val pkgName = intent.getStringExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME) ?: "com.guest.sandbox"
        val displayName = intent.getStringExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME) ?: "Guest Runtime"
        val apkPath = intent.getStringExtra(GuestSessionBridge.EXTRA_APK_PATH).orEmpty()
        val srcRaw = intent.getStringExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE)
        val sourceType = runCatching { ImportSource.valueOf(srcRaw ?: "") }.getOrDefault(ImportSource.EXTERNAL_APK)
        val virtualSpaceName = intent.getStringExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME) ?: "VortexSpace"
        val profile = CrashLogParser.profileFromExtra(intent.getStringExtra(GuestSessionBridge.EXTRA_PROFILE_NAME))
        val preferredAbi = intent.getStringExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI) ?: "arm64-v8a"
        val ioRedirectEnabled = intent.getBooleanExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, true)
        val memoryScannerEnabled = intent.getBooleanExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, false)

        return GuestLaunchRequest(
            packageName = pkgName,
            displayName = displayName,
            apkPath = apkPath,
            sourceType = sourceType,
            virtualSpaceName = virtualSpaceName,
            profile = profile,
            preferredAbi = preferredAbi,
            ioRedirectEnabled = ioRedirectEnabled,
            memoryScannerEnabled = memoryScannerEnabled
        )
    }
}


internal fun appendVortexTrace(tag: String, msg: String) {
    runCatching {
        val f = java.io.File("/storage/emulated/0/Android_VortexSpace/vortex_trace.log")
        f.parentFile?.mkdirs()
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        f.appendText("[$ts][PID=${android.os.Process.myPid()}][$tag] $msg\n")
    }
}
