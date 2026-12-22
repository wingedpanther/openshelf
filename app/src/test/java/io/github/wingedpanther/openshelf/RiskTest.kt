package io.github.wingedpanther.openshelf

import org.junit.Assert.assertEquals
import org.junit.Test

class RiskTest {
    @Test fun nothingOrOrdinaryPermissionsIsNoRisk() {
        assertEquals(emptyList<Risk>(), risksOf(emptyList(), emptyList()))
        assertEquals(emptyList<Risk>(), risksOf(listOf("android.permission.INTERNET", "android.permission.WAKE_LOCK"), emptyList()))
    }

    @Test fun askingToDrawOverOrInstallAppsIsARisk() {
        assertEquals(listOf(Risk.OVERLAY), risksOf(listOf("android.permission.SYSTEM_ALERT_WINDOW"), emptyList()))
        assertEquals(listOf(Risk.INSTALL_APPS), risksOf(listOf("android.permission.REQUEST_INSTALL_PACKAGES"), emptyList()))
    }

    @Test fun bindPermissionsOnlyCountWhenGuardingAComponent() {
        assertEquals(listOf(Risk.ACCESSIBILITY), risksOf(emptyList(), listOf("android.permission.BIND_ACCESSIBILITY_SERVICE")))
        assertEquals(emptyList<Risk>(), risksOf(listOf("android.permission.BIND_ACCESSIBILITY_SERVICE"), emptyList()))
    }

    @Test fun notificationAccessAndDeviceAdminNeedAGuardedComponent() {
        assertEquals(listOf(Risk.NOTIFICATIONS), risksOf(emptyList(), listOf("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")))
        assertEquals(listOf(Risk.DEVICE_ADMIN), risksOf(emptyList(), listOf("android.permission.BIND_DEVICE_ADMIN")))
        assertEquals(emptyList<Risk>(), risksOf(listOf("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", "android.permission.BIND_DEVICE_ADMIN"), emptyList()))
    }

    @Test fun allFiveComeBackOnceEachMostSeriousFirst() {
        val requested = listOf("android.permission.REQUEST_INSTALL_PACKAGES", "android.permission.INTERNET", "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.SYSTEM_ALERT_WINDOW")
        val guarded = listOf("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", "android.permission.BIND_ACCESSIBILITY_SERVICE", "android.permission.BIND_DEVICE_ADMIN", "android.permission.BIND_ACCESSIBILITY_SERVICE")
        assertEquals(listOf(Risk.ACCESSIBILITY, Risk.DEVICE_ADMIN, Risk.NOTIFICATIONS, Risk.OVERLAY, Risk.INSTALL_APPS), risksOf(requested, guarded))
    }

    @Test fun aFreshInstallWarnsAboutEverything() {
        assertEquals(listOf(Risk.OVERLAY, Risk.INSTALL_APPS), risksToShow(listOf(Risk.OVERLAY, Risk.INSTALL_APPS), null))
    }

    @Test fun anUpdateWarnsOnlyAboutWhatIsNew() {
        assertEquals(emptyList<Risk>(), risksToShow(listOf(Risk.OVERLAY, Risk.INSTALL_APPS), listOf(Risk.OVERLAY, Risk.INSTALL_APPS)))
        assertEquals(listOf(Risk.ACCESSIBILITY), risksToShow(listOf(Risk.ACCESSIBILITY, Risk.OVERLAY), listOf(Risk.OVERLAY)))
    }

    @Test fun anUpdateThatDropsARiskWarnsAboutNothing() {
        assertEquals(emptyList<Risk>(), risksToShow(listOf(Risk.OVERLAY), listOf(Risk.OVERLAY, Risk.INSTALL_APPS)))
        assertEquals(emptyList<Risk>(), risksToShow(emptyList(), listOf(Risk.ACCESSIBILITY)))
    }
}
