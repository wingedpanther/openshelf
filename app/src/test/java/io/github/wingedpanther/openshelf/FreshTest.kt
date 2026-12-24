package io.github.wingedpanther.openshelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshTest {
    private fun apk(name: String, abi: String = "any") = Apk(name, abi, "https://github.com/o/r/releases/download/x/$name", 100)

    private fun app(version: String = "v1.2.0", date: String = "2026-12-01", code: Long = 120, apks: List<Apk> = listOf(apk("app-tv-1.2.0.apk"))) = App(
        id = "o_r", repo = "o/r", name = "R", pkg = "o.r", versionCode = code, versionName = version.removePrefix("v"), minSdk = null,
        room = "Other", note = "", desc = "", maker = "o", stars = 10, licence = null, archived = false, streams = false,
        version = version, date = date, certSha256 = null, art = AppArt(null, null, null, emptyList()),
        apks = apks, releases = listOf(Release(version, date)), forkOf = null, parentStars = 0,
    )

    @Test fun namesMatchWhenOnlyTheNumbersChange() {
        assertEquals(Fresh.shape("app-tv-1.2.0.apk"), Fresh.shape("app-tv-1.10.3.apk"))
        assertTrue(Fresh.shape("app-tv-1.2.0.apk") != Fresh.shape("app-mobile-1.2.0.apk"))
    }

    @Test fun aNewReleaseIsMatchedFileByFileAndKeepsTheListedAbi() {
        val listed = listOf(apk("app-arm64-v8a-1.0.apk", "arm64-v8a"), apk("app-armeabi-v7a-1.0.apk", "armeabi-v7a"))
        val assets = listOf(apk("app-arm64-v8a-1.1.apk", "arm64-v8a"), apk("app-armeabi-v7a-1.1.apk", "armeabi-v7a"), apk("app-phone-1.1.apk"))
        val out = Fresh.match(listed, assets, listed[0])!!
        assertEquals(listOf("app-arm64-v8a-1.1.apk", "app-armeabi-v7a-1.1.apk"), out.map { it.name })
        assertEquals(listOf("arm64-v8a", "armeabi-v7a"), out.map { it.abi })
    }

    @Test fun aReleaseWithoutTheFileThisTvUsesIsSkipped() {
        val listed = listOf(apk("app-tv-1.0.apk"))
        assertNull(Fresh.match(listed, listOf(apk("app-1.1.apk")), listed[0]))
        assertNull(Fresh.match(listed, listOf(apk("app-tv-1.1.apk"), apk("app-tv-2.0.apk")), listed[0]))
        assertNull(Fresh.match(listed, emptyList(), listed[0]))
    }

    @Test fun theOverlayRaisesTheVersionAboveWhatIsInstalled() {
        val f = FreshRelease("v1.3.0", "2026-12-10", listOf(apk("app-tv-1.3.0.apk")), base = 125)
        val a = Fresh.overlay(app(), f)
        assertEquals("v1.3.0", a.version)
        assertEquals("1.3.0", a.versionName)
        assertEquals(126L, a.versionCode)
        assertEquals("2026-12-10", a.date)
        assertEquals(listOf("v1.3.0", "v1.2.0"), a.releases.map { it.tag })
        assertTrue(Installed(125, "1.2.0", emptySet()).behind(a))
        assertTrue(!Installed(126, "1.3.0", emptySet()).behind(a))
    }

    @Test fun theOverlayStepsAsideOnceTheCatalogCatchesUp() {
        val f = FreshRelease("v1.3.0", "2026-12-10", listOf(apk("app-tv-1.3.0.apk")), base = 125)
        val caught = app(version = "v1.3.0", date = "2026-12-10")
        assertSame(caught, Fresh.overlay(caught, f))
        val newer = app(version = "v1.4.0", date = "2026-12-14")
        assertSame(newer, Fresh.overlay(newer, f))
    }

    @Test fun versionNumbersAreComparedWithoutPrefixesOrSuffixes() {
        assertEquals("1.3.0", Fresh.numbers("v1.3.0"))
        assertEquals("1.3.0", Fresh.numbers("release-1.3.0-tv"))
        assertNull(Fresh.numbers("nightly"))
    }

    @Test fun savedReleasesSurviveARestart() {
        val map = mapOf("o_r" to FreshRelease("v1.3.0", "2026-12-10", listOf(apk("app-tv-1.3.0.apk", "arm64-v8a")), 125))
        assertEquals(map, Fresh.read(Fresh.write(map)))
    }

    @Test fun aNewTagWithTheSameFileIsNotAnUpdate() {
        val home = app(version = "v0.15.5", apks = listOf(apk("Home-1.13.79.apk"))).copy(versionName = "1.13.79", versionCode = 117)
        val f = FreshRelease("v0.15.6", "2026-12-22", listOf(apk("Home-1.13.79.apk")), base = 117)
        assertSame(home, Fresh.overlay(home, f))
        val hashed = home.copy(apks = listOf(apk("Home-1.13.79.apk").copy(sha256 = "aa")))
        assertSame(hashed, Fresh.overlay(hashed, f.copy(apks = listOf(apk("Home-1.13.79.apk").copy(sha256 = "aa", size = 5)))))
        assertTrue(Fresh.overlay(hashed, f.copy(apks = listOf(apk("Home-1.13.79.apk").copy(sha256 = "bb")))) !== hashed)
    }

    @Test fun theVersionComesFromTheFileNameWhenTheTagIsSomethingElse() {
        val home = app(version = "v0.15.5", apks = listOf(apk("Home-1.13.79.apk"))).copy(versionName = "1.13.79", versionCode = 117)
        val a = Fresh.overlay(home, FreshRelease("v0.15.7", "2026-12-24", listOf(apk("Home-1.13.80.apk")), base = 117))
        assertEquals("1.13.80", a.versionName)
        val rebuilt = Fresh.overlay(home, FreshRelease("v0.15.6", "2026-12-22", listOf(apk("Home-1.13.79.apk").copy(sha256 = "new")), base = 117))
        assertEquals("1.13.79", rebuilt.versionName)
        assertTrue(!Installed(117, "1.13.79", emptySet()).behind(rebuilt))
        assertTrue(Installed(110, "1.13.71", emptySet()).behind(rebuilt))
        assertEquals("v0.15.7", a.version)
        val plain = app(apks = listOf(apk("app-tv.apk")))
        assertEquals("1.3.0", Fresh.overlay(plain, FreshRelease("v1.3.0", "2026-12-10", listOf(apk("app-tv.apk").copy(size = 200)), base = 120)).versionName)
    }
}
