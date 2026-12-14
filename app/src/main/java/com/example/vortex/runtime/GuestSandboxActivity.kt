package com.example.vortex.runtime

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.VortexSpaceTheme
import com.example.vortex.abi.AbiCacheManager
import com.example.vortex.memscan.LazyMemoryScannerController
import com.example.vortex.memscan.NativeMemoryScanner
import com.example.vortex.model.MemoryMatch
import com.example.vortex.model.ProfilePreset
import com.example.vortex.nativebridge.VortexNativeCore
import com.example.vortex.storage.VirtualStorageManager
import dalvik.system.DexClassLoader
import kotlinx.coroutines.launch
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Isolated Guest Runtime Sandbox running in dedicated process `:guest_p0`.
 * Any uncaught JVM exception or native SIGSEGV inside this process terminates only `:guest_p0`,
 * leaving the main VortexSpace host process completely intact.
 */
class GuestSandboxActivity : ComponentActivity() {

    // Strictly lazy-allocated ONLY if Settings.memoryScannerEnabled == true
    private val lazyScanner: LazyMemoryScannerController by lazy { LazyMemoryScannerController() }

    // Off-heap direct ByteBuffer (native malloc rw-p region) holding guest state
    // so the native Memory Scanner can locate and patch values in /proc/self/maps
    private val guestNativeHeapBuffer: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).apply {
            putInt(OFFSET_COINS, 1250)
            putInt(OFFSET_HP, 100)
            putInt(OFFSET_LEVEL, 12)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initPkg = intent?.getStringExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME) ?: "unknown"
        traceGuest("onCreate start pkg=$initPkg")
        enableEdgeToEdge()

        val pkgName = intent.getStringExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME) ?: "com.guest.sandbox"
        val displayName = intent.getStringExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME) ?: "Guest Runtime"
        val apkPath = intent.getStringExtra(GuestSessionBridge.EXTRA_APK_PATH).orEmpty()
        val srcRaw = intent.getStringExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE)
        val sourceType = runCatching { com.example.vortex.model.ImportSource.valueOf(srcRaw ?: "") }
            .getOrDefault(com.example.vortex.model.ImportSource.EXTERNAL_APK)
        val virtualSpaceName = intent.getStringExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME) ?: "VortexSpace"
        val profile = CrashLogParser.profileFromExtra(intent.getStringExtra(GuestSessionBridge.EXTRA_PROFILE_NAME))
        val preferredAbi = intent.getStringExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI) ?: "arm64-v8a"
        val ioRedirectEnabled = intent.getBooleanExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, true)
        val memoryScannerEnabled = intent.getBooleanExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, false)
        val fallbackReason = intent.getStringExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON)

        val storageManager = VirtualStorageManager(this)
        val abiCacheManager = AbiCacheManager(this)
        val crashFile = storageManager.getCrashReportFile(pkgName)

        // 1. Arm native signal handler & JVM uncaught exception handler in :guest_p0
        armIsolatedCrashHandlers(crashFile, pkgName, displayName)

        // 2. Bind native IO redirection rules if enabled
        val boundRules = if (ioRedirectEnabled) {
            storageManager.bindIoRedirectionForSession(virtualSpaceName, pkgName, profile)
        } else {
            VortexNativeCore.clearRedirectRules()
            emptyList()
        }

        // 3. Reuse active runtime if already prepared by GuestBootActivity, or prepare quickly
        val existingRuntime = VirtualRuntimeEngine.activeRuntime?.takeIf {
            it.request.packageName == pkgName
        }
        val selectedGuestAbi = existingRuntime?.selectedAbi ?: preferredAbi
        val extractedSoCount = existingRuntime?.extractedSoCount ?: 0
        val dexReady = existingRuntime != null || initGuestDexClassLoader(
            apkPath,
            abiCacheManager.getPackageDexOptDir(pkgName),
            abiCacheManager.getPackageLibDir(pkgName, selectedGuestAbi)
        )
        val reusedAbiCache = existingRuntime != null

        // Ensure guest direct buffer is initialized
        guestNativeHeapBuffer.getInt(OFFSET_COINS)

        setContent {
            VortexSpaceTheme {
                GuestSandboxScreen(
                    packageName = pkgName,
                    displayName = displayName,
                    sourceType = sourceType,
                    fallbackReason = fallbackReason,
                    virtualSpaceName = virtualSpaceName,
                    profile = profile,
                    processPid = Process.myPid(),
                    activeAbi = VortexNativeCore.getAbiArch(),
                    selectedGuestAbi = selectedGuestAbi,
                    dexReady = dexReady,
                    reusedAbiCache = reusedAbiCache,
                    extractedSoCount = extractedSoCount,
                    ioRedirectEnabled = ioRedirectEnabled,
                    boundRuleCount = boundRules.size,
                    memoryScannerEnabled = memoryScannerEnabled,
                    onLaunchInstalledHostFallback = {
                        val hostIntent = packageManager.getLaunchIntentForPackage(pkgName)
                        if (hostIntent != null) {
                            hostIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(hostIntent)
                        }
                    },
                    readCoins = { guestNativeHeapBuffer.getInt(OFFSET_COINS) },
                    writeCoins = { v -> guestNativeHeapBuffer.putInt(OFFSET_COINS, v) },
                    readHp = { guestNativeHeapBuffer.getInt(OFFSET_HP) },
                    writeHp = { v -> guestNativeHeapBuffer.putInt(OFFSET_HP, v) },
                    onTestIoWrite = {
                        val virtualProbePath = VortexNativeCore.translatePath(
                            "/storage/emulated/0/Android/data/$pkgName/session_probe.json"
                        )
                        val probeFile = File(virtualProbePath)
                        probeFile.parentFile?.mkdirs()
                        probeFile.writeText(
                            """{"pkg":"$pkgName","profile":"${profile.name}","pid":${Process.myPid()},"ts":${System.currentTimeMillis()}}"""
                        )
                        virtualProbePath to VortexNativeCore.getRedirectHitCount()
                    },
                    onOpenScanner = {
                        lazyScanner.initializeIfAllowed(memoryScannerEnabled)
                    },
                    lazyScanner = lazyScanner,
                    onSimulateJvmCrash = {
                        throw IllegalStateException("Simulated guest NullPointer/IllegalState in $pkgName (:guest_p0)")
                    },
                    onSimulateNativeCrash = {
                        VortexNativeCore.triggerTestSegfault()
                    },
                    onExitAndClean = {
                        lazyScanner.resetSessionBuffers()
                        sendBroadcast(
                            Intent(GuestSessionBridge.ACTION_GUEST_CLEAN_EXIT)
                                .setPackage(applicationContext.packageName)
                                .putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, pkgName)
                        )
                        finish()
                    }
                )
            }
        }
    }


    private fun traceGuest(msg: String) {
        runCatching {
            val f = java.io.File("/storage/emulated/0/Android_VortexSpace/vortex_trace.log")
            f.parentFile?.mkdirs()
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            f.appendText("[$ts][PID=${android.os.Process.myPid()}] $msg\n")
        }
    }

    private fun armIsolatedCrashHandlers(
        crashFile: File,
        pkgName: String,
        displayName: String
    ) {
        VortexNativeCore.installCrashGuard(crashFile.absolutePath)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val reportText = buildString {
                appendLine("CRASH_TYPE=JVM UncaughtException")
                appendLine("PACKAGE=$pkgName")
                appendLine("THREAD=${thread.name}")
                appendLine("PID=${Process.myPid()}")
                appendLine("SUMMARY=${throwable.javaClass.simpleName}: ${throwable.message}")
                appendLine("STACKTRACE:")
                append(sw.toString().take(1800))
            }
            runCatching {
                crashFile.parentFile?.mkdirs()
                crashFile.writeText(reportText)
                sendBroadcast(
                    Intent(GuestSessionBridge.ACTION_GUEST_CRASH)
                        .setPackage(applicationContext.packageName)
                        .putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, pkgName)
                        .putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, displayName)
                )
            }
            // Terminate only this isolated :guest_p0 child process
            Process.killProcess(Process.myPid())
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun initGuestDexClassLoader(apkPath: String, dexOptDir: File, libDir: File): Boolean {
        val apkFile = File(apkPath)
        if (!apkFile.exists() || !apkFile.canRead()) return false
        return runCatching {
            val loader = DexClassLoader(
                apkFile.absolutePath,
                dexOptDir.absolutePath,
                libDir.absolutePath,
                classLoader
            )
            // Verify APK info accessibility inside :guest_p0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_ACTIVITIES)
            }
            loader.hashCode() != 0
        }.getOrDefault(false)
    }

    companion object {
        private const val OFFSET_COINS = 0
        private const val OFFSET_HP = 4
        private const val OFFSET_LEVEL = 8
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GuestSandboxScreen(
    packageName: String,
    displayName: String,
    sourceType: com.example.vortex.model.ImportSource,
    fallbackReason: String?,
    virtualSpaceName: String,
    profile: ProfilePreset,
    processPid: Int,
    activeAbi: String,
    selectedGuestAbi: String,
    dexReady: Boolean,
    reusedAbiCache: Boolean,
    extractedSoCount: Int,
    ioRedirectEnabled: Boolean,
    boundRuleCount: Int,
    memoryScannerEnabled: Boolean,
    onLaunchInstalledHostFallback: () -> Unit,
    readCoins: () -> Int,
    writeCoins: (Int) -> Unit,
    readHp: () -> Int,
    writeHp: (Int) -> Unit,
    onTestIoWrite: () -> Pair<String, Long>,
    onOpenScanner: () -> Boolean,
    lazyScanner: LazyMemoryScannerController,
    onSimulateJvmCrash: () -> Unit,
    onSimulateNativeCrash: () -> Unit,
    onExitAndClean: () -> Unit
) {
    var coins by remember { mutableIntStateOf(readCoins()) }
    var hp by remember { mutableIntStateOf(readHp()) }
    var lastProbeResult by remember { mutableStateOf("Belum diuji pada sesi ini") }
    var redirectHits by remember { mutableLongStateOf(VortexNativeCore.getRedirectHitCount()) }
    var showScannerSheet by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Column {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = ":guest_p0 • PID $processPid • $selectedGuestAbi",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onExitAndClean,
                        modifier = Modifier.testTag("guest_exit_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = "Keluar & Bersihkan Sesi"
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            // Strictly hidden and unloaded unless enabled in Settings
            if (memoryScannerEnabled) {
                FloatingActionButton(
                    onClick = {
                        if (onOpenScanner()) {
                            showScannerSheet = true
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                    modifier = Modifier.testTag("guest_memscan_fab")
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = "Buka Memory Scanner"
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!fallbackReason.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Diagnostik Peluncuran Tamu", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = fallbackReason,
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (sourceType == com.example.vortex.model.ImportSource.INSTALLED_APP) {
                            Button(
                                onClick = onLaunchInstalledHostFallback,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("guest_host_fallback_btn")
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Buka Aplikasi di Host OS (Fallback)")
                            }
                        }
                    }
                }
            }

            // Runtime Status Banner
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Lingkungan Runtime Terisolasi", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = "Package: $packageName\nRuang: Android_$virtualSpaceName • Profil: ${profile.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusChip(label = "ABI: $activeAbi")
                        StatusChip(label = if (dexReady) "DEX Loader Ready" else "Metadata Mode")
                        StatusChip(label = if (reusedAbiCache) "Cache Hit ($extractedSoCount .so)" else "Extracted $extractedSoCount .so")
                    }
                }
            }

            // IO Redirection Probe Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.FolderSpecial,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("IO Redirection & Zero-Copy OBB", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = if (ioRedirectEnabled)
                            "Aktif ($boundRuleCount aturan prefix) • Hit native: $redirectHits"
                        else
                            "IO Redirection dinonaktifkan di Pengaturan",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = lastProbeResult,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                    Button(
                        onClick = {
                            val (targetPath, hits) = onTestIoWrite()
                            redirectHits = hits
                            lastProbeResult = "Redirected -> $targetPath"
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("guest_test_io_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Uji Tulis ke /Android/data -> Android_$virtualSpaceName")
                    }
                }
            }

            // Guest Live Memory State Card (for testing Lazy Memory Scanner)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Simulasi State Memori Game (Heap Native)", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = if (memoryScannerEnabled)
                            "Scanner AKTIF (lazy-loaded saat tombol FAB ditekan). Nilai di bawah berada di native direct ByteBuffer."
                        else
                            "Memory Scanner NONAKTIF di Pengaturan — libvortex_memscan.so tidak dimuat (0 overhead).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        MetricBox(title = "Gold Coins", value = coins.toString(), modifier = Modifier.weight(1f))
                        MetricBox(title = "Player HP", value = hp.toString(), modifier = Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val next = (coins - 150).coerceAtLeast(0)
                                writeCoins(next)
                                coins = readCoins()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("-150 Coins") }
                        OutlinedButton(
                            onClick = {
                                val next = coins + 250
                                writeCoins(next)
                                coins = readCoins()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("+250 Coins") }
                        OutlinedButton(
                            onClick = {
                                val next = (hp - 20).coerceAtLeast(0)
                                writeHp(next)
                                hp = readHp()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("-20 HP") }
                    }
                    if (memoryScannerEnabled) {
                        OutlinedButton(
                            onClick = {
                                coins = readCoins()
                                hp = readHp()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Refresh Nilai dari Native Buffer (setelah patch)")
                        }
                    }
                }
            }

            // Crash Isolation Harness
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Uji Isolasi Crash (:guest_p0)", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = "Memicu crash di proses ini akan mematikan :guest_p0 saja, mencatat laporan, dan menjaga VortexSpace utama tetap berjalan.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onSimulateJvmCrash,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("simulate_jvm_crash_btn")
                        ) { Text("JVM Crash") }
                        OutlinedButton(
                            onClick = onSimulateNativeCrash,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("simulate_sigsegv_btn")
                        ) { Text("SIGSEGV") }
                    }
                }
            }
        }
    }

    if (showScannerSheet && memoryScannerEnabled) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showScannerSheet = false },
            sheetState = sheetState
        ) {
            MemoryScannerSheetContent(
                pid = processPid,
                scanner = lazyScanner,
                onValuePatched = {
                    coins = readCoins()
                    hp = readHp()
                }
            )
        }
    }
}

