package io.github.wingedpanther.openshelf

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

sealed interface Job {
    data class Downloading(val done: Long, val total: Long, val speed: Long = 0) : Job {
        val fraction get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
        val secondsLeft: Long? get() = if (speed > 0 && total > done) (total - done + speed - 1) / speed else null
    }
    data object Checking : Job
    data object Installing : Job
    data class Asking(val name: String, val risks: List<Risk>) : Job
    data class Failed(val message: String) : Job
    data class Held(val message: String, val cert: String? = null) : Job
}

internal enum class SignatureRule { OK, KEY_CHANGED, SIBLING, OTHER_BUILD }

internal enum class Gate { GO, ASK, TRY, BLOCKED }

internal fun installGate(canInstall: Boolean, restricted: Boolean, asked: Boolean): Gate = when {
    canInstall -> Gate.GO
    restricted -> Gate.BLOCKED
    asked -> Gate.TRY
    else -> Gate.ASK
}

internal fun signatureRule(catalogCert: String?, fileCerts: Set<String>, installedCerts: Set<String>?, siblingRepo: String?, accepted: String? = null): SignatureRule {
    if (fileCerts.isNotEmpty() && catalogCert != null && catalogCert !in fileCerts && (accepted == null || accepted !in fileCerts)) return SignatureRule.KEY_CHANGED
    if (installedCerts != null && installedCerts.isNotEmpty() && fileCerts.isNotEmpty() && installedCerts.intersect(fileCerts).isEmpty()) {
        return if (siblingRepo != null) SignatureRule.SIBLING else SignatureRule.OTHER_BUILD
    }
    return SignatureRule.OK
}

internal enum class KeyStatus { MATCHES, IGNORED, DIFFERS }

internal fun keyStatus(catalogCert: String?, installedCerts: Set<String>, accepted: String?): KeyStatus = when {
    catalogCert == null || installedCerts.isEmpty() || catalogCert in installedCerts -> KeyStatus.MATCHES
    accepted != null && accepted in installedCerts -> KeyStatus.IGNORED
    else -> KeyStatus.DIFFERS
}

enum class Risk { ACCESSIBILITY, DEVICE_ADMIN, NOTIFICATIONS, OVERLAY, INSTALL_APPS }

internal fun risksOf(requested: Collection<String>, guarded: Collection<String>): List<Risk> = buildList {
    if ("android.permission.BIND_ACCESSIBILITY_SERVICE" in guarded) add(Risk.ACCESSIBILITY)
    if ("android.permission.BIND_DEVICE_ADMIN" in guarded) add(Risk.DEVICE_ADMIN)
    if ("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" in guarded) add(Risk.NOTIFICATIONS)
    if ("android.permission.SYSTEM_ALERT_WINDOW" in requested) add(Risk.OVERLAY)
    if ("android.permission.REQUEST_INSTALL_PACKAGES" in requested) add(Risk.INSTALL_APPS)
}

internal fun risksToShow(incoming: List<Risk>, installed: List<Risk>?): List<Risk> = if (installed == null) incoming else incoming - installed.toSet()

internal enum class HashCheck { MATCHES, DIFFERS, NOT_LISTED }

internal fun hashCheck(expected: String?, file: File): HashCheck {
    if (expected.isNullOrBlank()) return HashCheck.NOT_LISTED
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
    }
    val actual = md.digest().joinToString("") { "%02x".format(it) }
    return if (actual.equals(expected.trim(), ignoreCase = true)) HashCheck.MATCHES else HashCheck.DIFFERS
}

internal val DEFAULT_MIRRORS = listOf("https://ghfast.top/", "https://ghproxy.net/")

internal fun downloadSources(url: String, sha256: String?, mode: Int, mirrors: List<String>, preferMirror: Boolean): List<String> {
    if (mode == 0 || sha256 == null || !url.startsWith("https://github.com/")) return listOf(url)
    val viaMirror = mirrors.filter { it.startsWith("https://") }.distinct().map { it.trimEnd('/') + "/" + url }
    return if (mode == 2 || preferMirror) viaMirror + url else listOf(url) + viaMirror
}

