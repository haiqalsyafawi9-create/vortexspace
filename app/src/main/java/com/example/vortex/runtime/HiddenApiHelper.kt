package com.example.vortex.runtime

import android.os.Build
import android.util.Log
import com.example.vortex.nativebridge.VortexNativeCore
import java.lang.reflect.Method

/**
 * Exempts Android 9+ hidden API restrictions within the isolated :guest_p0 process
 * using meta-reflection / VMRuntime so ActivityThread & Instrumentation hooking can run.
 */
object HiddenApiHelper {
    private const val TAG = "HiddenApiHelper"

    @Volatile
    private var attempted = false

    @Volatile
    var isExempted: Boolean = false
        private set

    fun exemptAll(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            isExempted = true
            return true
        }
        if (attempted) return isExempted
        attempted = true

        isExempted = if (VortexNativeCore.exemptHiddenApis()) {
            true
        } else {
            runCatching {
                val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
                val getDeclaredMethod = Class::class.java.getDeclaredMethod(
                    "getDeclaredMethod",
                    String::class.java,
                    arrayOf<Class<*>>().javaClass
                )
                val vmRuntimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
                val getRuntime = getDeclaredMethod.invoke(
                    vmRuntimeClass,
                    "getRuntime",
                    emptyArray<Class<*>>()
                ) as Method
                val setHiddenApiExemptions = getDeclaredMethod.invoke(
                    vmRuntimeClass,
                    "setHiddenApiExemptions",
                    arrayOf(emptyArray<String>().javaClass)
                ) as Method

                val runtime = getRuntime.invoke(null)
                setHiddenApiExemptions.invoke(runtime, arrayOf("L"))
                true
            }.getOrElse { firstErr ->
                runCatching { Log.w(TAG, "Meta-reflection hidden-api exempt fallback failed: ${firstErr.message}") }
                false
            }
        }
        return isExempted
    }
}
