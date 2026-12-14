package com.example.vortex.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import com.example.vortex.model.ProfilePreset
import com.example.vortex.model.StorageOverview
import com.example.vortex.nativebridge.VortexNativeCore
import java.io.File

/**
 * Manages isolated storage layout under Android_<VirtualSpaceName>/data and /obb,
 * plus zero-copy IO redirection registration without re-copying OBB files on launch.
 */
class VirtualStorageManager(private val context: Context) {

    fun getVirtualRoot(virtualSpaceName: String): File {
        val sanitized = virtualSpaceName.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "VortexSpace" }
        val externalRoot = android.os.Environment.getExternalStorageDirectory()
            ?: context.getExternalFilesDir(null)
            ?: context.filesDir
        return File(externalRoot, "Android_$sanitized").apply { mkdirs() }
    }

    fun getDataRoot(virtualSpaceName: String): File =
        File(getVirtualRoot(virtualSpaceName), "data").apply { mkdirs() }

    fun getObbRoot(virtualSpaceName: String): File =
        File(getVirtualRoot(virtualSpaceName), "obb").apply { mkdirs() }

    fun getPackageDataDir(
        virtualSpaceName: String,
        packageName: String,
        profile: ProfilePreset = ProfilePreset.CLEAN_DEFAULT
    ): File {
        val profileSub = if (profile == ProfilePreset.ISOLATED_SAVE) "user_1" else "user_0"
        return File(File(getDataRoot(virtualSpaceName), packageName), profileSub).apply { mkdirs() }
    }

    /**
     * Real POSIX internal storage (`filesDir`) for `/data/user/0/<pkg>`, supporting symlinks
     * (e.g. Chromium `SingletonLock`), `chmod`, `flock`, SQLite WAL, and `code_cache`.
     */
    fun getPackageInternalDataDir(
        virtualSpaceName: String,
        packageName: String,
        profile: ProfilePreset = ProfilePreset.CLEAN_DEFAULT
    ): File {
        val sanitized = virtualSpaceName.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "VortexSpace" }
        val profileSub = if (profile == ProfilePreset.ISOLATED_SAVE) "user_1" else "user_0"
        return File(File(File(context.filesDir, "vortex_internal_$sanitized"), packageName), profileSub).apply {
            mkdirs()
        }
    }

    fun getPackageObbDir(virtualSpaceName: String, packageName: String): File =
        File(getObbRoot(virtualSpaceName), packageName).apply { mkdirs() }

    fun getCrashReportDir(): File =
        File(context.filesDir, "vortex_crashes").apply { mkdirs() }

    fun getCrashReportFile(packageName: String): File =
        File(getCrashReportDir(), "${packageName}_last_crash.log")

    /**
     * Imports an external .obb file ONCE into Android_<name>/obb/<pkg>/ using streaming copy
     * with duplicate/size check so subsequent launches reuse it via IO redirection (zero-copy).
     */
    fun attachObbFileOnce(
        virtualSpaceName: String,
        packageName: String,
        obbUri: Uri
    ): Result<File> = runCatching {
        val obbDir = getPackageObbDir(virtualSpaceName, packageName)
        val fileName = resolveDisplayName(obbUri) ?: "main.1.$packageName.obb"
        val destFile = File(obbDir, fileName)

        // Zero-copy skip if file already present with matching size
        val incomingSize = resolveFileSize(obbUri)
        if (destFile.exists() && incomingSize > 0L && destFile.length() == incomingSize) {
            return@runCatching destFile
        }

        context.contentResolver.openInputStream(obbUri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Tidak dapat membuka stream OBB")

        destFile
    }

    /**
     * Registers prefix IO redirection rules in native C++ (libvortex_core.so)
     * without copying OBB or data files on launch.
     */
    fun bindIoRedirectionForSession(
        virtualSpaceName: String,
        packageName: String,
        profile: ProfilePreset
    ): List<Pair<String, String>> {
        val virtualExternalData = getPackageDataDir(virtualSpaceName, packageName, profile).absolutePath
        val virtualInternalData = getPackageInternalDataDir(virtualSpaceName, packageName, profile).absolutePath
        val virtualObb = getPackageObbDir(virtualSpaceName, packageName).absolutePath

        val emulatedRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
        val rules = listOf(
            "$emulatedRoot/Android/data/$packageName" to virtualExternalData,
            "/sdcard/Android/data/$packageName" to virtualExternalData,
            "$emulatedRoot/Android/obb/$packageName" to virtualObb,
            "/sdcard/Android/obb/$packageName" to virtualObb,
            "/data/user/0/$packageName" to virtualInternalData,
            "/data/data/$packageName" to virtualInternalData
        )

        VortexNativeCore.clearRedirectRules()
        rules.forEach { (src, dst) ->
            VortexNativeCore.addRedirectRule(src, dst)
        }
        VortexNativeCore.installIoHooks()
        return rules
    }

    fun calculateFolderSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) total += file.length()
        }
        return total
    }

    fun countObbFiles(virtualSpaceName: String, packageName: String): Pair<Int, Long> {
        val dir = getPackageObbDir(virtualSpaceName, packageName)
        if (!dir.exists()) return 0 to 0L
        val obbFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".obb", ignoreCase = true) }
            ?: emptyArray()
        return obbFiles.size to obbFiles.sumOf { it.length() }
    }

    fun buildOverview(
        virtualSpaceName: String,
        cacheRoot: File,
        totalLaunchCount: Int
    ): StorageOverview {
        val root = getVirtualRoot(virtualSpaceName)
        val dataRoot = getDataRoot(virtualSpaceName)
        val obbRoot = getObbRoot(virtualSpaceName)
        val dataBytes = calculateFolderSize(dataRoot)
        val obbBytes = calculateFolderSize(obbRoot)
        val cacheBytes = calculateFolderSize(cacheRoot)
        // Each launch after the initial placement avoids re-copying obbBytes
        val savedBytes = if (totalLaunchCount > 1) obbBytes * (totalLaunchCount - 1L) else 0L
        return StorageOverview(
            virtualSpaceName = virtualSpaceName,
            rootPath = root.absolutePath,
            dataRootPath = dataRoot.absolutePath,
            obbRootPath = obbRoot.absolutePath,
            totalDataBytes = dataBytes,
            totalObbBytes = obbBytes,
            totalCacheBytes = cacheBytes,
            zeroCopyObbBytesSaved = savedBytes,
            redirectHitCount = VortexNativeCore.getRedirectHitCount()
        )
    }

    fun deletePackageStorage(virtualSpaceName: String, packageName: String) {
        File(getDataRoot(virtualSpaceName), packageName).deleteRecursively()
        File(getObbRoot(virtualSpaceName), packageName).deleteRecursively()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return null
    }

    private fun resolveFileSize(uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0) return cursor.getLong(idx)
                }
            }
        return -1L
    }
}
