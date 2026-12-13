package com.example.vortex.nativebridge

import android.util.Log

/**
 * JNI bridge for libvortex_core.so (IO Redirection PLT/GOT hook engine + POSIX signal crash guard).
 * Provides graceful fallback when running in JVM unit tests without native .so binaries.
 */
object VortexNativeCore {
    private const val TAG = "VortexNativeCore"

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    // Fallback rule store for host JVM unit tests when native library isn't loaded
    private val jvmFallbackRules = mutableListOf<Pair<String, String>>()
    private var jvmFallbackHits: Long = 0L

    init {
        try {
            System.loadLibrary("vortex_core")
            isNativeLoaded = true
        } catch (t: UnsatisfiedLinkError) {
            runCatching { Log.w(TAG, "libvortex_core not loaded (JVM/test fallback active): ${t.message}") }
            isNativeLoaded = false
        }
    }

    fun clearRedirectRules() {
        if (isNativeLoaded) {
            nativeClearRedirectRules()
        } else {
            synchronized(jvmFallbackRules) { jvmFallbackRules.clear() }
        }
    }

    fun addRedirectRule(sourcePrefix: String, targetPrefix: String) {
        if (isNativeLoaded) {
            nativeAddRedirectRule(sourcePrefix, targetPrefix)
        } else {
            synchronized(jvmFallbackRules) {
                jvmFallbackRules.add(sourcePrefix to targetPrefix)
            }
        }
    }

    fun installIoHooks(): Boolean {
        return if (isNativeLoaded) nativeInstallIoHooks() else true
    }

    fun translatePath(inputPath: String): String {
        if (isNativeLoaded) {
            return nativeTranslatePath(inputPath)
        }
        synchronized(jvmFallbackRules) {
            for ((src, dst) in jvmFallbackRules) {
                if (inputPath.startsWith(src) &&
                    (inputPath.length == src.length ||
                        inputPath[src.length] == '/' ||
                        src.endsWith('/'))
                ) {
                    jvmFallbackHits++
                    return dst + inputPath.substring(src.length)
                }
            }
        }
        return inputPath
    }

    fun getRedirectHitCount(): Long {
        return if (isNativeLoaded) nativeGetRedirectHitCount() else jvmFallbackHits
    }

    fun installCrashGuard(crashReportPath: String) {
        if (isNativeLoaded) {
            nativeInstallCrashGuard(crashReportPath)
        }
    }

    fun triggerTestSegfault() {
        if (isNativeLoaded) {
            nativeTriggerTestSegfault()
        } else {
            throw RuntimeException("Simulated native SIGSEGV in JVM fallback")
        }
    }

    fun getAbiArch(): String {
        return if (isNativeLoaded) nativeGetAbiArch() else (android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
    }

    fun exemptHiddenApis(): Boolean {
        return if (isNativeLoaded) runCatching { nativeExemptHiddenApis() }.getOrDefault(false) else false
    }

    private external fun nativeClearRedirectRules()
    private external fun nativeAddRedirectRule(sourcePrefix: String, targetPrefix: String)
    private external fun nativeInstallIoHooks(): Boolean
    private external fun nativeTranslatePath(inputPath: String): String
    private external fun nativeGetRedirectHitCount(): Long
    private external fun nativeInstallCrashGuard(crashReportPath: String)
    private external fun nativeTriggerTestSegfault()
    private external fun nativeGetAbiArch(): String
    private external fun nativeExemptHiddenApis(): Boolean
}
