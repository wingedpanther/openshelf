"""python3 -m unittest discover -s tools"""
import json
import tempfile
import unittest
from datetime import timedelta
from pathlib import Path
from unittest import mock

import announce
import crawl
import publish


def day(ago):
    return (crawl.TODAY - timedelta(days=ago)).strftime("%Y-%m-%dT00:00:00Z")


def asset(tag):
    return {"name": f"app-tv-{tag}.apk", "size": 100, "downloadUrl": f"https://github.com/o/r/{tag}.apk",
            "downloadCount": 1, "digest": "sha256:" + tag}


def release(tag, ago, **flags):
    return {"tagName": tag, "publishedAt": day(ago), "isPrerelease": False, "isDraft": False,
            "releaseAssets": {"nodes": [asset(tag)]}, **flags}


def repo(full, releases, stars=100):
    owner, name = full.split("/")
    return {"nameWithOwner": full, "isFork": False, "isArchived": False, "stargazerCount": stars, "description": name,
            "pushedAt": day(1), "licenseInfo": None, "owner": {"login": owner}, "parent": None,
            "repositoryTopics": {"nodes": []}, "latestRelease": releases[0], "releases": {"nodes": releases}}


def facts(tag, code, cert="key", package="o.r"):
    return {"leanback": True, "package": package, "versionCode": code, "versionName": tag.lstrip("v"), "minSdk": 21,
            "label": "Rrr", "cert": cert, "perms": [], "tag": tag, "asset": f"app-tv-{tag}.apk"}


def crawl_and_build(meta, apks, pulled, work=None, packs=()):
    """Run the inspect and build stages with APK reading replaced by the `apks` table."""
    def read(a):
        got = apks[a["downloadUrl"]]
        if isinstance(got, Exception):
            raise got
        return dict(got)

    overrides = {"names": {}, "notes": {}, "rooms": {}, "pulled": pulled, "packs": list(packs)}
    with tempfile.TemporaryDirectory() as tmp, mock.patch.object(crawl, "OVERRIDES", overrides), \
            mock.patch.object(crawl, "inspect_one", read), mock.patch.object(crawl, "log") as log:
        work = work or Path(tmp)
        (work / "enrich.json").write_text(json.dumps(meta))
        crawl.inspect(work)
        out = Path(tmp) / "catalog.json"
        crawl.build(work, out)
        catalog = json.loads(out.read_text())
    catalog["log"] = [" ".join(map(str, c.args)) for c in log.call_args_list]
    return catalog


def url(full, tag):
    return f"https://github.com/o/r/{tag}.apk" if full == "o/r" else f"https://github.com/{full}/{tag}.apk"


def simple(tags=("v3", "v2", "v1")):
    meta = {"o/r": repo("o/r", [release(t, 10 * (i + 1)) for i, t in enumerate(tags)])}
    apks = {url("o/r", t): facts(t, int(t[1:]) * 10) for t in tags}
    return meta, apks


class Helpers(unittest.TestCase):
    def test_tag_must_match_exactly(self):
        pulled = {"o/r@v1.4.0": "bad"}
        self.assertEqual("bad", crawl.pulled_reason(pulled, "o/r", "v1.4.0"))
        self.assertIsNone(crawl.pulled_reason(pulled, "o/r", "1.4.0"))
        self.assertIsNone(crawl.pulled_reason(pulled, "o/r"))

    def test_keys_matching_nothing_are_listed(self):
        meta, _ = simple()
        pulled = {"o/r": "a", "o/r@v2": "b", "o/r@2": "c", "o/x": "d", "o/x@v1": "e"}
        self.assertEqual(["o/r@2", "o/x", "o/x@v1"], crawl.unmatched_pulls(pulled, meta))

    def test_fallbacks_skip_drafts_prereleases_pulled_old_and_later_ones(self):
        m = repo("o/r", [release("v7", 0), release("v6", 1), release("v5", 2, isDraft=True),
                         release("v4", 3, isPrerelease=True), release("v3", 4), release("v2", 5), release("v1", 2000)])
        got = crawl.fallbacks(m, "o/r", {"o/r@v6": "a", "o/r@v3": "b"}, m["releases"]["nodes"][1])
        self.assertEqual(["v2"], [r["tagName"] for r in got])

    def test_a_release_published_again_does_not_jump_the_queue(self):
        m = repo("o/r", [release("v3", 1), release("v2", 9), release("v1", 5)])
        got = crawl.fallbacks(m, "o/r", {}, m["latestRelease"])
        self.assertEqual(["v2", "v1"], [r["tagName"] for r in got])

    def test_fallbacks_are_capped(self):
        m = repo("o/r", [release(f"v{n}", 30 - n) for n in range(12, 0, -1)])
        got = crawl.fallbacks(m, "o/r", {}, m["latestRelease"])
        self.assertEqual(["v11", "v10", "v9", "v8", "v7"], [r["tagName"] for r in got])