@Composable
private fun StatusChip(label: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun MetricBox(title: String, value: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = JetBrainsMonoFontFamily,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun MemoryScannerSheetContent(
    pid: Int,
    scanner: LazyMemoryScannerController,
    onValuePatched: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var queryInput by remember { mutableStateOf("1250") }
    var patchInput by remember { mutableStateOf("99999") }
    var results by remember { mutableStateOf<List<MemoryMatch>>(emptyList()) }
    var regionCount by remember { mutableIntStateOf(0) }
    var statusMsg by remember {
        mutableStateOf("libvortex_memscan.so dimuat lazy = ${NativeMemoryScanner.isLibraryLoaded}")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
            Spacer(Modifier.width(8.dp))
            Text("Memory Scanner (Int32 • PID $pid)", style = MaterialTheme.typography.titleLarge)
        }
        Text(
            text = "$statusMsg • Region rw-p: $regionCount",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = queryInput,
                onValueChange = { queryInput = it.filter { ch -> ch.isDigit() || ch == '-' } },
                label = { Text("Nilai Int32") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    val v = queryInput.toIntOrNull() ?: return@Button
                    scope.launch {
                        regionCount = scanner.inspectRegionCount(pid)
                        results = scanner.firstScanInt32(pid, v)
                        statusMsg = "Scan awal selesai: ${results.size} alamat ditemukan"
                    }
                }
            ) {
                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Scan")
            }
            OutlinedButton(
                onClick = {
                    val v = queryInput.toIntOrNull() ?: return@OutlinedButton
                    scope.launch {
                        results = scanner.refineScanInt32(pid, v)
                        statusMsg = "Refine selesai: ${results.size} alamat tersisa"
                    }
                },
                enabled = results.isNotEmpty()
            ) { Text("Filter") }
        }

        OutlinedTextField(
            value = patchInput,
            onValueChange = { patchInput = it.filter { ch -> ch.isDigit() || ch == '-' } },
            label = { Text("Nilai Baru untuk Patch") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )

        HorizontalDivider()

        if (results.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text("Masukkan nilai (mis. 1250) lalu tekan Scan", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(results.take(40)) { match ->
                    val hexAddr = "0x" + match.address.toULong().toString(16).uppercase()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(hexAddr, fontFamily = JetBrainsMonoFontFamily, fontWeight = FontWeight.Bold)
                            Text(
                                "Val: ${match.currentValue}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        IconButton(
                            onClick = {
                                val targetVal = patchInput.toIntOrNull() ?: return@IconButton
                                scope.launch {
                                    val ok = scanner.writeInt32(pid, match.address, targetVal)
                                    statusMsg = if (ok) "Patched $hexAddr -> $targetVal" else "Gagal patch $hexAddr"
                                    onValuePatched()
                                }
                            }
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = "Patch Memory")
                        }
                    }
                }
            }
        }
    }
}