internal fun previousTag(storedTag: String?, installedVersionName: String?, releaseTags: List<String>): String? =
    installedVersionName?.removePrefix("v")?.let { v -> releaseTags.firstOrNull { it.removePrefix("v") == v } } ?: storedTag

internal fun nextPrevious(installedBefore: String?, previous: String?, newTag: String): String? =
    if (installedBefore != null && SelfUpdate.newer(newTag.removePrefix("v"), installedBefore.removePrefix("v"))) previous else null

internal fun isDowngrade(installedVersionName: String?, tag: String): Boolean =
    installedVersionName != null && SelfUpdate.newer(installedVersionName.removePrefix("v"), tag.removePrefix("v"))

internal fun goBackTo(prev: String?, installedVersionName: String?, releases: List<Release> = emptyList()): String? =
    prev?.takeIf { tag -> isDowngrade(installedVersionName, tag) && releases.none { it.tag == tag && it.pulled != null } }

internal fun goBackFile(path: String?, cacheDir: File): File? =
    path?.let(::File)?.takeIf { it.isFile && it.parentFile?.canonicalFile == cacheDir.canonicalFile }

internal enum class GoBackPlan { UNINSTALL_FIRST, INSTALL_DIRECT, WRONG_APP }

internal fun goBackPlan(targetPkg: String, filePkg: String?, fileVersionCode: Long, installedVersionCode: Long?): GoBackPlan = when {
    filePkg != targetPkg -> GoBackPlan.WRONG_APP
    installedVersionCode != null && fileVersionCode < installedVersionCode -> GoBackPlan.UNINSTALL_FIRST
    else -> GoBackPlan.INSTALL_DIRECT
}

object Installer {
    val jobs = mutableStateMapOf<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val tasks = HashMap<String, kotlinx.coroutines.Job>()
    private class Resume(val app: App, val file: File, val ask: Boolean)
    private val resume = HashMap<String, Resume>()

    fun proceed(ctx: Context, id: String) {
        val r = resume.remove(id) ?: return
        val appCtx = ctx.applicationContext
        jobs[id] = Job.Checking
        launchTracked(id) { place(appCtx, r.app, r.file, r.ask, confirmed = true) }
    }

    fun decline(id: String) {
        resume.remove(id)
        trying.remove(id)
        if (jobs[id] is Job.Asking) {
            jobs.remove(id)
            Device.tick++
        }
    }

    fun busy(id: String) = jobs[id].let { it is Job.Downloading || it == Job.Checking || it == Job.Installing || it is Job.Asking }

    fun cancel(id: String) {
        if (jobs[id] is Job.Installing) return
        tasks[id]?.cancel()
    }