class Catalogue(unittest.TestCase):
    def test_nothing_pulled_is_as_before(self):
        meta, apks = simple()
        out = crawl_and_build(meta, apks, {})
        app = out["apps"][0]
        self.assertEqual(("v3", 30, "v3"), (app["version"], app["versionCode"], app["apks"][0]["sha256"]))
        self.assertEqual([{"tag": t, "date": day(a)[:10]} for t, a in (("v3", 10), ("v2", 20), ("v1", 30))], app["releases"])
        self.assertNotIn("pulled", app)

    def test_pulled_latest_offers_the_release_before(self):
        meta, apks = simple()
        app = crawl_and_build(meta, apks, {"o/r@v3": "crashes"})["apps"][0]
        self.assertEqual(("v2", 20, "2", day(20)[:10], "key", "v2"),
                         (app["version"], app["versionCode"], app["versionName"], app["date"], app["certSha256"], app["apks"][0]["sha256"]))
        self.assertEqual("https://github.com/o/r/v2.apk", app["apks"][0]["url"])
        self.assertEqual({"tag": "v3", "date": day(10)[:10], "pulled": "crashes"}, app["releases"][0])
        self.assertNotIn("pulled", app)

    def test_fallback_with_another_key_is_passed_over(self):
        meta, apks = simple()
        apks[url("o/r", "v2")] = facts("v2", 20, cert="other")
        app = crawl_and_build(meta, apks, {"o/r@v3": "crashes"})["apps"][0]
        self.assertEqual("v1", app["version"])

    def test_nothing_suitable_pulls_the_whole_app(self):
        meta, apks = simple(("v2", "v1"))
        apks[url("o/r", "v1")] = facts("v1", 10, cert="other")
        app = crawl_and_build(meta, apks, {"o/r@v2": "crashes"}, packs=[{"id": "p", "title": "P", "repos": ["o/r"]}])
        self.assertEqual(("v2", "crashes"), (app["apps"][0]["version"], app["apps"][0]["pulled"]))
        self.assertEqual([], app["packs"])

    def test_unreadable_pulled_apk_pulls_the_whole_app(self):
        meta, apks = simple(("v2", "v1"))
        meta["o/r"]["releases"]["nodes"][1]["releaseAssets"]["nodes"][0]["name"] = "app-v1.apk"
        meta["o/r"]["latestRelease"]["releaseAssets"]["nodes"][0]["name"] = "app-v2.apk"
        meta["o/r"]["releases"]["nodes"].append(release("v0-tv", 40))
        apks[url("o/r", "v2")] = ValueError("broken")
        apks[url("o/r", "v0-tv")] = facts("v0-tv", 1)
        app = crawl_and_build(meta, apks, {"o/r@v2": "crashes"})["apps"][0]
        self.assertEqual("crashes", app["pulled"])

    def test_whole_app_key(self):
        meta, apks = simple()
        out = crawl_and_build(meta, apks, {"o/r": "adware"}, packs=[{"id": "p", "title": "P", "repos": ["o/r"]}])
        self.assertEqual(("v3", "adware"), (out["apps"][0]["version"], out["apps"][0]["pulled"]))
        self.assertEqual([], out["packs"])

    def test_pulled_app_does_not_push_out_a_healthy_one(self):
        meta, apks = simple()
        meta["p/q"] = repo("p/q", [release("v9", 5)], stars=5000)
        apks[url("p/q", "v9")] = facts("v9", 90)
        meta["p/q"]["latestRelease"]["releaseAssets"]["nodes"][0]["downloadUrl"] = url("p/q", "v9")
        out = crawl_and_build(meta, apks, {"p/q": "adware"})
        self.assertEqual([("o/r", None), ("p/q", "adware")], [(a["repo"], a.get("pulled")) for a in out["apps"]])

    def test_pulled_release_older_than_the_newest_four_stays_listed(self):
        meta, apks = simple(("v6", "v5", "v4", "v3", "v2", "v1"))
        app = crawl_and_build(meta, apks, {"o/r@v1": "leaks"})["apps"][0]
        self.assertEqual(["v6", "v5", "v4", "v3", "v1"], [r["tag"] for r in app["releases"]])
        self.assertEqual("leaks", app["releases"][-1]["pulled"])

    def test_version_code_never_rises_above_the_pulled_one(self):
        meta, apks = simple()
        apks[url("o/r", "v2")] = facts("v2", 99)
        app = crawl_and_build(meta, apks, {"o/r@v3": "crashes"})["apps"][0]
        self.assertEqual(("v2", 30), (app["version"], app["versionCode"]))

    def test_cached_reading_is_redone_when_a_pull_comes_or_goes(self):
        meta, apks = simple()
        with tempfile.TemporaryDirectory() as tmp:
            run = lambda pulled: crawl_and_build(meta, apks, pulled, Path(tmp))["apps"][0]["version"]
            self.assertEqual("v3", run({}))
            self.assertEqual("v2", run({"o/r@v3": "crashes"}))
            self.assertEqual("v1", run({"o/r@v3": "crashes", "o/r@v2": "also"}))
            self.assertEqual("v3", run({}))

    def test_unmatched_key_is_warned_about(self):
        meta, apks = simple()
        out = crawl_and_build(meta, apks, {"o/r@3": "x"})
        self.assertIn("warning: pulled key 'o/r@3' matches no repo or release", out["log"])


class Site(unittest.TestCase):
    META = {"generated": "2026-12-21", "apps": [
        {"repo": "o/a", "name": "A", "code": 11111, "apks": [1], "stars": 5},
        {"repo": "o/b", "name": "B", "code": 22222, "apks": [1], "stars": 9, "pulled": "adware"}]}

    def test_pulled_apps_are_not_new(self):
        with tempfile.TemporaryDirectory() as tmp:
            before = Path(tmp) / "before.json"
            before.write_text(json.dumps({"generated": "2026-12-14", "apps": []}))
            self.assertEqual(["o/a"], publish.weeks(self.META, [before], None)[0]["repos"])

    def test_feed_and_announcement_leave_pulled_apps_out(self):
        weeks = [{"date": "2026-12-21", "repos": ["o/b", "o/a"]}]
        self.assertNotIn("22222", publish.feed(self.META, weeks))
        text = announce.message(self.META, weeks)
        self.assertIn("1 apps", text)
        self.assertIn("Most starred new one: A.", text)


if __name__ == "__main__":
    unittest.main()
