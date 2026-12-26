package io.github.wingedpanther.openshelf

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class FreshRelease(val tag: String, val date: String, val apks: List<Apk>, val base: Long)

object Fresh {
    private const val PREFS = "fresh"
    private const val EVERY = 6 * 60 * 60 * 1000L
    private const val BATCH = 20
    private const val BATCH_TOKEN = 60

    var found by mutableStateOf<Map<String, FreshRelease>>(emptyMap())
        private set
    private var checked: Map<String, Long> = emptyMap()

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        found = runCatching { read(JSONObject(p.getString("found", null) ?: "{}")) }.getOrElse { emptyMap() }
        checked = runCatching {
            val o = JSONObject(p.getString("checked", null) ?: "{}")
            o.keys().asSequence().associateWith { o.getLong(it) }
        }.getOrElse { emptyMap() }
    }

    fun over(a: App): App = found[a.id]?.let { overlay(a, it) } ?: a

    internal fun overlay(a: App, f: FreshRelease): App {
        if (!applies(a, f)) return a
        return a.copy(
            version = f.tag, versionName = versionOf(a, f),
            versionCode = maxOf(a.versionCode, f.base + 1), date = f.date, apks = f.apks,
            releases = listOf(Release(f.tag, f.date)) + a.releases.filter { it.tag != f.tag },
        )
    }

    internal fun applies(a: App, f: FreshRelease) = f.tag != a.version && f.date > a.date && !same(a.apks, f.apks) &&
        a.pulled == null && a.releases.none { it.tag == f.tag && it.pulled != null }

    internal fun same(listed: List<Apk>, fresh: List<Apk>) = fresh.all { n ->
        listed.any { c -> if (c.sha256 != null && n.sha256 != null) c.sha256 == n.sha256 else c.name == n.name && c.size == n.size }
    }

    internal fun versionOf(a: App, f: FreshRelease): String {
        val v = numbers(a.versionName)
        val inName = v != null && a.apks.any { v in it.name }
        return (if (inName) f.apks.firstNotNullOfOrNull { numbers(it.name) } else null) ?: f.tag.removePrefix("v").removePrefix("V")
    }

    internal fun shape(name: String) = name.lowercase().replace(Regex("\\d+"), "#")

    internal fun numbers(v: String?) = Regex("\\d+(\\.\\d+)+").find(v.orEmpty())?.value

    internal fun match(listed: List<Apk>, assets: List<Apk>, picked: Apk): List<Apk>? {
        val out = listed.mapNotNull { c ->
            assets.filter { shape(it.name) == shape(c.name) }.singleOrNull()?.copy(abi = c.abi)
        }
        val pickedShape = shape(picked.name)
        return out.takeIf { o -> o.any { shape(it.name) == pickedShape } }
    }

    suspend fun check(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("at", 0) < EVERY || GitHub.limited) return
        p.edit().putLong("at", now).apply()
        val mine = Catalog.base.filter { it.pkg != ctx.packageName }.mapNotNull { a ->
            Device.installed(ctx, a.pkg)?.takeIf { i -> a.certSha256 == null || a.certSha256 in i.certs }?.let { a to it }
        }
        val ids = mine.map { it.first.id }.toSet()
        val next = found.filterKeys { it in ids }.toMutableMap()
        val seen = checked.filterKeys { it in ids }.toMutableMap()
        val batch = if (Prefs.githubToken.isNotEmpty()) BATCH_TOKEN else BATCH
        for ((a, i) in mine.sortedBy { seen[it.first.id] ?: 0L }.take(batch)) {
            val rel = withContext(Dispatchers.IO) { runCatching { latest(a.repo) } }
            if (rel.exceptionOrNull() is RateLimited) break
            seen[a.id] = now
            val (tag, date, assets) = rel.getOrNull() ?: continue
            val apks = match(a.apks, assets, pickApk(a))
            val old = next[a.id]
            val f = apks?.let { FreshRelease(tag, date, it, if (old?.tag == tag) old.base else i.versionCode) }
            when {
                f == null || !applies(a, f) -> next.remove(a.id)
                numbers(versionOf(a, f)).let { it != null && it == numbers(i.versionName) } -> next.remove(a.id)
                else -> next[a.id] = f
            }
        }
        found = next
        checked = seen
        p.edit().putString("found", write(next).toString()).putString("checked", JSONObject(seen.toMap()).toString()).apply()
        Catalog.refresh()
    }

    private fun latest(repo: String): Triple<String, String, List<Apk>>? {
        val o = JSONObject(fetchText("${GitHub.API}repos/$repo/releases/latest"))
        if (o.optBoolean("prerelease") || o.optBoolean("draft")) return null
        val assets = o.getJSONArray("assets")
        val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.getString("name").endsWith(".apk", true) }
            .map { Apk(it.getString("name"), abiOf(it.getString("name")), it.getString("browser_download_url"), it.getLong("size"), githubSha256(it)) }
        return Triple(o.getString("tag_name"), o.optString("published_at").take(10), apks)
    }

    internal fun write(map: Map<String, FreshRelease>): JSONObject = JSONObject().apply {
        map.forEach { (id, f) ->
            put(id, JSONObject().put("tag", f.tag).put("date", f.date).put("base", f.base).put("apks", JSONArray(f.apks.map { it.toJson() })))
        }
    }

    internal fun read(o: JSONObject): Map<String, FreshRelease> = o.keys().asSequence().associateWith { id ->
        val f = o.getJSONObject(id)
        val apks = f.getJSONArray("apks")
        FreshRelease(f.getString("tag"), f.getString("date"), (0 until apks.length()).map { apkFrom(apks.getJSONObject(it)) }, f.getLong("base"))
    }
}