    private fun launchTracked(id: String, block: suspend () -> Unit) {
        tasks[id] = scope.launch {
            try {
                block()
            } catch (e: Exception) {
                if (isActive) {
                    jobs[id] = Job.Failed(e.message ?: str(R.string.err_generic))
                } else {
                    jobs.remove(id)
                    Device.tick++
                }
                if (e is CancellationException) throw e
            } finally {
                if (tasks[id] == coroutineContext[kotlinx.coroutines.Job]) tasks.remove(id)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun canInstall(ctx: Context) = if (Build.VERSION.SDK_INT >= 26) ctx.checkSelfPermission("android.permission.INSTALL_PACKAGES") == PackageManager.PERMISSION_GRANTED ||
        ctx.packageManager.canRequestPackageInstalls()
        else Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1

    fun recheck(ctx: Context) {
        if (!canInstall(ctx)) return
        val stale = setOf(str(R.string.err_allow_install), str(R.string.err_allow_install_stuck, ctx.packageName))
        jobs.filterValues { it is Job.Failed && it.message in stale }.keys.forEach { jobs.remove(it) }
    }

    fun restricted(ctx: Context): Boolean {
        val um = ctx.getSystemService(UserManager::class.java) ?: return false
        return um.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) ||
            (Build.VERSION.SDK_INT >= 29 && um.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY))
    }

    fun openInstallPermission(ctx: Context) {
        val intent = (if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            else Intent(Settings.ACTION_SECURITY_SETTINGS))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }
            .onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    fun start(ctx: Context, app: App) = Lock.guard { begin(ctx, app) }

    fun startFile(ctx: Context, app: App, file: File) = Lock.guard {
        val appCtx = ctx.applicationContext
        if (busy(app.id) || !allowed(ctx, app.id)) return@guard
        jobs[app.id] = Job.Checking
        launchTracked(app.id) { place(appCtx, app, file, ask = true) }
    }

    private val trying = HashSet<String>()
    private var ownPkg = ""

    private fun allowed(ctx: Context, id: String): Boolean {
        trying.remove(id)
        ownPkg = ctx.packageName
        when (installRoute(Prefs.installerMode, ShizukuInstall.state())) {
            Route.SHIZUKU -> return true
            Route.MISSING -> {
                jobs[id] = Job.Failed(str(R.string.err_shizuku_missing))
                return false
            }
            Route.DENIED -> {
                ShizukuInstall.ask()
                jobs[id] = Job.Failed(str(R.string.err_shizuku_denied))
                return false
            }
            Route.SYSTEM -> {}
        }
        val asked = (jobs[id] as? Job.Failed)?.message == str(R.string.err_allow_install)
        return when (installGate(canInstall(ctx), restricted(ctx), asked)) {
            Gate.GO -> true
            Gate.TRY -> {
                trying.add(id)
                true
            }
            Gate.BLOCKED -> {
                jobs[id] = Job.Failed(str(R.string.err_install_restricted))
                false
            }
            Gate.ASK -> {
                jobs[id] = Job.Failed(str(R.string.err_allow_install))
                openInstallPermission(ctx)
                false
            }
        }
    }

    private fun room(ctx: Context, id: String, file: File, size: Long): Boolean {
        val part = File(file.path + ".part")
        val need = spaceNeeded(size, maxOf(file.length(), part.length()))
        if (Device.freeBytes(ctx) < need) {
            val keep = jobs.filter { busy(it.key) }.keys
            Device.cacheDir(ctx).listFiles()
                ?.filter { f -> f != file && f != part && keep.none { f.name.startsWith("$it-") } }
                ?.forEach { it.delete() }
        }
        val free = Device.freeBytes(ctx)
        if (free >= need) return true
        jobs[id] = Job.Failed(str(R.string.err_space, Fmt.size(need), Fmt.size(free)))
        return false
    }

    private fun begin(ctx: Context, app: App) {
        val appCtx = ctx.applicationContext
        if (app.pulled != null || busy(app.id) || !allowed(ctx, app.id)) return
        val apk = pickApk(app)
        val file = File(Device.cacheDir(appCtx), "${app.id}-${app.version}-${apk.abi}.apk")
        if (!room(appCtx, app.id, file, apk.size)) return
        jobs[app.id] = Job.Downloading(0, apk.size)
        launchTracked(app.id) {
            if (fetch(appCtx, app.id, apk, file)) place(appCtx, app, file)
        }
    }

    private suspend fun fetch(appCtx: Context, id: String, apk: Apk, file: File): Boolean {
        val show: (Long, Long, Long) -> Unit = { done, total, speed -> jobs[id] = Job.Downloading(done, total, speed) }
        val mirrored = download(appCtx, apk, file, mirrors = true, progress = show)
        jobs[id] = Job.Checking
        if (mirrored && withContext(Dispatchers.IO) { hashCheck(apk.sha256, file) } == HashCheck.DIFFERS) {
            file.delete()
            preferMirror = false
            download(appCtx, apk, file, mirrors = false, progress = show)
            jobs[id] = Job.Checking
        }
        if (withContext(Dispatchers.IO) { hashCheck(apk.sha256, file) } == HashCheck.DIFFERS) {
            file.delete()
            File(file.path + ".part").delete()
            jobs[id] = Job.Failed(str(R.string.err_hash))
            return false
        }
        return true
    }

    private suspend fun place(appCtx: Context, app: App, file: File, ask: Boolean = false, confirmed: Boolean = false) {
        jobs[app.id] = Job.Checking
        val target = if (app.pkg.isNotEmpty()) app else withContext(Dispatchers.IO) {
            val pi = appCtx.packageManager.getPackageArchiveInfo(file.path, 0) ?: throw IOException(str(R.string.err_incompatible))
            Device.archiveCerts(appCtx, file).firstOrNull()?.let { direct[app.id] = ManualLink(app.repo, pi.packageName, it, app.version) }
            Direct.found(app.id, pi.packageName, androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi))
            app.copy(pkg = pi.packageName)
        }
        val held = withContext(Dispatchers.IO) { checkSignature(appCtx, target, file) }
        if (held != null) {
            jobs[app.id] = Job.Held(held.first, held.second)
            return
        }
        if (!confirmed) {
            val risks = withContext(Dispatchers.IO) { risksToShow(Device.archiveRisks(appCtx, file), Device.installedRisks(appCtx, target.pkg)) }
            if (risks.isNotEmpty()) {
                resume[app.id] = Resume(app, file, ask)
                jobs[app.id] = Job.Asking(target.name, risks)
                return
            }
        }
        noteInstall(appCtx, target, Device.installed(appCtx, target.pkg))
        installFile(appCtx, app.id, target.pkg, file, ask)
    }

