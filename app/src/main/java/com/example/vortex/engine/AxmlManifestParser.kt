package com.example.vortex.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

data class ParsedApkManifest(
    val packageName: String?,
    val applicationClassName: String?,
    val appComponentFactory: String? = null,
    val launcherActivityClassName: String?,
    val firstActivityClassName: String?,
    val applicationThemeResId: Int,
    val activityThemes: Map<String, Int> = emptyMap(),
    val activityOrientations: Map<String, Int> = emptyMap(),
    val usesLibraries: List<String> = emptyList(),
    val staticSharedLibraries: List<String> = emptyList()
)

/**
 * Lightweight binary AndroidManifest.xml (AXML) parser for external uninstalled APKs.
 * Extracts the MAIN + LAUNCHER activity (including <activity-alias>) and <application> class/theme
 * without requiring the APK to be installed in the host OS.
 */
object AxmlManifestParser {

    private const val CHUNK_AXML_FILE = 0x00080003
    private const val CHUNK_STRING_POOL = 0x001C0001
    private const val CHUNK_XML_START_TAG = 0x00100102
    private const val CHUNK_XML_END_TAG = 0x00100103

    private const val TYPE_STRING = 0x03
    private const val TYPE_REFERENCE = 0x01

    fun parseFromApk(apkPath: String): ParsedApkManifest? {
        val file = File(apkPath)
        if (!file.exists() || !file.canRead()) return null
        return runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: return null
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                parseAxml(bytes)
            }
        }.getOrNull()
    }

    internal fun parseAxml(bytes: ByteArray): ParsedApkManifest? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.int
        if (fileType != CHUNK_AXML_FILE) return null
        buf.int // total file size

        var strings: List<String> = emptyList()
        var packageName: String? = null
        var applicationClassName: String? = null
        var appComponentFactory: String? = null
        var applicationTheme = 0
        var firstActivity: String? = null
        var launcherActivity: String? = null
        var fallbackMainActivity: String? = null
        val activityThemes = mutableMapOf<String, Int>()
        val activityOrientations = mutableMapOf<String, Int>()
        val usesLibraries = mutableListOf<String>()
        val staticSharedLibraries = mutableListOf<String>()

        var currentActivityName: String? = null
        var currentAliasTarget: String? = null
        var inIntentFilter = false
        var hasMainAction = false
        var hasLauncherCategory = false
        var hasLeanbackOrDefaultCategory = false

        while (buf.remaining() >= 8) {
            val chunkStart = buf.position()
            val chunkType = buf.int
            val chunkSize = buf.int
            if (chunkSize < 8 || chunkStart + chunkSize > bytes.size) break

            when (chunkType) {
                CHUNK_STRING_POOL -> {
                    strings = readStringPool(buf, chunkStart, chunkSize)
                }

                CHUNK_XML_START_TAG -> {
                    buf.int // lineNumber
                    buf.int // comment
                    buf.int // namespaceUri
                    val nameIdx = buf.int
                    val tagName = strings.getOrNull(nameIdx).orEmpty()
                    buf.short // attrStart
                    val attrSize = buf.short.toInt() and 0xFFFF
                    val attrCount = buf.short.toInt() and 0xFFFF
                    buf.short // idIndex
                    buf.short // classIndex
                    buf.short // styleIndex

                    val attrs = mutableMapOf<String, Pair<Int, Int>>() // attrName -> (type, data)
                    val attrRegionStart = buf.position()
                    for (i in 0 until attrCount) {
                        val pos = attrRegionStart + i * attrSize
                        if (pos + 20 > chunkStart + chunkSize) break
                        buf.position(pos)
                        buf.int // attrNs
                        val attrNameIdx = buf.int
                        val rawValueStrIdx = buf.int
                        val sizeAndRes0 = buf.short
                        buf.get() // res0
                        val valType = buf.get().toInt() and 0xFF
                        val valData = buf.int
                        val attrName = strings.getOrNull(attrNameIdx) ?: continue
                        val effectiveData = if (valType == TYPE_STRING && rawValueStrIdx >= 0) rawValueStrIdx else valData
                        attrs[attrName] = valType to effectiveData
                        sizeAndRes0.toInt()
                    }

                    when (tagName) {
                        "manifest" -> {
                            attrs["package"]?.let { (t, d) ->
                                if (t == TYPE_STRING) packageName = strings.getOrNull(d)
                            }
                        }

                        "application" -> {
                            attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) applicationClassName = strings.getOrNull(d)
                            }
                            attrs["appComponentFactory"]?.let { (t, d) ->
                                if (t == TYPE_STRING) appComponentFactory = strings.getOrNull(d)
                            }
                            attrs["theme"]?.let { (t, d) ->
                                if (t == TYPE_REFERENCE) applicationTheme = d
                            }
                        }

                        "activity" -> {
                            val actName = attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) strings.getOrNull(d) else null
                            }
                            currentActivityName = actName
                            currentAliasTarget = null
                            if (actName != null) {
                                if (firstActivity == null) firstActivity = actName
                                attrs["theme"]?.let { (t, d) ->
                                    if (t == TYPE_REFERENCE && d != 0) {
                                        activityThemes[actName] = d
                                    }
                                }
                                attrs["screenOrientation"]?.let { (_, d) ->
                                    activityOrientations[actName] = d
                                }
                            }
                        }

                        "activity-alias" -> {
                            val target = attrs["targetActivity"]?.let { (t, d) ->
                                if (t == TYPE_STRING) strings.getOrNull(d) else null
                            }
                            currentActivityName = null
                            currentAliasTarget = target
                        }

                        "uses-library" -> {
                            attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) {
                                    strings.getOrNull(d)?.takeIf { it.isNotBlank() }?.let { usesLibraries.add(it) }
                                }
                            }
                        }

                        "uses-static-library" -> {
                            attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) {
                                    strings.getOrNull(d)?.takeIf { it.isNotBlank() }?.let { staticSharedLibraries.add(it) }
                                }
                            }
                        }

                        "intent-filter" -> {
                            inIntentFilter = true
                            hasMainAction = false
                            hasLauncherCategory = false
                            hasLeanbackOrDefaultCategory = false
                        }

                        "action" -> if (inIntentFilter) {
                            val actionName = attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) strings.getOrNull(d) else null
                            }
                            if (actionName == "android.intent.action.MAIN") {
                                hasMainAction = true
                            }
                        }

                        "category" -> if (inIntentFilter) {
                            val catName = attrs["name"]?.let { (t, d) ->
                                if (t == TYPE_STRING) strings.getOrNull(d) else null
                            }
                            when (catName) {
                                "android.intent.category.LAUNCHER" -> hasLauncherCategory = true
                                "android.intent.category.LEANBACK_LAUNCHER",
                                "android.intent.category.DEFAULT" -> hasLeanbackOrDefaultCategory = true
                            }
                        }
                    }
                }

                CHUNK_XML_END_TAG -> {
                    buf.int // lineNumber
                    buf.int // comment
                    buf.int // namespaceUri
                    val nameIdx = buf.int
                    val tagName = strings.getOrNull(nameIdx).orEmpty()
                    if (tagName == "intent-filter") {
                        val candidate = currentAliasTarget ?: currentActivityName
                        if (hasMainAction && hasLauncherCategory && launcherActivity == null) {
                            launcherActivity = candidate
                        } else if (hasMainAction && hasLeanbackOrDefaultCategory && fallbackMainActivity == null) {
                            fallbackMainActivity = candidate
                        }
                        inIntentFilter = false
                    } else if (tagName == "activity" || tagName == "activity-alias") {
                        currentActivityName = null
                        currentAliasTarget = null
                    }
                }
            }
            buf.position(chunkStart + chunkSize)
        }

        val resolvedThemes = activityThemes.mapKeys { (raw, _) ->
            resolveClassName(packageName, raw) ?: raw
        }
        val resolvedOrientations = activityOrientations.mapKeys { (raw, _) ->
            resolveClassName(packageName, raw) ?: raw
        }

        return ParsedApkManifest(
            packageName = packageName,
            applicationClassName = resolveClassName(packageName, applicationClassName),
            appComponentFactory = resolveClassName(packageName, appComponentFactory),
            launcherActivityClassName = resolveClassName(packageName, launcherActivity ?: fallbackMainActivity),
            firstActivityClassName = resolveClassName(packageName, firstActivity),
            applicationThemeResId = applicationTheme,
            activityThemes = resolvedThemes,
            activityOrientations = resolvedOrientations,
            usesLibraries = usesLibraries.distinct(),
            staticSharedLibraries = staticSharedLibraries.distinct()
        )
    }

    private fun resolveClassName(pkg: String?, rawName: String?): String? {
        val name = rawName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val p = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: return name
        return when {
            name.startsWith(".") -> "$p$name"
            !name.contains(".") -> "$p.$name"
            else -> name
        }
    }

    private fun readStringPool(buf: ByteBuffer, chunkStart: Int, chunkSize: Int): List<String> {
        val stringCount = buf.int
        buf.int // styleCount
        val flags = buf.int
        val stringsStart = buf.int
        buf.int // stylesStart
        val isUtf8 = (flags and (1 shl 8)) != 0

        val offsets = IntArray(stringCount)
        for (i in 0 until stringCount) {
            offsets[i] = buf.int
        }

        val poolBase = chunkStart + stringsStart
        val out = ArrayList<String>(stringCount)
        val chunkEnd = chunkStart + chunkSize
        for (i in 0 until stringCount) {
            val pos = poolBase + offsets[i]
            if (pos < 0 || pos >= chunkEnd) {
                out.add("")
                continue
            }
            buf.position(pos)
            val str = if (isUtf8) readUtf8(buf, chunkEnd) else readUtf16(buf, chunkEnd)
            out.add(str)
        }
        return out
    }

    private fun readUtf8(buf: ByteBuffer, limit: Int): String {
        if (buf.position() >= limit) return ""
        // skip char count (1 or 2 bytes)
        val b0 = buf.get().toInt() and 0xFF
        if ((b0 and 0x80) != 0 && buf.position() < limit) buf.get()
        if (buf.position() >= limit) return ""
        var byteLen = buf.get().toInt() and 0xFF
        if ((byteLen and 0x80) != 0 && buf.position() < limit) {
            byteLen = ((byteLen and 0x7F) shl 8) or (buf.get().toInt() and 0xFF)
        }
        val safeLen = byteLen.coerceIn(0, (limit - buf.position()).coerceAtLeast(0))
        val bytes = ByteArray(safeLen)
        buf.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun readUtf16(buf: ByteBuffer, limit: Int): String {
        if (buf.position() + 2 > limit) return ""
        var charLen = buf.short.toInt() and 0xFFFF
        if ((charLen and 0x8000) != 0 && buf.position() + 2 <= limit) {
            charLen = ((charLen and 0x7FFF) shl 16) or (buf.short.toInt() and 0xFFFF)
        }
        val byteLen = (charLen * 2).coerceIn(0, (limit - buf.position()).coerceAtLeast(0))
        val bytes = ByteArray(byteLen)
        buf.get(bytes)
        return String(bytes, Charsets.UTF_16LE)
    }
}
