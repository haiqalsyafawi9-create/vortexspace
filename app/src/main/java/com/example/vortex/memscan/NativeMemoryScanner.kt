package com.example.vortex.memscan

import android.util.Log

/**
 * Native JNI bridge for libvortex_memscan.so.
 * STRICTLY LAZY-LOADED: System.loadLibrary("vortex_memscan") is NEVER invoked
 * unless the user explicitly enables the built-in Memory Scanner in Settings
 * and opens an active scan session.
 */
object NativeMemoryScanner {
    private const val TAG = "NativeMemoryScanner"

    @Volatile
    var isLibraryLoaded: Boolean = false
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (isLibraryLoaded) return true
        return try {
            System.loadLibrary("vortex_memscan")
            isLibraryLoaded = true
            Log.i(TAG, "Lazy-loaded libvortex_memscan.so on demand")
            true
        } catch (t: UnsatisfiedLinkError) {
            Log.w(TAG, "Unable to load libvortex_memscan.so: ${t.message}")
            false
        }
    }

    fun countWritableRegions(pid: Int): Int {
        if (!isLibraryLoaded) return 0
        return nativeCountWritableRegions(pid)
    }

    fun scanInt32(pid: Int, targetValue: Int, maxResults: Int = 256): LongArray {
        if (!isLibraryLoaded) return LongArray(0)
        return nativeScanInt32(pid, targetValue, maxResults)
    }

    fun refineInt32(pid: Int, previousAddresses: LongArray, newValue: Int): LongArray {
        if (!isLibraryLoaded) return LongArray(0)
        return nativeRefineInt32(pid, previousAddresses, newValue)
    }

    fun readInt32(pid: Int, address: Long): Int {
        if (!isLibraryLoaded) return 0
        return nativeReadInt32(pid, address)
    }

    fun writeInt32(pid: Int, address: Long, newValue: Int): Boolean {
        if (!isLibraryLoaded) return false
        return nativeWriteInt32(pid, address, newValue)
    }

    private external fun nativeCountWritableRegions(pid: Int): Int
    private external fun nativeScanInt32(pid: Int, targetValue: Int, maxResults: Int): LongArray
    private external fun nativeRefineInt32(pid: Int, previousAddresses: LongArray, newValue: Int): LongArray
    private external fun nativeReadInt32(pid: Int, address: Long): Int
    private external fun nativeWriteInt32(pid: Int, address: Long, newValue: Int): Boolean
}