    val viaShizuku = mutableStateMapOf<String, Unit>()

    private suspend fun installFile(appCtx: Context, id: String, pkg: String, file: File, ask: Boolean = false) {
        jobs[id] = Job.Installing
        if (installRoute(Prefs.installerMode, ShizukuInstall.state()) == Route.SHIZUKU) {
            viaShizuku[id] = Unit
            val result = try {
                ShizukuInstall.install(appCtx, file)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            } finally {
                viaShizuku.remove(id)
            }
            when {
                result == PmResult.Success -> return finished(appCtx, id)
                result is PmResult.Failure -> return failed(id, pmMessage(result))
                Prefs.installerMode == INSTALLER_SHIZUKU -> return failed(id, str(R.string.err_shizuku_missing))
                !canInstall(appCtx) -> return failed(id, str(R.string.err_allow_install))
            }
        }
        val session = try {
            withContext(Dispatchers.IO) { commit(appCtx, id, pkg, file, ask) }
        } catch (e: Exception) {
            if (!handOff(appCtx, id, file)) throw e
            null
        }
        if (session != null) {
            current[id] = session
            delay(INSTALL_TIMEOUT)
            fun waiting() = current[id] == session && session !in answered && jobs[id] == Job.Installing
            while (waiting() && !onScreen) delay(RECHECK)
            if (waiting()) {
                runCatching { appCtx.packageManager.packageInstaller.abandonSession(session) }
                answered(session)
                if (!handOff(appCtx, id, file)) failed(id, str(R.string.err_install_timeout))
                settled(appCtx, id)
            }
        }
    }

    private fun pmMessage(f: PmResult.Failure): String = when (pmError(f.code)) {
        PmError.CONFLICT -> str(R.string.err_conflict)
        PmError.STORAGE -> str(R.string.err_storage)
        PmError.INCOMPATIBLE -> str(R.string.err_incompatible)
        PmError.OTHER -> f.text.ifEmpty { str(R.string.err_generic) }
    }

    private const val MAX_TRIES = 3
    private const val SWITCH_AFTER = 2
    private const val SLOW_WINDOW = 12.0
    private const val SLOW_SPEED = 48 * 1024.0
    private const val INSTALL_TIMEOUT = 90_000L
    private const val RECHECK = 5_000L
    private const val CONFIRM_GRACE = 8_000L
    private var lastPause = 0L
    var onScreen = false
        set(value) {
            if (!value) lastPause = SystemClock.elapsedRealtime()
            field = value
        }
    private val current = HashMap<String, Int>()
    private val answered = HashSet<Int>()

    fun answered(session: Int) {
        answered.add(session)
    }

    private class NonRetryable(msg: String) : IOException(msg)
    private class TooSlow : IOException("slow")

    @Volatile private var preferMirror = false

