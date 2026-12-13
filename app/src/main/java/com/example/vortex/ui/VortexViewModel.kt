package com.example.vortex.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vortex.abi.AbiCacheManager
import com.example.vortex.data.SettingsRepository
import com.example.vortex.data.VirtualRepository
import com.example.vortex.engine.ApkVirtualImporter
import com.example.vortex.memscan.NativeMemoryScanner
import com.example.vortex.model.AppSettings
import com.example.vortex.model.CrashReport
import com.example.vortex.model.InstalledAppCandidate
import com.example.vortex.model.ProfilePreset
import com.example.vortex.model.StorageOverview
import com.example.vortex.model.VirtualAppEntry
import com.example.vortex.nativebridge.VortexNativeCore
import com.example.vortex.runtime.CrashLogParser
import com.example.vortex.runtime.GuestSandboxActivity
import com.example.vortex.runtime.GuestSessionBridge
import com.example.vortex.storage.VirtualStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class VortexUiState(
    val apps: List<VirtualAppEntry> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val storageOverview: StorageOverview? = null,
    val crashReports: List<CrashReport> = emptyList(),
    val installedCandidates: List<InstalledAppCandidate> = emptyList(),
    val isLoadingCandidates: Boolean = false,
    val isBusy: Boolean = false,
    val statusBanner: String? = null,
    val latestIsolatedCrash: CrashReport? = null,
    val nativeCoreArch: String = VortexNativeCore.getAbiArch(),
    val deviceSupportedAbis: List<String> = Build.SUPPORTED_ABIS.toList(),
    val isMemScanLibLoaded: Boolean = NativeMemoryScanner.isLibraryLoaded
)

class VortexViewModel(application: Application) : AndroidViewModel(application) {

    private val storageManager = VirtualStorageManager(application)
    private val abiCacheManager = AbiCacheManager(application)
    private val importer = ApkVirtualImporter(application, storageManager, abiCacheManager)
    private val repository = VirtualRepository(application)
    private val settingsRepo = SettingsRepository(application)

    private val installedCandidates = MutableStateFlow<List<InstalledAppCandidate>>(emptyList())
    private val isLoadingCandidates = MutableStateFlow(false)
    private val isBusy = MutableStateFlow(false)
    private val statusBanner = MutableStateFlow<String?>(null)
    private val latestIsolatedCrash = MutableStateFlow<CrashReport?>(null)
    private val storageOverview = MutableStateFlow<StorageOverview?>(null)

    private val coreFlows = combine(
        repository.appsFlow,
        settingsRepo.settingsFlow,
        repository.crashesFlow,
        storageOverview
    ) { apps, settings, crashes, overview ->
        Quad(apps, settings, crashes, overview)
    }

    private val auxFlows = combine(
        installedCandidates,
        isLoadingCandidates,
        isBusy,
        statusBanner,
        latestIsolatedCrash
    ) { candidates, loadingCands, busy, banner, crash ->
        Quint(candidates, loadingCands, busy, banner, crash)
    }

