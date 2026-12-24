package io.github.wingedpanther.openshelf

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

internal enum class ShizukuState { MISSING, DENIED, READY }

internal enum class Route { SHIZUKU, SYSTEM, MISSING, DENIED }

internal const val INSTALLER_AUTO = 0
internal const val INSTALLER_SHIZUKU = 1
internal const val INSTALLER_SYSTEM = 2

internal fun installRoute(mode: Int, state: ShizukuState): Route = when (mode) {
    INSTALLER_SHIZUKU -> when (state) {
        ShizukuState.READY -> Route.SHIZUKU
        ShizukuState.DENIED -> Route.DENIED
        ShizukuState.MISSING -> Route.MISSING
    }
    INSTALLER_SYSTEM -> Route.SYSTEM
    else -> if (state == ShizukuState.READY) Route.SHIZUKU else Route.SYSTEM
}

internal sealed interface PmResult {
    data object Success : PmResult
    data class Failure(val code: String, val text: String) : PmResult
}

internal fun pmResult(output: String): PmResult {
    val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.any { it == "Success" }) return PmResult.Success
    val fail = lines.lastOrNull { it.startsWith("Failure") || it.startsWith("Error") } ?: lines.lastOrNull().orEmpty()
    val code = Regex("\\[([A-Z_]+)").find(fail)?.groupValues?.get(1).orEmpty()
    return PmResult.Failure(code, fail)
}

internal enum class PmError { CONFLICT, STORAGE, INCOMPATIBLE, OTHER }

internal fun pmError(code: String): PmError = when {
    code in setOf("INSTALL_FAILED_UPDATE_INCOMPATIBLE", "INSTALL_FAILED_CONFLICTING_PROVIDER", "INSTALL_FAILED_DUPLICATE_PERMISSION",
        "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", "INSTALL_FAILED_ALREADY_EXISTS") -> PmError.CONFLICT
    code == "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> PmError.STORAGE
    code in setOf("INSTALL_FAILED_OLDER_SDK", "INSTALL_FAILED_NEWER_SDK", "INSTALL_FAILED_NO_MATCHING_ABIS", "INSTALL_FAILED_CPU_ABI_INCOMPATIBLE",
        "INSTALL_FAILED_MISSING_FEATURE", "INSTALL_FAILED_MISSING_SHARED_LIBRARY", "INSTALL_FAILED_DEPRECATED_SDK_VERSION") ||
        code.startsWith("INSTALL_PARSE_FAILED") -> PmError.INCOMPATIBLE
    else -> PmError.OTHER
}

internal fun pmCommand(size: Long, installer: String) =
    listOf("pm", "install", "-r", "-i", installer, "--user", "current", "-S", "$size")

class ShellInstaller() : IShellInstaller.Stub() {
    @Suppress("UNUSED_PARAMETER")
    constructor(ctx: Context) : this()

    override fun destroy() {
        exitProcess(0)
    }

    override fun install(apk: ParcelFileDescriptor, size: Long, installer: String): String = try {
        val p = ProcessBuilder(pmCommand(size, installer)).redirectErrorStream(true).start()
        ParcelFileDescriptor.AutoCloseInputStream(apk).use { input -> p.outputStream.use { input.copyTo(it) } }
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (e: Exception) {
        "Failure [SHELL] ${e.message.orEmpty()}"
    }
}

object ShizukuInstall {
    var changes by mutableIntStateOf(0)
        private set
    private var listening = false
    private var ready: CompletableDeferred<IShellInstaller>? = null
    private const val REQUEST = 4242
    private const val BIND_TIMEOUT = 15_000L

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val d = ready ?: return
            if (binder != null && binder.pingBinder()) {
                d.complete(IShellInstaller.Stub.asInterface(binder))
            } else {
                ready = null
                d.completeExceptionally(IOException("Shizuku"))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            ready = null
        }
    }

    fun init() {
        if (listening || Build.VERSION.SDK_INT < 24) return
        listening = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { changes++ }
            Shizuku.addBinderDeadListener { ready = null; changes++ }
            Shizuku.addRequestPermissionResultListener { _, _ -> changes++ }
        }
    }

    internal fun state(): ShizukuState = if (Build.VERSION.SDK_INT < 24) ShizukuState.MISSING else runCatching {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuState.MISSING
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.READY
            else -> ShizukuState.DENIED
        }
    }.getOrDefault(ShizukuState.MISSING)

    fun ask() {
        if (state() == ShizukuState.DENIED) runCatching { Shizuku.requestPermission(REQUEST) }
    }

    private fun args(ctx: Context) = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShellInstaller::class.java.name))
        .daemon(false)
        .processNameSuffix("installer")
        .debuggable(false)
        .version(androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)).toInt())

    private suspend fun service(ctx: Context): IShellInstaller = withContext(Dispatchers.Main) {
        ready?.takeIf { it.isCompleted }?.let { d ->
            val s = runCatching { d.await() }.getOrNull()
            if (s != null && s.asBinder().pingBinder()) return@withContext s
            ready = null
        }
        val d = ready ?: CompletableDeferred<IShellInstaller>().also {
            ready = it
            Shizuku.bindUserService(args(ctx), conn)
        }
        try {
            withTimeout(BIND_TIMEOUT) { d.await() }
        } catch (e: TimeoutCancellationException) {
            if (ready === d) ready = null
            throw IOException("Shizuku")
        }
    }

    internal suspend fun install(ctx: Context, file: File): PmResult {
        val s = service(ctx)
        return withContext(Dispatchers.IO) {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                pmResult(s.install(fd, file.length(), ctx.packageName))
            }
        }
    }
}
