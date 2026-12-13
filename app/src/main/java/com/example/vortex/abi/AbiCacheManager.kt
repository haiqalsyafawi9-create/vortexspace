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

    fun inspectApkAbis(apkPath: String): List<String> = inspectApkAbis(listOf(apkPath))

    fun inspectApkAbis(apkPaths: List<String>): List<String> {
        val abis = linkedSetOf<String>()
        for (apkPath in apkPaths) {
            val file = File(apkPath)
            if (!file.exists() || !file.canRead()) continue
            runCatching {
                ZipFile(file).use { zip ->
                    zip.entries().asSequence()
                        .forEach { entry ->
                            val name = entry.name
                            if (name.startsWith("lib/") && name.endsWith(".so")) {
                                name.split("/").getOrNull(1)?.let { abis.add(it) }
                            }
                        }
                }
            }
        }
        return abis.toList()
    }

    fun selectBestAbi(availableInApk: List<String>, preferredOverride: String): String {
        val is64BitProcess = runCatching { android.os.Process.is64Bit() }.getOrNull()
        val bitMatchedAbis = when (is64BitProcess) {
            true -> Build.SUPPORTED_64_BIT_ABIS.toList().ifEmpty { Build.SUPPORTED_ABIS.toList() }
            false -> Build.SUPPORTED_32_BIT_ABIS.toList().ifEmpty { Build.SUPPORTED_ABIS.toList() }
            null -> Build.SUPPORTED_ABIS.toList()
        }
        val allDeviceAbis = Build.SUPPORTED_ABIS.toList()

        if (availableInApk.isEmpty()) {
            return bitMatchedAbis.firstOrNull() ?: allDeviceAbis.firstOrNull() ?: preferredOverride
        }
        if (preferredOverride in availableInApk && preferredOverride in bitMatchedAbis) {
            return preferredOverride
        }
        bitMatchedAbis.firstOrNull { it in availableInApk }?.let { return it }

        // Only match opposite bitness if same-bitness ABIs aren't in the APK
        if (preferredOverride in availableInApk && preferredOverride in allDeviceAbis) {
            return preferredOverride
        }
        return allDeviceAbis.firstOrNull { it in availableInApk } ?: availableInApk.first()
    }

    /**
     * Extracts ONLY the selected ABI native libraries (.so) across base/split APKs
     * and skips extraction if the cached stamp matches all APK lengths & timestamps.
     */
    fun prepareArtifactsIfNeeded(
        packageName: String,
        apkPath: String,
        preferredAbi: String = "arm64-v8a"
    ): AbiPreparationResult = prepareArtifactsForApks(packageName, listOf(apkPath), preferredAbi)

    fun prepareArtifactsForApks(
        packageName: String,
        apkPaths: List<String>,
        preferredAbi: String = "arm64-v8a"
    ): AbiPreparationResult {
        val existingApks = apkPaths.map { File(it) }.filter { it.exists() && it.canRead() }
        val availableAbis = inspectApkAbis(apkPaths)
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
        val stampSig = existingApks.joinToString(",") { "${it.name}:${it.length()}:${it.lastModified()}" }
        val expectedStamp = "$selectedAbi|$stampSig"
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
        if (existingApks.isNotEmpty() && availableAbis.isNotEmpty()) {
            val targetPrefix = "lib/$selectedAbi/"
            for (apkFile in existingApks) {
                runCatching {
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
                                outFile.setReadable(true, false)
                                outFile.setExecutable(true, true)
                                extractedCount++
                            }
                    }
                }
            }
        }

        if (existingApks.isNotEmpty()) {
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