    private suspend fun download(ctx: Context, apk: Apk, file: File, mirrors: Boolean, progress: (Long, Long, Long) -> Unit): Boolean {
        if (file.exists() && file.length() == apk.size) return false
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        val urls = downloadSources(apk.url, apk.sha256, if (mirrors) Prefs.mirror else 0, Catalog.mirrors.ifEmpty { DEFAULT_MIRRORS }, preferMirror)
        var source = 0
        var attempt = 0
        while (true) {
            val url = urls[source]
            val canSwitch = source < urls.lastIndex
            try {
                downloadAttempt(ctx, apk, url, part, canSwitch, progress)
                if (url != apk.url && apk.size > 0 && part.length() != apk.size) { part.delete(); throw IOException(str(R.string.err_download_http, 200)) }
                if (!part.renameTo(file)) throw IOException(str(R.string.err_save))
                val mirrored = url != apk.url
                if (Prefs.mirror == 1) preferMirror = mirrored
                return mirrored
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                attempt++
                if (canSwitch && (e is TooSlow || e is NonRetryable || attempt >= SWITCH_AFTER)) {
                    source++
                    attempt = 0
                    continue
                }
                if (attempt >= MAX_TRIES || e is NonRetryable) throw e
                delay(500L * (1L shl (attempt - 1)))
            }
        }
    }

