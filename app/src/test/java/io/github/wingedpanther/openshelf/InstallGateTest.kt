package io.github.wingedpanther.openshelf

import org.junit.Assert.assertEquals
import org.junit.Test

class InstallGateTest {
    @Test fun allowedInstallsGoStraightThrough() {
        assertEquals(Gate.GO, installGate(canInstall = true, restricted = true, asked = true))
    }

    @Test fun firstPressWithoutPermissionAsks() {
        assertEquals(Gate.ASK, installGate(canInstall = false, restricted = false, asked = false))
    }

    @Test fun secondPressTriesAnywayAndLetsAndroidDecide() {
        assertEquals(Gate.TRY, installGate(canInstall = false, restricted = false, asked = true))
    }

    @Test fun aTvRestrictionBlocksWithoutOpeningSettings() {
        assertEquals(Gate.BLOCKED, installGate(canInstall = false, restricted = true, asked = false))
        assertEquals(Gate.BLOCKED, installGate(canInstall = false, restricted = true, asked = true))
    }
}
