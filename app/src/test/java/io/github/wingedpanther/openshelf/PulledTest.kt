package io.github.wingedpanther.openshelf

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PulledTest {
    private fun apk(name: String) = Apk(name, "any", "https://github.com/o/r/releases/download/x/$name", 100)

    private fun app(
        version: String = "v1.2.0", code: Long = 120, pulled: String? = null, repo: String = "o/r",
        releases: List<Release> = listOf(Release("v1.3.0", "2026-12-10", "crashes"), Release("v1.2.0", "2026-12-01")),
        date: String = "2026-12-01",
    ) = App(
        id = repo, repo = repo, name = "R", pkg = "o.r", versionCode = code, versionName = version.removePrefix("v"), minSdk = null,
        room = "Other", note = "", desc = "", maker = "o", stars = 100, licence = null, archived = false, streams = false,
        version = version, date = date, certSha256 = null, art = AppArt(null, null, null, emptyList()),
        apks = listOf(apk("app-tv-${version.removePrefix("v")}.apk")), releases = releases, forkOf = null, parentStars = 0, pulled = pulled,
    )

    private fun installed(name: String, code: Long) = Installed(code, name, emptySet())

    private fun json(extra: String, releaseExtra: String) = JSONObject(
        """{"id":"o-r","repo":"o/r","name":"R","package":"o.r","versionCode":1,"room":"Other","note":"","maker":"o","stars":1,
           "version":"v1","date":"2026-12-01","apks":[],"releases":[{"tag":"v1","date":"2026-12-01"$releaseExtra}]$extra}""",
    )

    @Test fun parsesWithAndWithoutTheFields() {
        val plain = Catalog.parse(json("", ""))
        assertNull(plain.pulled)
        assertNull(plain.releases[0].pulled)
        val marked = Catalog.parse(json(""","pulled":"adware"""", ""","pulled":"crashes""""))
        assertEquals("adware", marked.pulled)
        assertEquals("crashes", marked.releases[0].pulled)
    }

    @Test fun theInstalledVersionIsMatchedWithOrWithoutV() {
        val note = PulledNote(wholeApp = false, reason = "crashes")
        assertEquals(note, pulledNote(app(), "1.3.0"))
        assertEquals(note, pulledNote(app(), "v1.3.0"))
        assertEquals(note, pulledNote(app(releases = listOf(Release("1.3.0", "", "crashes"))), "v1.3.0"))
        assertNull(pulledNote(app(), "1.2.0"))
        assertNull(pulledNote(app(), "1.3"))
        assertNull(pulledNote(app(), null))
    }

    @Test fun aPulledAppIsPulledWhateverIsInstalled() {
        assertEquals(PulledNote(true, "adware"), pulledNote(app(pulled = "adware"), "1.3.0"))
        assertEquals(PulledNote(true, "adware"), pulledNote(app(pulled = "adware"), null))
    }

    @Test fun aPulledVersionWithNothingNewerGoesBack() {
        assertTrue(goBackFromPulled(app(), installed("1.3.0", 130)))
        assertFalse(installed("1.3.0", 130).behind(app()))
        // Same version code on every build: the names still say it is older.
        assertTrue(goBackFromPulled(app(code = 1), installed("1.3.0", 1)))
        assertFalse(goBackFromPulled(app(), installed("1.2.0", 120)))
    }

    @Test fun aFixIsAnOrdinaryUpdate() {
        val fixed = app(version = "v1.4.0", code = 140)
        assertTrue(installed("1.3.0", 130).behind(fixed))
        assertFalse(goBackFromPulled(fixed, installed("1.3.0", 130)))
    }

    @Test fun aPulledAppNeitherUpdatesNorGoesBack() {
        val gone = app(version = "v1.4.0", code = 140, pulled = "adware")
        assertFalse(installed("1.3.0", 130).behind(gone))
        assertFalse(goBackFromPulled(gone, installed("1.3.0", 130)))
    }

    @Test fun pulledAppsAreLeftOutOfLists() {
        val list = listOf(app(repo = "a/b"), app(repo = "c/d", pulled = "adware"))
        assertEquals(listOf("a/b"), listable(list).map { it.repo })
        assertEquals(listOf("a/b"), CatalogUpdate.added(emptySet(), list).map { it.repo })
    }

    @Test fun aPulledReleaseIsNotAWayBack() {
        assertNull(goBackTo("v1.3.0", "1.4.0", app().releases))
        assertEquals("v1.2.0", goBackTo("v1.2.0", "1.4.0", app().releases))
    }

    @Test fun freshIgnoresAPulledTagEvenWhenSaved() {
        val f = FreshRelease("v1.3.0", "2026-12-10", listOf(apk("app-tv-1.3.0.apk")), base = 120)
        val listed = app()
        val saved = Fresh.read(Fresh.write(mapOf(listed.id to f))).getValue(listed.id)
        assertSame(listed, Fresh.overlay(listed, saved))
        val gone = app(pulled = "adware", releases = emptyList())
        assertSame(gone, Fresh.overlay(gone, f))
    }

    @Test fun freshStillOffersALaterRelease() {
        val f = FreshRelease("v1.4.0", "2026-12-20", listOf(apk("app-tv-1.4.0.apk")), base = 120)
        val a = Fresh.overlay(app(), f)
        assertEquals("v1.4.0", a.version)
        assertEquals("crashes", pulledNote(a, "1.3.0")?.reason)
    }

    @Test fun aLinkedRepoDoesNotOfferAPulledRelease() {
        val linked = app(version = "v1.3.0", code = 121, releases = listOf(Release("v1.3.0", "2026-12-10")))
        val held = withPulls(linked, app(), installedCode = 120)
        assertEquals(120L, held.versionCode)
        assertEquals("crashes", pulledNote(held, "1.3.0")?.reason)
        val gone = withPulls(linked, app(pulled = "adware"), installedCode = 120)
        assertEquals("adware", gone.pulled)
        assertFalse(installed("1.2.0", 120).behind(gone))
        val later = app(version = "v1.4.0", code = 121, releases = listOf(Release("v1.4.0", "2026-12-20")))
        assertEquals(121L, withPulls(later, app(), installedCode = 120).versionCode)
        assertSame(linked, withPulls(linked, null, installedCode = 120))
    }
}
