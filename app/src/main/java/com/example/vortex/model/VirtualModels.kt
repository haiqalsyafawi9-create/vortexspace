package com.example.vortex.model

enum class ImportSource {
    EXTERNAL_APK,
    INSTALLED_APP
}

enum class ProfilePreset(val label: String, val description: String) {
    CLEAN_DEFAULT("Default Bersih", "Isolasi penuh data & OBB, tanpa hook debug"),
    MODDING_LAB("Modding Lab", "Aktifkan logging IO redirect & patch ABI"),
    ISOLATED_SAVE("Save Terpisah", "Gunakan sub-direktori profil sekunder user_1")
}

data class VirtualAppEntry(
    val id: String,
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val sourceType: ImportSource,
    val apkPath: String,
    val primaryAbi: String,
    val supportedAbisInApk: List<String>,
    val componentCount: Int,
    val obbFileCount: Int,
    val obbTotalBytes: Long,
    val dataTotalBytes: Long,
    val dexCacheBytes: Long,
    val nativeLibBytes: Long,
    val activeProfile: ProfilePreset,
    val lastLaunchedEpochMs: Long?,
    val launchCount: Int
)

data class InstalledAppCandidate(
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val apkPath: String,
    val isGameCategory: Boolean,
    val apkSizeBytes: Long
)

data class StorageOverview(
    val virtualSpaceName: String,
    val rootPath: String,
    val dataRootPath: String,
    val obbRootPath: String,
    val totalDataBytes: Long,
    val totalObbBytes: Long,
    val totalCacheBytes: Long,
    val zeroCopyObbBytesSaved: Long,
    val redirectHitCount: Long
)

data class CrashReport(
    val id: Long = System.currentTimeMillis(),
    val packageName: String,
    val displayName: String,
    val processName: String,
    val crashType: String,
    val summary: String,
    val details: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val hostSurvived: Boolean = true
)

data class AppSettings(
    val virtualSpaceName: String = "VortexSpace",
    val memoryScannerEnabled: Boolean = false, // Disabled by default!
    val ioRedirectionEnabled: Boolean = true,
    val zeroCopyObbEnabled: Boolean = true,
    val preferredAbi: String = "arm64-v8a",
    val autoCleanSessionOnExit: Boolean = true
)

data class MemoryMatch(
    val address: Long,
    val currentValue: Int,
    val labelHint: String = "rw-p heap/anon"
)