    val uiState: StateFlow<VortexUiState> = combine(coreFlows, auxFlows) { core, aux ->
        VortexUiState(
            apps = core.first,
            settings = core.second,
            crashReports = core.third,
            storageOverview = core.fourth,
            installedCandidates = aux.first,
            isLoadingCandidates = aux.second,
            isBusy = aux.third,
            statusBanner = aux.fourth,
            latestIsolatedCrash = aux.fifth,
            nativeCoreArch = VortexNativeCore.getAbiArch(),
            deviceSupportedAbis = Build.SUPPORTED_ABIS.toList(),
            isMemScanLibLoaded = NativeMemoryScanner.isLibraryLoaded
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = VortexUiState()
    )

    init {
        refreshStorageMetrics()
        scanForCrashFiles()
    }

    fun refreshStorageMetrics() {
        viewModelScope.launch {
            val currentSettings = uiState.value.settings
            val apps = repository.getAllAppsOnce()
            val totalLaunches = apps.sumOf { it.launchCount }
            val overview = withContext(Dispatchers.IO) {
                storageManager.buildOverview(
                    virtualSpaceName = currentSettings.virtualSpaceName,
                    cacheRoot = abiCacheManager.getCacheRoot(),
                    totalLaunchCount = totalLaunches
                )
            }
            storageOverview.value = overview
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            isLoadingCandidates.value = true
            val list = withContext(Dispatchers.IO) {
                importer.queryInstalledLauncherApps()
            }
            installedCandidates.value = list
            isLoadingCandidates.value = false
        }
    }

    fun importExternalApk(uri: Uri) {
        viewModelScope.launch {
            isBusy.value = true
            val settings = uiState.value.settings
            val result = withContext(Dispatchers.IO) {
                importer.importExternalApk(uri, settings.virtualSpaceName, settings.preferredAbi)
            }
            result.onSuccess { entry ->
                repository.upsertApp(entry)
                statusBanner.value = "APK ${entry.displayName} (${entry.primaryAbi}) berhasil diimpor ke ruang virtual"
                refreshStorageMetrics()
            }.onFailure { err ->
                statusBanner.value = "Gagal impor APK: ${err.message}"
            }
            isBusy.value = false
        }
    }

    fun importInstalledApp(candidate: InstalledAppCandidate) {
        viewModelScope.launch {
            isBusy.value = true
            val settings = uiState.value.settings
            val entry = withContext(Dispatchers.IO) {
                importer.importInstalledApp(candidate, settings.virtualSpaceName, settings.preferredAbi)
            }
            repository.upsertApp(entry)
            statusBanner.value = "${entry.displayName} ditambahkan ke VortexSpace (zero-copy APK)"
            refreshStorageMetrics()
            isBusy.value = false
        }
    }

    fun attachObbFile(packageName: String, uri: Uri) {
        viewModelScope.launch {
            isBusy.value = true
            val settings = uiState.value.settings
            val res = withContext(Dispatchers.IO) {
                storageManager.attachObbFileOnce(settings.virtualSpaceName, packageName, uri)
            }
            res.onSuccess { file ->
                val existing = repository.getApp(packageName)
                if (existing != null) {
                    val (count, bytes) = storageManager.countObbFiles(settings.virtualSpaceName, packageName)
                    repository.upsertApp(existing.copy(obbFileCount = count, obbTotalBytes = bytes))
                }
                statusBanner.value = "OBB ${file.name} terpasang di Android_${settings.virtualSpaceName}/obb/$packageName"
                refreshStorageMetrics()
            }.onFailure { err ->
                statusBanner.value = "Gagal memasang OBB: ${err.message}"
            }
            isBusy.value = false
        }
    }

    fun updateAppProfile(packageName: String, preset: ProfilePreset) {
        viewModelScope.launch {
            repository.updateProfile(packageName, preset)
            statusBanner.value = "Profil $packageName diubah ke ${preset.label}"
        }
    }

    fun buildLaunchIntent(entry: VirtualAppEntry): Intent {
        val settings = uiState.value.settings
        viewModelScope.launch {
            repository.markLaunched(entry.packageName)
            refreshStorageMetrics()
        }
        return Intent(getApplication(), com.example.vortex.runtime.GuestBootActivity::class.java).apply {
            putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, entry.packageName)
            putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, entry.displayName)
            putExtra(GuestSessionBridge.EXTRA_APK_PATH, entry.apkPath)
            putExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE, entry.sourceType.name)
            putExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME, settings.virtualSpaceName)
            putExtra(GuestSessionBridge.EXTRA_PROFILE_NAME, entry.activeProfile.name)
            putExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI, settings.preferredAbi)
            putExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, settings.ioRedirectionEnabled)
            putExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, settings.memoryScannerEnabled)
        }
    }

    fun buildSandboxLabIntent(entry: VirtualAppEntry): Intent {
        val settings = uiState.value.settings
        return Intent(getApplication(), GuestSandboxActivity::class.java).apply {
            putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, entry.packageName)
            putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, entry.displayName)
            putExtra(GuestSessionBridge.EXTRA_APK_PATH, entry.apkPath)
            putExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE, entry.sourceType.name)
            putExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME, settings.virtualSpaceName)
            putExtra(GuestSessionBridge.EXTRA_PROFILE_NAME, entry.activeProfile.name)
            putExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI, settings.preferredAbi)
            putExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, settings.ioRedirectionEnabled)
            putExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, settings.memoryScannerEnabled)
        }
    }

    fun removeVirtualApp(entry: VirtualAppEntry) {
        viewModelScope.launch {
            val settings = uiState.value.settings
            withContext(Dispatchers.IO) {
                storageManager.deletePackageStorage(settings.virtualSpaceName, entry.packageName)
                abiCacheManager.clearPackageCache(entry.packageName)
                importer.deleteStoredApkIfExternal(entry)
            }
            repository.deleteApp(entry.packageName)
            statusBanner.value = "${entry.displayName} dan data terisolasinya dihapus"
            refreshStorageMetrics()
        }
    }

    fun purgeOrphanedCaches() {
        viewModelScope.launch {
            val activePkgs = repository.getAllAppsOnce().map { it.packageName }.toSet()
            val reclaimed = withContext(Dispatchers.IO) {
                abiCacheManager.purgeAllOrphanedCaches(activePkgs)
            }
            statusBanner.value = "Cache yatim dibersihkan: ${formatBytes(reclaimed)} dibebaskan"
            refreshStorageMetrics()
        }
    }

    fun clearAllArtifactCaches() {
        viewModelScope.launch {
            val reclaimed = withContext(Dispatchers.IO) {
                abiCacheManager.clearAllDexAndLibCaches()
            }
            statusBanner.value = "Seluruh cache DEX & .so di-reset (${formatBytes(reclaimed)})"
            refreshStorageMetrics()
        }
    }

    fun probeIoTranslation(rawPath: String): String {
        val settings = uiState.value.settings
        val samplePkg = uiState.value.apps.firstOrNull()?.packageName ?: "com.demo.game"
        val profile = uiState.value.apps.firstOrNull()?.activeProfile ?: ProfilePreset.CLEAN_DEFAULT
        storageManager.bindIoRedirectionForSession(settings.virtualSpaceName, samplePkg, profile)
        return VortexNativeCore.translatePath(rawPath)
    }

    fun scanForCrashFiles() {
        viewModelScope.launch {
            val crashDir = storageManager.getCrashReportDir()
            val apps = repository.getAllAppsOnce().associateBy { it.packageName }
            val files = withContext(Dispatchers.IO) {
                crashDir.listFiles { f -> f.isFile && f.name.endsWith("_last_crash.log") } ?: emptyArray()
            }
            for (file in files) {
                val pkg = file.name.removeSuffix("_last_crash.log")
                val displayName = apps[pkg]?.displayName ?: pkg
                val report = withContext(Dispatchers.IO) {
                    CrashLogParser.parseCrashFile(file, pkg, displayName).also {
                        file.delete()
                    }
                }
                if (report != null) {
                    repository.recordCrash(report)
                    latestIsolatedCrash.value = report
                }
            }
        }
    }

    fun dismissCrashDialog() {
        latestIsolatedCrash.value = null
    }

    fun clearCrashHistory() {
        viewModelScope.launch {
            repository.clearCrashReports()
        }
    }

    fun dismissStatusBanner() {
        statusBanner.value = null
    }

    fun setMemoryScannerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.setMemoryScannerEnabled(enabled)
            statusBanner.value = if (enabled) {
                "Memory Scanner diaktifkan (akan dimuat lazy saat sesi dibuka)"
            } else {
                "Memory Scanner dinonaktifkan (0 overhead di memori)"
            }
        }
    }

    fun setIoRedirectionEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setIoRedirectionEnabled(enabled) }
    }

    fun setZeroCopyObbEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setZeroCopyObbEnabled(enabled) }
    }

    fun setAutoCleanSession(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoCleanSession(enabled) }
    }

    fun setVirtualSpaceName(name: String) {
        viewModelScope.launch {
            settingsRepo.setVirtualSpaceName(name)
            refreshStorageMetrics()
            statusBanner.value = "Root folder diperbarui ke Android_${name.replace(Regex("[^A-Za-z0-9_-]"), "_")}"
        }
    }

    fun setPreferredAbi(abi: String) {
        viewModelScope.launch { settingsRepo.setPreferredAbi(abi) }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
    private data class Quint<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var idx = 0
    while (value >= 1024.0 && idx < units.lastIndex) {
        value /= 1024.0
        idx++
    }
    return if (idx == 0) "${bytes} B" else String.format("%.1f %s", value, units[idx])
}
