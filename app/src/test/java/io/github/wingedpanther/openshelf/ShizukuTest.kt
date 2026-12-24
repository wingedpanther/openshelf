package io.github.wingedpanther.openshelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuTest {
    @Test
    fun automaticUsesShizukuOnlyWhenItIsReady() {
        assertEquals(Route.SHIZUKU, installRoute(INSTALLER_AUTO, ShizukuState.READY))
        assertEquals(Route.SYSTEM, installRoute(INSTALLER_AUTO, ShizukuState.DENIED))
        assertEquals(Route.SYSTEM, installRoute(INSTALLER_AUTO, ShizukuState.MISSING))
    }

    @Test
    fun shizukuModeNeverFallsBack() {
        assertEquals(Route.SHIZUKU, installRoute(INSTALLER_SHIZUKU, ShizukuState.READY))
        assertEquals(Route.DENIED, installRoute(INSTALLER_SHIZUKU, ShizukuState.DENIED))
        assertEquals(Route.MISSING, installRoute(INSTALLER_SHIZUKU, ShizukuState.MISSING))
    }

    @Test
    fun androidModeIgnoresShizuku() {
        ShizukuState.entries.forEach { assertEquals(Route.SYSTEM, installRoute(INSTALLER_SYSTEM, it)) }
    }

    @Test
    fun pmOutputIsRead() {
        assertEquals(PmResult.Success, pmResult("Success\n"))
        assertEquals(PmResult.Success, pmResult("Performing Streamed Install\nSuccess"))
        val f = pmResult("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package x signatures do not match previously installed version; ignoring!]")
        assertTrue(f is PmResult.Failure)
        assertEquals("INSTALL_FAILED_UPDATE_INCOMPATIBLE", (f as PmResult.Failure).code)
        assertEquals("", (pmResult("Error: java.lang.SecurityException") as PmResult.Failure).code)
        assertEquals("Error: java.lang.SecurityException", (pmResult("Error: java.lang.SecurityException") as PmResult.Failure).text)
    }

    @Test
    fun pmErrorsMapToTheSameMessagesAsAndroid() {
        assertEquals(PmError.CONFLICT, pmError("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
        assertEquals(PmError.STORAGE, pmError("INSTALL_FAILED_INSUFFICIENT_STORAGE"))
        assertEquals(PmError.INCOMPATIBLE, pmError("INSTALL_FAILED_NO_MATCHING_ABIS"))
        assertEquals(PmError.INCOMPATIBLE, pmError("INSTALL_PARSE_FAILED_NOT_APK"))
        assertEquals(PmError.OTHER, pmError("INSTALL_FAILED_VERSION_DOWNGRADE"))
        assertEquals(PmError.OTHER, pmError(""))
    }

    @Test
    fun pmReadsTheApkFromStdin() {
        assertEquals(listOf("pm", "install", "-r", "-i", "io.github.wingedpanther.openshelf", "--user", "current", "-S", "1234"),
            pmCommand(1234, "io.github.wingedpanther.openshelf"))
    }

    @Test
    fun theNoteShowsOnceAfterAnUpdate() {
        assertTrue(noteDue(NOTE_CODE.toLong(), 0, updated = true))
        assertFalse(noteDue(NOTE_CODE.toLong(), 0, updated = false))
        assertFalse(noteDue(NOTE_CODE.toLong(), NOTE_CODE, updated = true))
        assertFalse(noteDue(NOTE_CODE - 1L, 0, updated = true))
    }
}
