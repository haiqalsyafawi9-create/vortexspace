package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.vortex.memscan.LazyMemoryScannerController
import com.example.vortex.model.ProfilePreset
import com.example.vortex.nativebridge.VortexNativeCore
import com.example.vortex.storage.VirtualStorageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app_name and verify VortexSpace identity`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("VortexSpace", appName)
    }

    @Test
    fun `virtual storage isolates data and obb under Android_VortexSpace`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = VirtualStorageManager(context)
        storage.bindIoRedirectionForSession("VortexSpace", "com.test.rpg", ProfilePreset.CLEAN_DEFAULT)

        val translatedObb = VortexNativeCore.translatePath(
            "/sdcard/Android/obb/com.test.rpg/main.1.com.test.rpg.obb"
        )
        assertTrue(translatedObb.contains("Android_VortexSpace/obb/com.test.rpg/main.1.com.test.rpg.obb"))
    }

    @Test
    fun `lazy memory scanner stays unloaded when disabled in settings`() {
        val controller = LazyMemoryScannerController()
        val initialized = controller.initializeIfAllowed(isEnabledInSettings = false)
        assertFalse(initialized)
        assertFalse(controller.isInitialized())
    }
}
