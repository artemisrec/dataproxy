package com.dataproxy.network

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.dataproxy.service.ProxyService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** How one command ended and what it printed, stdout and stderr together. */
data class CommandResult(val exitCode: Int, val output: String)

/** Runs one command, given as an argument list: no shell interprets it. */
fun interface Shell {
    suspend fun run(command: List<String>): CommandResult
}

/**
 * Commands with adb (shell uid) rights through Shizuku, and what stands in the
 * way of running them.
 */
object ShizukuShell : Shell {

    const val PACKAGE = "moe.shizuku.privileged.api"
    private const val REQUEST_CODE = 4242
    private const val TIMEOUT_MS = 30_000L
    private const val OUTPUT_WAIT_MS = 1_000L

    private const val PREF_ALLOWED = "shizuku_allowed"
    private const val PREF_SEEN_BOOT = "shizuku_seen_boot"

    /** True while we hold a live connection to Shizuku's server. */
    fun running(): Boolean = Shizuku.pingBinder()

    fun status(context: Context): ShizukuStatus {
        if (running()) {
            // The server can die between the ping and these two calls.
            runCatching {
                return if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    ShizukuStatus.Ready
                } else {
                    ShizukuStatus.NotAllowed(Shizuku.shouldShowRequestPermissionRationale())
                }
            }
        }
        return if (appUid(context) == null) ShizukuStatus.NotInstalled else ShizukuStatus.NotRunning
    }

    /** The Shizuku app's uid, null when it is not installed. */
    fun appUid(context: Context): Int? =
        runCatching { context.packageManager.getPackageUid(PACKAGE, 0) }.getOrNull()

    /** Shows Shizuku's permission prompt when Shizuku runs and has not granted it. */
    fun requestPermission() {
        if (running() && !Shizuku.shouldShowRequestPermissionRationale() &&
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
        ) {
            Shizuku.requestPermission(REQUEST_CODE)
        }
    }

    /**
     * Keep what only a running Shizuku can tell us, for the time after a
     * restart when it is off: whether it allows us, and in which boot.
     */
    fun remember(context: Context) {
        val allowed = when (status(context)) {
            ShizukuStatus.Ready -> true
            is ShizukuStatus.NotAllowed -> false
            else -> return
        }
        prefs(context).edit()
            .putBoolean(PREF_ALLOWED, allowed)
            .putInt(PREF_SEEN_BOOT, bootCount(context))
            .apply()
    }

    /** Shizuku allowed us the last time it was running. */
    fun allowedBefore(context: Context): Boolean = prefs(context).getBoolean(PREF_ALLOWED, false)

    /** The phone has restarted since Shizuku was last seen running. */
    fun restartedSinceSeen(context: Context): Boolean {
        val seen = prefs(context).getInt(PREF_SEEN_BOOT, -1)
        return seen != -1 && seen != bootCount(context)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(ProxyService.PREFS_NAME, Context.MODE_PRIVATE)

    private fun bootCount(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    override suspend fun run(command: List<String>): CommandResult = run(command, TIMEOUT_MS)

    /** Throws when Shizuku is gone or the command takes longer than [timeoutMs]. */
    suspend fun run(command: List<String>, timeoutMs: Long): CommandResult =
        withContext(Dispatchers.IO) {
            val process = newProcess.invoke(null, command.toTypedArray(), null, null)
                as ShizukuRemoteProcess
            // Read while it runs: a full pipe would otherwise stall the command.
            val output = StringBuffer()
            val readers = listOf(process.inputStream, process.errorStream).map { stream ->
                thread(isDaemon = true) {
                    runCatching {
                        stream.bufferedReader().use { reader ->
                            reader.forEachLine { output.appendLine(it) }
                        }
                    }
                }
            }
            if (!process.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { process.destroy() }
                throw IOException(
                    "${command.joinToString(" ")} did not finish within ${timeoutMs / 1000} s"
                )
            }
            readers.forEach { it.join(OUTPUT_WAIT_MS) }
            CommandResult(process.exitValue(), output.toString().trim())
        }

    // Shizuku 13 made newProcess private in favour of a bound UserService;
    // for a few one-line commands the reflective call is far simpler.
    private val newProcess by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        ).apply { isAccessible = true }
    }
}
