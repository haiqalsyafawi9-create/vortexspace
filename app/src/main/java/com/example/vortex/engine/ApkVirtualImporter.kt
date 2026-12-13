package com.example.vortex.engine

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.example.vortex.abi.AbiCacheManager
import com.example.vortex.model.ImportSource
import com.example.vortex.model.InstalledAppCandidate
import com.example.vortex.model.ProfilePreset
import com.example.vortex.model.VirtualAppEntry
import com.example.vortex.storage.VirtualStorageManager
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Parses external .apk files (without installing to the host OS) and queries
 * installed launcher apps/games via <queries> for cloning into VortexSpace.
 */
class ApkVirtualImporter(
    private val context: Context,
    private val storageManager: VirtualStorageManager,
    private val abiCacheManager: AbiCacheManager
) {
    private fun getApkVaultDir(): File =
        File(context.filesDir, "vortex_apk_vault").apply { mkdirs() }

    @Suppress("DEPRECATION")
    private fun getPackageArchiveInfoCompat(apkPath: String): PackageInfo? {
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_META_DATA
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkPath,
                PackageManager.PackageInfoFlags.of(flags.toLong())
            )
        } else {
            context.packageManager.getPackageArchiveInfo(apkPath, flags)
        }
    }

    fun importExternalApk(
        uri: Uri,
        virtualSpaceName: String,
        preferredAbi: String
    ): Result<VirtualAppEntry> = runCatching {
        val tempName = resolveFileName(uri) ?: "guest_${System.currentTimeMillis()}.apk"
        val tempFile = File(getApkVaultDir(), "staging_$tempName")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Gagal membaca file APK dari URI yang dipilih")

        val pkgInfo = getPackageArchiveInfoCompat(tempFile.absolutePath)
        if (pkgInfo == null) {
            return@runCatching importSplitBundleOrThrow(
                stagingFile = tempFile,
                virtualSpaceName = virtualSpaceName,
                preferredAbi = preferredAbi
            )
        }

        val appInfo = pkgInfo.applicationInfo
        appInfo?.sourceDir = tempFile.absolutePath
        appInfo?.publicSourceDir = tempFile.absolutePath

        val pkgName = pkgInfo.packageName ?: error("Package name tidak ditemukan dalam APK")
        val finalApk = File(getApkVaultDir(), "$pkgName.apk")
        if (finalApk.exists()) {
            finalApk.setWritable(true)
            finalApk.delete()
        }
        tempFile.renameTo(finalApk)
        finalApk.setReadOnly()

        val label = appInfo?.loadLabel(context.packageManager)?.toString()?.takeIf { it.isNotBlank() }
            ?: pkgName
        val verName = pkgInfo.versionName ?: "1.0"
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }
        val componentCount = (pkgInfo.activities?.size ?: 0) +
            (pkgInfo.services?.size ?: 0) +
            (pkgInfo.providers?.size ?: 0)

        // Prepare isolated storage & ABI cache
        storageManager.getPackageDataDir(virtualSpaceName, pkgName, ProfilePreset.CLEAN_DEFAULT)
        storageManager.getPackageObbDir(virtualSpaceName, pkgName)
        val abiResult = abiCacheManager.prepareArtifactsIfNeeded(pkgName, finalApk.absolutePath, preferredAbi)
        val (obbCount, obbBytes) = storageManager.countObbFiles(virtualSpaceName, pkgName)
        val dataBytes = storageManager.calculateFolderSize(
            storageManager.getPackageDataDir(virtualSpaceName, pkgName)
        )

        VirtualAppEntry(
            id = UUID.randomUUID().toString(),
            packageName = pkgName,
            displayName = label,
            versionName = verName,
            versionCode = verCode,
            sourceType = ImportSource.EXTERNAL_APK,
            apkPath = finalApk.absolutePath,
            primaryAbi = abiResult.selectedAbi,
            supportedAbisInApk = abiResult.availableAbisInApk,
            componentCount = componentCount,
            obbFileCount = obbCount,
            obbTotalBytes = obbBytes,
            dataTotalBytes = dataBytes,
            dexCacheBytes = abiResult.dexCacheBytes,
            nativeLibBytes = abiResult.nativeLibBytes,
            activeProfile = ProfilePreset.CLEAN_DEFAULT,
            lastLaunchedEpochMs = null,
            launchCount = 0
        )
    }

    fun queryInstalledLauncherApps(): List<InstalledAppCandidate> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

        return resolved
            .mapNotNull { info ->
                val appInfo = info.activityInfo?.applicationInfo ?: return@mapNotNull null
                val pkg = appInfo.packageName
                if (pkg == context.packageName) return@mapNotNull null
                val isGame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appInfo.category == ApplicationInfo.CATEGORY_GAME
                } else {
                    @Suppress("DEPRECATION")
                    (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                }

                val pkgInfo = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0)
                    }
                }.getOrNull()

                val verName = pkgInfo?.versionName ?: "1.0"
                val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo?.longVersionCode ?: 1L
                } else {
                    @Suppress("DEPRECATION")
                    (pkgInfo?.versionCode ?: 1).toLong()
                }
                val apkFile = File(appInfo.publicSourceDir ?: appInfo.sourceDir)
                InstalledAppCandidate(
                    packageName = pkg,
                    displayName = info.loadLabel(pm).toString().ifBlank { pkg },
                    versionName = verName,
                    versionCode = verCode,
                    apkPath = apkFile.absolutePath,
                    isGameCategory = isGame,
                    apkSizeBytes = if (apkFile.exists()) apkFile.length() else 0L
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareByDescending<InstalledAppCandidate> { it.isGameCategory }.thenBy { it.displayName.lowercase() })
    }

    /**
     * Imports an already-installed app using zero-copy reference to its system sourceDir APK.
     */
    fun importInstalledApp(
        candidate: InstalledAppCandidate,
        virtualSpaceName: String,
        preferredAbi: String
    ): VirtualAppEntry {
        val pkgInfo = getPackageArchiveInfoCompat(candidate.apkPath)
        val componentCount = (pkgInfo?.activities?.size ?: 0) +
            (pkgInfo?.services?.size ?: 0) +
            (pkgInfo?.providers?.size ?: 0)

        storageManager.getPackageDataDir(virtualSpaceName, candidate.packageName, ProfilePreset.CLEAN_DEFAULT)
        storageManager.getPackageObbDir(virtualSpaceName, candidate.packageName)
        val abiResult = abiCacheManager.prepareArtifactsIfNeeded(
            candidate.packageName,
            candidate.apkPath,
            preferredAbi
        )
        val (obbCount, obbBytes) = storageManager.countObbFiles(virtualSpaceName, candidate.packageName)
        val dataBytes = storageManager.calculateFolderSize(
            storageManager.getPackageDataDir(virtualSpaceName, candidate.packageName)
        )

        return VirtualAppEntry(
            id = UUID.randomUUID().toString(),
            packageName = candidate.packageName,
            displayName = candidate.displayName,
            versionName = candidate.versionName,
            versionCode = candidate.versionCode,
            sourceType = ImportSource.INSTALLED_APP,
            apkPath = candidate.apkPath,
            primaryAbi = abiResult.selectedAbi,
            supportedAbisInApk = abiResult.availableAbisInApk,
            componentCount = componentCount,
            obbFileCount = obbCount,
            obbTotalBytes = obbBytes,
            dataTotalBytes = dataBytes,
            dexCacheBytes = abiResult.dexCacheBytes,
            nativeLibBytes = abiResult.nativeLibBytes,
            activeProfile = ProfilePreset.CLEAN_DEFAULT,
            lastLaunchedEpochMs = null,
            launchCount = 0
        )
    }

    fun deleteStoredApkIfExternal(entry: VirtualAppEntry) {
        if (entry.sourceType == ImportSource.EXTERNAL_APK) {
            val apkFile = File(entry.apkPath)
            val parent = apkFile.parentFile
            if (parent != null && parent.name == "bundle_${entry.packageName}") {
                parent.deleteRecursively()
            } else {
                apkFile.delete()
            }
        }
    }

    private fun importSplitBundleOrThrow(
        stagingFile: File,
        virtualSpaceName: String,
        preferredAbi: String
    ): VirtualAppEntry {
        val tempBundleDir = File(getApkVaultDir(), "staging_bundle_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val extractedApks = mutableListOf<File>()
        val extractedObbs = mutableListOf<File>()

        return try {
            ZipFile(stagingFile).use { zip ->
                val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
                val apkEntries = entries.filter { it.name.endsWith(".apk", ignoreCase = true) }
                if (apkEntries.isEmpty()) {
                    error("File bukan APK Android yang valid atau tidak berisi APK di dalam arsip")
                }

                apkEntries.forEach { entry ->
                    val name = entry.name.substringAfterLast('/')
                    val out = File(tempBundleDir, name)
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                    }
                    extractedApks.add(out)
                }

                entries.filter { it.name.endsWith(".obb", ignoreCase = true) }.forEach { entry ->
                    val name = entry.name.substringAfterLast('/')
                    val out = File(tempBundleDir, name)
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                    }
                    extractedObbs.add(out)
                }
            }
            stagingFile.delete()

            // Find the base APK (the one with <application>/<activity> manifest, preferring base.apk)
            val sortedCandidates = extractedApks.sortedBy { file ->
                when {
                    file.name.equals("base.apk", ignoreCase = true) -> 0
                    !file.name.startsWith("split_", ignoreCase = true) &&
                        !file.name.startsWith("config.", ignoreCase = true) -> 1
                    else -> 2
                }
            }

            var basePkgInfo: PackageInfo? = null
            var baseApk: File? = null
            for (candidate in sortedCandidates) {
                val info = getPackageArchiveInfoCompat(candidate.absolutePath)
                if (info != null && !(info.activities.isNullOrEmpty() && info.applicationInfo == null)) {
                    basePkgInfo = info
                    baseApk = candidate
                    break
                }
            }
            if (basePkgInfo == null || baseApk == null) {
                baseApk = sortedCandidates.first()
                basePkgInfo = getPackageArchiveInfoCompat(baseApk.absolutePath)
                    ?: error("Manifest base APK dalam bundle tidak valid")
            }

            val pkgName = basePkgInfo.packageName ?: error("Package name tidak ditemukan dalam APK bundle")
            val finalBundleDir = File(getApkVaultDir(), "bundle_$pkgName")
            if (finalBundleDir.exists()) {
                finalBundleDir.walkTopDown().forEach { it.setWritable(true) }
                finalBundleDir.deleteRecursively()
            }
            finalBundleDir.mkdirs()

            val finalApks = mutableListOf<File>()
            var finalBaseApk = File(finalBundleDir, baseApk.name)
            extractedApks.forEach { apk ->
                val targetName = if (apk == baseApk) "base.apk" else apk.name
                val dest = File(finalBundleDir, targetName)
                apk.renameTo(dest)
                dest.setReadOnly()
                finalApks.add(dest)
                if (apk == baseApk) finalBaseApk = dest
            }

            storageManager.getPackageDataDir(virtualSpaceName, pkgName, ProfilePreset.CLEAN_DEFAULT)
            val obbDir = storageManager.getPackageObbDir(virtualSpaceName, pkgName)
            extractedObbs.forEach { obb ->
                val destObb = File(obbDir, obb.name)
                if (destObb.exists()) destObb.delete()
                obb.renameTo(destObb)
            }
            tempBundleDir.deleteRecursively()

            val appInfo = basePkgInfo.applicationInfo
            appInfo?.sourceDir = finalBaseApk.absolutePath
            appInfo?.publicSourceDir = finalBaseApk.absolutePath
            val label = appInfo?.loadLabel(context.packageManager)?.toString()?.takeIf { it.isNotBlank() }
                ?: pkgName
            val verName = basePkgInfo.versionName ?: "1.0"
            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                basePkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                basePkgInfo.versionCode.toLong()
            }
            val componentCount = (basePkgInfo.activities?.size ?: 0) +
                (basePkgInfo.services?.size ?: 0) +
                (basePkgInfo.providers?.size ?: 0)

            val orderedApks = listOf(finalBaseApk.absolutePath) +
                finalApks.filter { it != finalBaseApk }.map { it.absolutePath }
            val abiResult = abiCacheManager.prepareArtifactsForApks(pkgName, orderedApks, preferredAbi)
            val (obbCount, obbBytes) = storageManager.countObbFiles(virtualSpaceName, pkgName)
            val dataBytes = storageManager.calculateFolderSize(
                storageManager.getPackageDataDir(virtualSpaceName, pkgName)
            )

            VirtualAppEntry(
                id = UUID.randomUUID().toString(),
                packageName = pkgName,
                displayName = label,
                versionName = verName,
                versionCode = verCode,
                sourceType = ImportSource.EXTERNAL_APK,
                apkPath = finalBaseApk.absolutePath,
                primaryAbi = abiResult.selectedAbi,
                supportedAbisInApk = abiResult.availableAbisInApk,
                componentCount = componentCount,
                obbFileCount = obbCount,
                obbTotalBytes = obbBytes,
                dataTotalBytes = dataBytes,
                dexCacheBytes = abiResult.dexCacheBytes,
                nativeLibBytes = abiResult.nativeLibBytes,
                activeProfile = ProfilePreset.CLEAN_DEFAULT,
                lastLaunchedEpochMs = null,
                launchCount = 0
            )
        } catch (t: Throwable) {
            stagingFile.delete()
            tempBundleDir.deleteRecursively()
            throw t
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return null
    }
}