    private suspend fun downloadAttempt(ctx: Context, apk: Apk, url: String, part: File, canSwitch: Boolean, progress: (Long, Long, Long) -> Unit) {
        withContext(Dispatchers.IO) {
            val have = part.length()
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = if (canSwitch) 8_000 else 15_000
                readTimeout = if (canSwitch) 10_000 else 30_000
                setRequestProperty("User-Agent", "OpenShelf (+https://github.com/wingedpanther/openshelf)")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val abort = launch { try { awaitCancellation() } finally { conn.disconnect() } }
            try {
                val code = conn.responseCode
                val resume = when {
                    code == HttpURLConnection.HTTP_PARTIAL -> true
                    code in 200..299 -> false
                    code == 416 -> { part.delete(); throw IOException(str(R.string.err_download_http, code)) }
                    code in 500..599 || code == 408 || code == 429 -> throw IOException(str(R.string.err_download_http, code))
                    else -> throw NonRetryable(str(R.string.err_download_http, code))
                }
                val base = if (resume) have else 0L
                if (!resume) part.delete()
                val remaining = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                val total = when {
                    remaining > 0 && resume -> base + remaining
                    remaining > 0 -> remaining
                    else -> apk.size
                }
                var done = base
                var lastShown = base
                val startedAt = System.nanoTime()
                var shownAt = startedAt
                var speed = 0.0
                conn.inputStream.use { input ->
                    FileOutputStream(part, resume).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.nanoTime()
                            val seconds = (now - shownAt) / 1e9
                            val running = (now - startedAt) / 1e9
                            if (canSwitch && running >= SLOW_WINDOW && (done - base) / running < SLOW_SPEED) throw TooSlow()
                            if (seconds >= 0.5) {
                                val recent = (done - lastShown) / seconds
                                speed = if (speed == 0.0) recent else speed * 0.7 + recent * 0.3
                                lastShown = done
                                shownAt = now
                                val d = done
                                val s = speed.toLong()
                                withContext(Dispatchers.Main) { progress(d, total, s) }
                            }
                        }
                    }
                }
            } finally {
                abort.cancel()
                conn.disconnect()
            }
        }
    }

    private fun checkSignature(ctx: Context, app: App, file: File): Pair<String, String?>? {
        val fileCerts = Device.archiveCerts(ctx, file)
        val installed = Device.installed(ctx, app.pkg)
        val sibling = installed?.let { Catalog.sibling(app, it) }
        return when (signatureRule(app.certSha256, fileCerts, installed?.certs, sibling?.repo, Prefs.acceptedKeys[app.pkg])) {
            SignatureRule.OK -> null
            SignatureRule.KEY_CHANGED -> {
                val key = fileCerts.first()
                str(R.string.held_key_changed, app.name) to key.takeIf { c -> signatureRule(app.certSha256, fileCerts, installed?.certs, sibling?.repo, c) == SignatureRule.OK }
            }
            SignatureRule.SIBLING -> str(R.string.held_sibling, app.name, sibling!!.repo) to null
            SignatureRule.OTHER_BUILD -> str(R.string.held_other_build, app.name) to null
        }
    }

    private fun commit(ctx: Context, id: String, pkg: String, file: File, ask: Boolean): Int {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            if (pkg.isNotEmpty()) setAppPackageName(pkg)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= 31 && !ask) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = pi.createSession(params)
        pi.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(ctx, InstallResultReceiver::class.java).putExtra("appId", id).putExtra("apk", file.path).putExtra("session", sessionId)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(ctx, sessionId, intent, flags).intentSender)
        }
        return sessionId
    }

    fun handOff(ctx: Context, id: String, file: File): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 24) {
            intent.setDataAndType(FileProvider.getUriForFile(ctx, "${ctx.packageName}.apks", file), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            val dir = Device.sharedCacheDir(ctx)?.apply { mkdirs() } ?: error(str(R.string.err_blocked))
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 60 * 60 * 1000L }?.forEach { it.delete() }
            intent.setDataAndType(Uri.fromFile(file.copyTo(File(dir, file.name), overwrite = true)), "application/vnd.android.package-archive")
        }
        ctx.startActivity(intent)
        jobs.remove(id)
    }.isSuccess

    private var confirming: String? = null
    private var confirmingSince = 0L
    private val waiting = ArrayDeque<Intent>()

    fun confirm(ctx: Context, result: Intent) {
        val id = result.getStringExtra("appId") ?: return
        if (confirming != null && confirming != id && System.currentTimeMillis() - confirmingSince < 120_000) {
            waiting.addLast(result)
            return
        }
        confirming = id
        confirmingSince = System.currentTimeMillis()
        val confirm = if (Build.VERSION.SDK_INT >= 33) {
            result.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") result.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        val apk = result.getStringExtra("apk")?.let(::File)
        val asked = SystemClock.elapsedRealtime()
        val shown = confirm != null && runCatching { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!shown) {
            if (apk == null || result.getBooleanExtra("goBack", false) || !handOff(ctx, id, apk)) failed(id, str(R.string.err_blocked))
            settled(ctx, id)
            return
        }
        val session = result.getIntExtra("session", -1)
        if (apk == null || session < 0) return
        val appCtx = ctx.applicationContext
        scope.launch {
            delay(CONFIRM_GRACE)
            if (lastPause < asked && onScreen && session !in answered && current[id] == session && jobs[id] == Job.Installing) {
                runCatching { appCtx.packageManager.packageInstaller.abandonSession(session) }
                answered(session)
                if (!handOff(appCtx, id, apk)) failed(id, str(R.string.err_blocked))
                settled(appCtx, id)
            }
        }
    }

    fun settled(ctx: Context, id: String) {
        if (confirming != id) return
        confirming = null
        waiting.removeFirstOrNull()?.let { confirm(ctx, it) }
    }

    private class Record(val pkg: String, val tag: String, val before: String?, val previous: String?)
    private val records = HashMap<String, Record>()
    private val goBacks = HashMap<String, Pair<String, File>>()
    private val removed = HashSet<String>()

    private fun noteInstall(ctx: Context, target: App, before: Installed?) {
        if (target.pkg == ctx.packageName) return
        val previous = before?.let { previousTag(Prefs.tagOf(target.pkg), it.versionName, target.releases.map { r -> r.tag }) }
        records[target.id] = Record(target.pkg, target.version, before?.versionName, previous)
    }

    fun goBack(ctx: Context, target: App) = Lock.guard { goBackNow(ctx, target) }

    private fun goBackNow(ctx: Context, target: App) {
        val appCtx = ctx.applicationContext
        if (target.pulled != null || busy(target.id) || !allowed(ctx, target.id)) return
        val apk = pickApk(target)
        val file = File(Device.cacheDir(appCtx), "${target.id}-${target.version}-${apk.abi}.apk")
        if (!room(appCtx, target.id, file, apk.size)) return
        jobs[target.id] = Job.Downloading(0, apk.size)
        launchTracked(target.id) {
            if (!fetch(appCtx, target.id, apk, file)) return@launchTracked
            val held = withContext(Dispatchers.IO) { checkSignature(appCtx, target, file) }
            if (held != null) {
                jobs[target.id] = Job.Held(held.first, held.second)
                return@launchTracked
            }
            val pi = withContext(Dispatchers.IO) { appCtx.packageManager.getPackageArchiveInfo(file.path, 0) } ?: throw IOException(str(R.string.err_incompatible))
            val before = Device.installed(appCtx, target.pkg)
            val plan = goBackPlan(target.pkg, pi.packageName, androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi), before?.versionCode)
            if (plan == GoBackPlan.WRONG_APP) {
                jobs[target.id] = Job.Failed(str(R.string.held_other_build, target.name))
                return@launchTracked
            }
            noteInstall(appCtx, target, before)
            if (plan == GoBackPlan.INSTALL_DIRECT) {
                installFile(appCtx, target.id, target.pkg, file)
                return@launchTracked
            }
            goBacks[target.id] = target.pkg to file
            jobs[target.id] = Job.Installing
            val intent = Intent(appCtx, InstallResultReceiver::class.java).putExtra("appId", target.id).putExtra("apk", file.path).putExtra("pkg", target.pkg).putExtra("goBack", true)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            try {
                appCtx.packageManager.packageInstaller.uninstall(target.pkg, PendingIntent.getBroadcast(appCtx, target.id.hashCode(), intent, flags).intentSender)
            } catch (e: Exception) {
                failed(target.id, e.message ?: str(R.string.err_generic))
                return@launchTracked
            }
            delay(INSTALL_TIMEOUT)
            fun waiting() = target.id in goBacks && jobs[target.id] == Job.Installing
            while (waiting() && !onScreen) delay(RECHECK)
            if (waiting()) {
                failed(target.id, str(R.string.err_install_timeout))
                settled(appCtx, target.id)
            }
        }
    }

    fun uninstalled(ctx: Context, id: String, apk: String?, removedPkg: String?) {
        val appCtx = ctx.applicationContext
        removed.add(id)
        goBacks.remove(id)?.let { (pkg, file) ->
            launchTracked(id) { installFile(appCtx, id, pkg, file) }
            return
        }
        val file = goBackFile(apk, Device.cacheDir(appCtx)) ?: return failed(id, str(R.string.back_cancelled))
        launchTracked(id) {
            val pkg = withContext(Dispatchers.IO) { appCtx.packageManager.getPackageArchiveInfo(file.path, 0)?.packageName }
                ?.takeIf { it == removedPkg } ?: return@launchTracked failed(id, str(R.string.back_cancelled))
            installFile(appCtx, id, pkg, file)
        }
    }

    private val direct = HashMap<String, ManualLink>()

    fun finished(ctx: Context, id: String) {
        trying.remove(id)
        removed.remove(id)
        jobs.remove(id)
        records.remove(id)?.let { Prefs.setTags(it.pkg, it.tag, nextPrevious(it.before, it.previous, it.tag)) }
        direct.remove(id)?.let { ManualLinks.addInstalled(ctx, it.repo, it.pkg, it.cert, it.tag) }
        Device.tick++
    }

    fun failed(id: String, message: String) {
        records.remove(id)
        goBacks.remove(id)
        removed.remove(id)
        jobs[id] = Job.Failed(if (trying.remove(id)) str(R.string.err_allow_install_stuck, ownPkg) else message)
        Device.tick++
    }

    fun cancelled(id: String) {
        if (id in trying) {
            failed(id, str(R.string.err_generic))
            return
        }
        if (removed.contains(id)) {
            failed(id, str(R.string.back_cancelled))
            return
        }
        records.remove(id)
        goBacks.remove(id)
        if (jobs[id] == Job.Installing) jobs.remove(id)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("appId") ?: return
        if (!L.ready) {
            Prefs.init(ctx)
            L.init(ctx)
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Installer.answered(intent.getIntExtra("session", -1))
            Installer.settled(ctx, id)
        }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> Installer.confirm(ctx, intent)
            PackageInstaller.STATUS_SUCCESS ->
                if (intent.getBooleanExtra("goBack", false)) Installer.uninstalled(ctx.applicationContext, id, intent.getStringExtra("apk"), intent.getStringExtra("pkg")) else Installer.finished(ctx.applicationContext, id)
            PackageInstaller.STATUS_FAILURE_ABORTED -> Installer.cancelled(id)
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                Installer.failed(id, str(R.string.err_conflict))
            PackageInstaller.STATUS_FAILURE_STORAGE -> Installer.failed(id, str(R.string.err_storage))
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> Installer.failed(id, str(R.string.err_incompatible))
            else -> Installer.failed(id, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: str(R.string.err_generic))
        }
    }
}
