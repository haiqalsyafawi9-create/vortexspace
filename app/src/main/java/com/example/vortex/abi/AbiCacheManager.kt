package com.example.vortex.abi

import android.content.Context
import android.os.Build
import java.io.File
import java.util.zip.ZipFile

data class AbiPreparationResult(
    val selectedAbi: String,
    val availableAbisInApk: List<String>,
    val extractedLibCount: Int,
    val nativeLibBytes: Long,
    val dexCacheBytes: Long,
    val reusedExistingCache: Boolean
)

/**
 * Handles ABI matching (prioritizing arm64-v8a / device supported ABIs),
 * selective .so extraction from guest APKs, DEX opt cache directory management,
 * and purging unused ABI/stale artifacts to keep storage lean.
 */
class AbiCacheManager(private val context: Context) {

    fun getCacheRoot(): File =
        File(context.codeCacheDir, "vortex_artifacts").apply { mkdirs() }

    fun getPackageLibDir(packageName: String, abi: String): File =
        File(File(getCacheRoot(), packageName), "lib/$abi").apply { mkdirs() }

    fun getPackageDexOptDir(packageName: String): File =
        File(File(getCacheRoot(), packageName), "oat").apply { mkdirs() }

    fun inspectApkAbis(apkPath: String): List<String> {
        val file = File(apkPath)
        if (!file.exists() || !file.canRead()) return emptyList()
        return runCatching {
            ZipFile(file).use { zip ->
                zip.entries().asSequence()
                    .mapNotNull { entry ->
                        val name = entry.name
                        if (name.startsWith("lib/") && name.endsWith(".so")) {
                            name.split("/").getOrNull(1)
                        } else null
                    }
                    .distinct()
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    fun selectBestAbi(availableInApk: List<String>, preferredOverride: String): String {
        val deviceAbis = Build.SUPPORTED_ABIS.toList()
        if (availableInApk.isEmpty()) {
            return deviceAbis.firstOrNull() ?: preferredOverride
        }
        if (preferredOverride in availableInApk && preferredOverride in deviceAbis) {
            return preferredOverride
        }
        return deviceAbis.firstOrNull { it in availableInApk } ?: availableInApk.first()
    }

    /**
     * Extracts ONLY the selected ABI native libraries (.so) and skips extraction if
     * the cached stamp file matches the APK's lastModified & length.
     */
    fun prepareArtifactsIfNeeded(
        packageName: String,
        apkPath: String,
        preferredAbi: String = "arm64-v8a"
    ): AbiPreparationResult {
        val apkFile = File(apkPath)
        val availableAbis = inspectApkAbis(apkPath)
        val selectedAbi = selectBestAbi(availableAbis, preferredAbi)
        val libDir = getPackageLibDir(packageName, selectedAbi)
        val dexDir = getPackageDexOptDir(packageName)

        // Remove unused ABI folders for this package to avoid bloat
        val pkgRoot = File(getCacheRoot(), packageName)
        File(pkgRoot, "lib").listFiles()?.forEach { abiSub ->
            if (abiSub.isDirectory && abiSub.name != selectedAbi) {
                abiSub.deleteRecursively()
            }
        }

        val stampFile = File(pkgRoot, "artifact.stamp")
        val expectedStamp = "${selectedAbi}|${apkFile.length()}|${apkFile.lastModified()}"
        if (stampFile.exists() && stampFile.readText() == expectedStamp) {
            val libBytes = folderBytes(libDir)
            val dexBytes = folderBytes(dexDir)
            val count = libDir.listFiles()?.count { it.name.endsWith(".so") } ?: 0
            return AbiPreparationResult(
                selectedAbi = selectedAbi,
                availableAbisInApk = availableAbis,
                extractedLibCount = count,
                nativeLibBytes = libBytes,
                dexCacheBytes = dexBytes,
                reusedExistingCache = true
            )
        }

        var extractedCount = 0
        if (apkFile.exists() && apkFile.canRead() && availableAbis.isNotEmpty()) {
            runCatching {
                val targetPrefix = "lib/$selectedAbi/"
                ZipFile(apkFile).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name.startsWith(targetPrefix) && it.name.endsWith(".so") }
                        .forEach { entry ->
                            val soName = entry.name.substringAfterLast('/')
                            val outFile = File(libDir, soName)
                            zip.getInputStream(entry).use { input ->
                                outFile.outputStream().use { output ->
                                    input.copyTo(output, bufferSize = 32 * 1024)
                                }
                            }
                            extractedCount++
                        }
                }
            }
        }

        if (apkFile.exists()) {
            stampFile.writeText(expectedStamp)
        }

        return AbiPreparationResult(
            selectedAbi = selectedAbi,
            availableAbisInApk = availableAbis,
            extractedLibCount = extractedCount,
            nativeLibBytes = folderBytes(libDir),
            dexCacheBytes = folderBytes(dexDir),
            reusedExistingCache = false
        )
    }

    fun clearPackageCache(packageName: String) {
        File(getCacheRoot(), packageName).deleteRecursively()
    }

    fun purgeAllOrphanedCaches(activePackages: Set<String>): Long {
        var reclaimed = 0L
        getCacheRoot().listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name !in activePackages) {
                reclaimed += folderBytes(dir)
                dir.deleteRecursively()
            }
        }
        return reclaimed
    }

    fun clearAllDexAndLibCaches(): Long {
        val total = folderBytes(getCacheRoot())
        getCacheRoot().deleteRecursively()
        getCacheRoot().mkdirs()
        return total
    }

    private fun folderBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
