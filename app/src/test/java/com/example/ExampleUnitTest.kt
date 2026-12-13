package com.example

import com.example.vortex.engine.AxmlManifestParser
import com.example.vortex.memscan.LazyMemoryScannerController
import com.example.vortex.model.ProfilePreset
import com.example.vortex.nativebridge.VortexNativeCore
import com.example.vortex.runtime.CrashLogParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExampleUnitTest {

    @Test
    fun ioRedirection_translatesDataAndObbWithoutCopying() {
        VortexNativeCore.clearRedirectRules()
        VortexNativeCore.addRedirectRule(
            "/storage/emulated/0/Android/obb/com.demo.rpg",
            "/data/user/0/com.aistudio.vortexspace.qrmxkp/files/Android_VortexSpace/obb/com.demo.rpg"
        )
        val translated = VortexNativeCore.translatePath(
            "/storage/emulated/0/Android/obb/com.demo.rpg/main.1.com.demo.rpg.obb"
        )
        assertTrue(translated.endsWith("Android_VortexSpace/obb/com.demo.rpg/main.1.com.demo.rpg.obb"))
        assertTrue(VortexNativeCore.getRedirectHitCount() >= 1L)
    }

    @Test
    fun lazyMemoryScanner_staysUnloadedWhenDisabled() {
        val controller = LazyMemoryScannerController()
        val ok = controller.initializeIfAllowed(isEnabledInSettings = false)
        assertFalse(ok)
        assertFalse(controller.isInitialized())
    }

    @Test
    fun crashLogParser_extractsNativeSignalAndPreservesHost() {
        val tmp = File.createTempFile("vortex_test_crash", ".log")
        try {
            tmp.writeText("SIGNAL=SIGSEGV (Segmentation Fault)\nPID=4123\nFAULT_ADDR=0x10\n")
            val report = CrashLogParser.parseCrashFile(tmp, "com.demo.rpg", "Demo RPG")
            assertNotNull(report)
            assertEquals(":guest_p0", report!!.processName)
            assertTrue(report.crashType.contains("SIGSEGV"))
            assertTrue(report.hostSurvived)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun profileExtra_defaultsSafelyOnInvalidInput() {
        assertEquals(ProfilePreset.CLEAN_DEFAULT, CrashLogParser.profileFromExtra("UNKNOWN"))
        assertEquals(ProfilePreset.ISOLATED_SAVE, CrashLogParser.profileFromExtra("ISOLATED_SAVE"))
    }

    @Test
    fun axmlParser_handlesTruncatedOrEmptyGracefully() {
        val tiny = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x00080003).putInt(8).array()
        val parsed = AxmlManifestParser.parseAxml(tiny)
        assertNotNull(parsed)
        assertEquals(null, parsed!!.launcherActivityClassName)
    }
}
