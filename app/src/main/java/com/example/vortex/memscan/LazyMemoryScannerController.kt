package com.example.vortex.memscan

import com.example.vortex.model.MemoryMatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lazy-loading facade for the built-in Memory Scanner / Editor.
 * Instantiated and loads libvortex_memscan.so ONLY when Settings.memoryScannerEnabled == true
 * and the user explicitly opens the scanner tool inside a session.
 */
class LazyMemoryScannerController {
    private var loaded = false
    private var lastAddresses: LongArray = LongArray(0)

    fun isInitialized(): Boolean = loaded

    fun initializeIfAllowed(isEnabledInSettings: Boolean): Boolean {
        if (!isEnabledInSettings) return false
        if (!loaded) {
            loaded = NativeMemoryScanner.ensureLoaded()
        }
        return loaded
    }

    suspend fun inspectRegionCount(pid: Int): Int = withContext(Dispatchers.Default) {
        if (!loaded) return@withContext 0
        NativeMemoryScanner.countWritableRegions(pid)
    }

    suspend fun firstScanInt32(pid: Int, value: Int): List<MemoryMatch> = withContext(Dispatchers.Default) {
        if (!loaded) return@withContext emptyList()
        lastAddresses = NativeMemoryScanner.scanInt32(pid, value, 200)
        lastAddresses.map { addr ->
            MemoryMatch(address = addr, currentValue = value)
        }
    }

    suspend fun refineScanInt32(pid: Int, newValue: Int): List<MemoryMatch> = withContext(Dispatchers.Default) {
        if (!loaded || lastAddresses.isEmpty()) return@withContext emptyList()
        lastAddresses = NativeMemoryScanner.refineInt32(pid, lastAddresses, newValue)
        lastAddresses.map { addr ->
            MemoryMatch(address = addr, currentValue = newValue)
        }
    }

    suspend fun writeInt32(pid: Int, address: Long, newValue: Int): Boolean = withContext(Dispatchers.Default) {
        if (!loaded) return@withContext false
        NativeMemoryScanner.writeInt32(pid, address, newValue)
    }

    suspend fun readInt32(pid: Int, address: Long): Int = withContext(Dispatchers.Default) {
        if (!loaded) return@withContext 0
        NativeMemoryScanner.readInt32(pid, address)
    }

    fun resetSessionBuffers() {
        lastAddresses = LongArray(0)
    }
}
